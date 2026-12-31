package com.plux.login.importer.authme;

import com.plux.login.PluxLogin;
import com.plux.login.Utils;
import java.util.List;
import java.util.Map;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

/** Command adapter for the shared dry-run -> confirmation -> status workflow. */
public final class ImportCommandHandler {
    private final PluxLogin plugin;

    public ImportCommandHandler(PluxLogin plugin) { this.plugin = plugin; }

    public void execute(CommandSender sender, String[] args) {
        if (args.length < 3 || !"authme".equalsIgnoreCase(args[1])) { usage(sender); return; }
        try {
            String action = args[2];
            if ("confirm".equalsIgnoreCase(action)) {
                if (args.length != 5) { usage(sender); return; }
                Map<String, Object> job = plugin.getAuthMeImportJobs().confirm(args[3], args[4], sender.getName());
                sender.sendMessage(color("&e真实导入已排队，任务: &f" + job.get("id")));
                monitor(sender, String.valueOf(job.get("id")), 0);
                return;
            }
            if ("status".equalsIgnoreCase(action)) {
                if (args.length != 4) { usage(sender); return; }
                sendStatus(sender, plugin.getAuthMeImportJobs().status(args[3]));
                return;
            }
            boolean dryRun = "dry-run".equalsIgnoreCase(action) || "dryrun".equalsIgnoreCase(action);
            if (!dryRun) { usage(sender); return; }
            SourceConfig source = parseSource(sender, args);
            Map<String, Object> job = plugin.getAuthMeImportJobs().dryRun(source, sender.getName());
            sender.sendMessage(color("&eAuthMe 预检已排队，任务: &f" + job.get("id")));
            monitor(sender, String.valueOf(job.get("id")), 0);
        } catch (NumberFormatException error) {
            sender.sendMessage(color("&cMySQL 端口必须是数字。"));
        } catch (IllegalArgumentException | IllegalStateException error) {
            sender.sendMessage(color("&c" + error.getMessage()));
        }
    }

    private SourceConfig parseSource(CommandSender sender, String[] args) {
        int index = 3;
        if (index >= args.length) { usage(sender); throw new IllegalArgumentException("缺少来源类型"); }
        String kind = args[index++];
        if ("sqlite".equalsIgnoreCase(kind)) {
            if (args.length < index + 1 || args.length > index + 2) throw new IllegalArgumentException("SQLite 参数数量错误");
            String table = args.length == index + 2 ? args[index + 1] : "authme";
            return SourceConfig.sqlite(args[index], table);
        }
        if ("mysql".equalsIgnoreCase(kind)) {
            if (sender instanceof Player)
                throw new IllegalArgumentException("为避免密码进入聊天日志，请通过本地 Web 控制台提交 MySQL 来源");
            if (args.length < index + 5 || args.length > index + 6)
                throw new IllegalArgumentException("MySQL 参数数量错误");
            String table = args.length == index + 6 ? args[index + 5] : "authme";
            return SourceConfig.mysql(args[index], Integer.parseInt(args[index + 1]), args[index + 2],
                    args[index + 3], args[index + 4], table);
        }
        throw new IllegalArgumentException("来源类型仅支持 sqlite 或 mysql");
    }

    private void monitor(CommandSender sender, String id, int attempt) {
        if (attempt > 3600 || !plugin.isReady()) return;
        plugin.getPlatformScheduler().runGlobalLater(() -> runForSender(sender, () -> {
            try {
                Map<String, Object> job = plugin.getAuthMeImportJobs().status(id);
                String status = String.valueOf(job.get("status"));
                if ("RUNNING".equals(status) || "QUEUED".equals(status)) { monitor(sender, id, attempt + 1); return; }
                sendStatus(sender, job);
            } catch (RuntimeException error) {
                sender.sendMessage(color("&c无法读取导入任务: " + error.getMessage()));
            }
        }), 20L);
    }

    private void runForSender(CommandSender sender, Runnable task) {
        if (sender instanceof Player) {
            Player player = (Player) sender;
            plugin.getPlatformScheduler().runAtPlayer(player, () -> { if (player.isOnline()) task.run(); });
        } else plugin.getPlatformScheduler().runGlobal(task);
    }

    private void sendStatus(CommandSender sender, Map<String, Object> job) {
        String status = String.valueOf(job.get("status"));
        if ("FAILED".equals(status)) {
            sender.sendMessage(color("&c任务失败: " + job.get("error"))); return;
        }
        if (!"SUCCESS".equals(status)) {
            sender.sendMessage(color("&7任务 " + job.get("id") + " 状态: " + status)); return;
        }
        Object value = job.get("report");
        if (!(value instanceof Map)) { sender.sendMessage(color("&a任务完成")); return;
        }
        Map<?, ?> report = (Map<?, ?>) value;
        sender.sendMessage(color((Boolean.TRUE.equals(job.get("dryRun")) ? "&eDRY-RUN" : "&a导入")
                + "完成：总数=" + report.get("total") + "，导入=" + report.get("imported")
                + "，跳过=" + report.get("skipped") + "，冲突=" + report.get("conflicts")
                + "，失败=" + report.get("failed") + "，需重置=" + report.get("requiresReset")));
        Object algorithms = report.get("algorithms");
        if (algorithms != null) sender.sendMessage(color("&7算法分布: " + algorithms));
        Object messages = report.get("messages");
        if (messages instanceof List) for (Object message : (List<?>) messages)
            sender.sendMessage(color("&7" + message));
        if (Boolean.TRUE.equals(job.get("dryRun")) && job.get("confirmationToken") != null) {
            sender.sendMessage(color("&e确认令牌 5 分钟内有效，请执行:"));
            sender.sendMessage(color("&f/pluxlogin import authme confirm " + job.get("id") + " "
                    + job.get("confirmationToken")));
        }
    }

    private void usage(CommandSender sender) {
        sender.sendMessage(color("&eAuthMe 导入必须遵循 dry-run -> confirm:"));
        sender.sendMessage(color("&f/pluxlogin import authme dry-run sqlite <文件> [表]"));
        sender.sendMessage(color("&f/pluxlogin import authme dry-run mysql <主机> <端口> <数据库> <用户> <密码> [表] &8(仅服务端控制台)"));
        sender.sendMessage(color("&f/pluxlogin import authme confirm <预检任务ID> <确认令牌>"));
        sender.sendMessage(color("&f/pluxlogin import authme status <任务ID>"));
        sender.sendMessage(color("&7推荐使用 SQLite 离线副本；已有账号不会被覆盖。"));
    }

    private String color(String message) { return Utils.translateColorCodes(message); }
}
