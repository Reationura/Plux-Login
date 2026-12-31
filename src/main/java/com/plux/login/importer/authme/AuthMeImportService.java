package com.plux.login.importer.authme;

import com.plux.login.DatabaseManager;
import com.plux.login.PlayerData;
import com.plux.login.PluxLogin;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/** Asynchronous, restartable AuthMe import. Source rows are streamed and never bulk-loaded. */
public final class AuthMeImportService {
    private final PluxLogin plugin;
    private final DatabaseManager database;
    private volatile ImportReport lastReport = ImportReport.empty();

    public AuthMeImportService(PluxLogin plugin) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.database = plugin.getDatabaseManager();
    }

    public CompletableFuture<ImportReport> dryRun(SourceConfig source) {
        return submit(source, true);
    }

    public CompletableFuture<ImportReport> importData(SourceConfig source) {
        return submit(source, false);
    }

    private CompletableFuture<ImportReport> submit(SourceConfig source, boolean dryRun) {
        Objects.requireNonNull(source, "source");
        CompletableFuture<ImportReport> future = plugin.getAsyncExecutor().database(() -> execute(source, dryRun));
        future.thenAccept(report -> {
            lastReport = report;
            plugin.getLogger().info((dryRun ? "AuthMe dry-run" : "AuthMe 导入")
                    + "完成：总数=" + report.getTotal() + "，导入=" + report.getImported()
                    + "，跳过=" + report.getSkipped() + "，冲突=" + report.getConflicts()
                    + "，失败=" + report.getFailed() + "，需重置=" + report.getRequiresReset());
        });
        return future;
    }

    private ImportReport execute(SourceConfig source, boolean dryRun) throws Exception {
        ImportReport.Builder report = new ImportReport.Builder();
        final long[] candidates = {0L};
        try (AuthMeSourceReader reader = new AuthMeSourceReader(source)) {
            reader.read(row -> {
                report.row();
                report.algorithm(AuthMeHashClassifier.classify(row.getPasswordHash()));
                if (row.getUuid() == null || row.getUsername() == null
                        || row.getUsername().isEmpty() || row.getPasswordHash() == null) {
                    report.failed();
                    report.message("发现缺少用户名或密码的 AuthMe 记录，已计为失败。");
                    return;
                }
                try {
                    if (database.findPlayer(row.getUuid()) != null
                            || database.findPlayerByName(row.getUsername()) != null) {
                        report.skipped();
                        return;
                    }
                    candidates[0]++;
                    if (!AuthMeHashClassifier.isSupported(row.getPasswordHash())) {
                        report.requiresReset();
                    }
                    String email = row.getEmail();
                    boolean conflict = email != null && !email.trim().isEmpty()
                            && database.isEmailBound(email);
                    if (conflict) report.conflict();

                    if (!dryRun) {
                        if (database.insertImportedPlayer(row)) report.imported();
                        else report.skipped();
                    }
                } catch (RuntimeException error) {
                    report.failed();
                    report.message("账号 " + row.getUsername() + " 处理失败：" + safeMessage(error));
                }
            });
        }

        if (dryRun) {
            report.message("DRY-RUN：未写入数据库；当前可导入候选 " + candidates[0] + " 个。");
        }
        if (report.build().getRequiresReset() > 0) {
            report.message((dryRun ? "DRY-RUN 检测：" : "导入结果：")
                    + "部分账号使用未知密码算法，不能承诺直接登录，导入后必须重置密码。");
        }
        if (report.build().getConflicts() > 0) {
            report.message("绑定冲突不会覆盖或删除账号；冲突邮箱仍加密保存，但 email_lookup 置为 NULL。");
        }
        return report.build();
    }

    private String safeMessage(RuntimeException error) {
        String message = error.getMessage();
        return message == null || message.trim().isEmpty() ? error.getClass().getSimpleName() : message;
    }

    public ImportReport getLastReport() { return lastReport; }
}
