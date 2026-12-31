package com.plux.login.importer.authme;

import com.plux.login.PluxLogin;
import com.plux.login.web.WebSupport;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** Coordinates one import at a time and binds execution to a recent dry-run confirmation. */
public final class AuthMeImportJobs {
    private static final long CONFIRMATION_MILLIS = 5 * 60_000L;
    private static final long RETENTION_MILLIS = 60 * 60_000L;
    private final PluxLogin plugin;
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean();

    public AuthMeImportJobs(PluxLogin plugin) { this.plugin = plugin; }

    public Map<String, Object> dryRun(SourceConfig source, String actor) {
        Job job = start(source, true, actor);
        return status(job.id);
    }

    public Map<String, Object> confirm(String previewId, String token, String actor) {
        Job preview = jobs.get(previewId);
        if (preview == null || !preview.dryRun) throw new IllegalArgumentException("预检任务不存在");
        Job started;
        synchronized (preview) {
            if (preview.status != Status.SUCCESS || preview.confirmationToken == null
                    || System.currentTimeMillis() > preview.confirmationExpiresAt) {
                preview.confirmationToken = null;
                preview.source = null;
                preview.confirmationExpiresAt = 0L;
                throw new IllegalArgumentException("预检确认已过期，请重新 dry-run");
            }
            if (!WebSupport.constantTimeEquals(preview.confirmationToken, token))
                throw new IllegalArgumentException("确认令牌无效");
            SourceConfig source = preview.source;
            if (source == null) throw new IllegalArgumentException("预检来源已失效，请重新 dry-run");
            // 先成功排队新任务再消费预览令牌；若因已有任务运行而排队失败，同一令牌仍可重试。
            started = start(source, false, actor);
            preview.confirmationToken = null;
            preview.source = null;
            preview.confirmationExpiresAt = 0L;
        }
        return status(started.id);
    }

    public Map<String, Object> status(String id) {
        Job job = jobs.get(id);
        if (job == null) throw new IllegalArgumentException("导入任务不存在");
        return job.snapshot();
    }

    public List<Map<String, Object>> recent() {
        cleanup();
        List<Job> sorted = new ArrayList<>(jobs.values());
        sorted.sort(Comparator.comparingLong((Job value) -> value.createdAt).reversed());
        List<Map<String, Object>> result = new ArrayList<>();
        for (Job job : sorted) result.add(job.snapshot());
        return result;
    }

    public String latestId() {
        String id = null;
        long latest = Long.MIN_VALUE;
        for (Job job : jobs.values()) if (job.createdAt > latest) { latest = job.createdAt; id = job.id; }
        return id;
    }

    private Job start(SourceConfig source, boolean dryRun, String actor) {
        if (source == null) throw new IllegalArgumentException("缺少 AuthMe 来源配置");
        cleanup();
        if (!running.compareAndSet(false, true))
            throw new IllegalStateException("已有 AuthMe 导入或预检任务正在运行");
        Job job = new Job(UUID.randomUUID().toString(), dryRun, source, actor);
        job.status = Status.RUNNING;
        jobs.put(job.id, job);
        plugin.getAuditLogger().log(actor, dryRun ? "AUTHME_DRY_RUN_START" : "AUTHME_IMPORT_START",
                job.id, true, source.getType() + "/" + source.getTable());
        java.util.concurrent.CompletableFuture<ImportReport> future;
        try {
            future = dryRun ? plugin.getAuthMeImportService().dryRun(source)
                    : plugin.getAuthMeImportService().importData(source);
        } catch (RuntimeException error) {
            running.set(false);
            jobs.remove(job.id, job);
            throw error;
        }
        future.whenComplete((report, error) -> {
            try {
                if (error != null) {
                    job.status = Status.FAILED;
                    job.error = "来源连接或数据库操作失败，请查看服务端日志";
                    plugin.getLogger().warning("AuthMe 任务 " + job.id + " 失败: " + root(error).getMessage());
                    plugin.getAuditLogger().log(actor, dryRun ? "AUTHME_DRY_RUN" : "AUTHME_IMPORT",
                            job.id, false, "task failed");
                } else {
                    job.report = report;
                    job.status = Status.SUCCESS;
                    if (dryRun) {
                        job.confirmationToken = WebSupport.randomToken(16);
                        job.confirmationExpiresAt = System.currentTimeMillis() + CONFIRMATION_MILLIS;
                    } else job.source = null;
                    plugin.getAuditLogger().log(actor, dryRun ? "AUTHME_DRY_RUN" : "AUTHME_IMPORT",
                            job.id, report.getFailed() == 0, "imported=" + report.getImported()
                                    + ", skipped=" + report.getSkipped() + ", conflicts=" + report.getConflicts());
                }
            } finally {
                job.finishedAt = System.currentTimeMillis();
                running.set(false);
            }
        });
        return job;
    }

    private void cleanup() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Job> entry : jobs.entrySet()) {
            Job job = entry.getValue();
            boolean expiredConfirmation = job.dryRun && job.confirmationExpiresAt > 0
                    && now > job.confirmationExpiresAt;
            if (expiredConfirmation) { job.source = null; job.confirmationToken = null; }
            if (job.finishedAt > 0 && now - job.finishedAt > RETENTION_MILLIS) jobs.remove(entry.getKey(), job);
        }
        while (jobs.size() > 32) {
            Job oldest = null;
            for (Job candidate : jobs.values()) {
                if (candidate.finishedAt > 0 && (oldest == null || candidate.finishedAt < oldest.finishedAt)) oldest = candidate;
            }
            if (oldest == null) break;
            jobs.remove(oldest.id, oldest);
        }
    }

    private static Throwable root(Throwable error) {
        Throwable current = error;
        while ((current instanceof java.util.concurrent.CompletionException
                || current instanceof java.util.concurrent.ExecutionException) && current.getCause() != null)
            current = current.getCause();
        return current;
    }

    private enum Status { QUEUED, RUNNING, SUCCESS, FAILED }

    private static final class Job {
        private final String id;
        private final boolean dryRun;
        private final String actor;
        private final long createdAt = System.currentTimeMillis();
        private volatile SourceConfig source;
        private volatile Status status = Status.QUEUED;
        private volatile ImportReport report;
        private volatile String error;
        private volatile String confirmationToken;
        private volatile long confirmationExpiresAt;
        private volatile long finishedAt;

        private Job(String id, boolean dryRun, SourceConfig source, String actor) {
            this.id = id; this.dryRun = dryRun; this.source = source; this.actor = actor;
        }

        private Map<String, Object> snapshot() {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("id", id); value.put("dryRun", dryRun); value.put("status", status.name());
            value.put("actor", actor); value.put("createdAt", createdAt); value.put("finishedAt", finishedAt);
            if (confirmationToken != null && System.currentTimeMillis() <= confirmationExpiresAt) {
                value.put("confirmationToken", confirmationToken);
                value.put("confirmationExpiresAt", confirmationExpiresAt);
            }
            if (error != null) value.put("error", error);
            if (report != null) {
                Map<String, Object> statistics = new LinkedHashMap<>();
                statistics.put("total", report.getTotal()); statistics.put("imported", report.getImported());
                statistics.put("skipped", report.getSkipped()); statistics.put("conflicts", report.getConflicts());
                statistics.put("failed", report.getFailed()); statistics.put("requiresReset", report.getRequiresReset());
                statistics.put("algorithms", report.getAlgorithmDistribution());
                statistics.put("messages", report.getMessages()); value.put("report", statistics);
            }
            return value;
        }
    }
}
