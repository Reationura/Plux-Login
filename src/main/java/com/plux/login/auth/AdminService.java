package com.plux.login.auth;

import com.plux.login.PlayerData;
import com.plux.login.PluxLogin;
import com.plux.login.storage.AsyncDatabaseExecutor;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

/** Shared application service for game GUI, REST API and local console. */
public final class AdminService {
    private final PluxLogin plugin;
    private final AsyncDatabaseExecutor executor;

    public AdminService(PluxLogin plugin) { this.plugin = plugin; this.executor = plugin.getAsyncExecutor(); }

    public CompletableFuture<PlayerPage> players(int offset, int size, String search) {
        int boundedSize = Math.max(1, Math.min(size, 100));
        int boundedOffset = Math.max(0, offset);
        String clean = search == null ? "" : search.trim();
        return executor.database(() -> {
            List<PlayerData> rows = plugin.getDatabaseManager().listPlayers(boundedOffset, boundedSize, clean);
            int total = plugin.getDatabaseManager().countPlayers(clean);
            return new PlayerPage(rows, total, boundedOffset, boundedSize);
        });
    }

    public CompletableFuture<PlayerData> player(UUID uuid) {
        return executor.database(() -> plugin.getDatabaseManager().findPlayer(uuid));
    }

    public CompletableFuture<Dashboard> dashboard() {
        CompletableFuture<int[]> online = new CompletableFuture<>();
        try {
            plugin.getPlatformScheduler().runGlobal(() -> {
                try {
                    online.complete(new int[]{
                            Bukkit.getOnlinePlayers().size(), Bukkit.getMaxPlayers(), plugin.getPlayerSessions().size()});
                } catch (Throwable error) {
                    online.completeExceptionally(error);
                }
            });
        } catch (Throwable error) {
            // 调度失败时必须完成 future，否则调用方（REST/控制台/GUI）会一直等待超时。
            online.completeExceptionally(error);
        }
        return online.thenCompose(counts -> executor.database(() -> new Dashboard(counts[0], counts[1], counts[2],
                plugin.getDatabaseManager().getRegisteredCount(), plugin.getDatabaseManager().isHealthy(),
                plugin.getDatabaseManager().isMySQL() ? "MySQL" : "SQLite",
                executor.getQueueSize(), plugin.getVersion(), plugin.getEncryptionService().getKeyId())));
    }

    public CompletableFuture<OperationResult> resetPassword(String actor, UUID uuid, long expectedRevision) {
        String temporary = temporaryPassword();
        return executor.database(() -> plugin.getDatabaseManager().findPlayer(uuid)).thenCompose(data -> {
            if (data == null) return CompletableFuture.completedFuture(new OperationResult(false, "账号不存在", null));
            if (data.getRevision() != expectedRevision)
                return CompletableFuture.completedFuture(new OperationResult(false, "账号数据已变化，请重新读取", null));
            return executor.password(() -> plugin.getPasswordService().hash(temporary)).thenCompose(hash ->
                    executor.database(() -> plugin.getDatabaseManager().updatePasswordStrict(uuid, hash,
                            data.getPasswordHash(), data.getCredentialVersion(), expectedRevision)))
                    .thenApply(updated -> {
                        audit(actor, "RESET_PASSWORD", uuid, updated);
                        if (updated) forceLogout(actor, uuid);
                        return new OperationResult(updated, updated ? "密码已重置，现有会话已撤销" : "账号凭据已变化", updated ? temporary : null);
                    });
        });
    }

    public CompletableFuture<OperationResult> unbindEmail(String actor, UUID uuid, long expectedRevision) {
        return updateBinding(actor, uuid, expectedRevision, "UNBIND_EMAIL", true, false);
    }

    public CompletableFuture<OperationResult> unbindQQ(String actor, UUID uuid, long expectedRevision) {
        return updateBinding(actor, uuid, expectedRevision, "UNBIND_QQ", false, false);
    }

    public CompletableFuture<OperationResult> disableTotp(String actor, UUID uuid, long expectedRevision) {
        return updateBinding(actor, uuid, expectedRevision, "DISABLE_2FA", false, true);
    }

    private CompletableFuture<OperationResult> updateBinding(String actor, UUID uuid, long expectedRevision,
                                                              String action, boolean email, boolean totp) {
        return executor.database(() -> {
            PlayerData data = plugin.getDatabaseManager().findPlayer(uuid);
            if (data == null || data.getRevision() != expectedRevision) return false;
            if (totp && !data.is2FAEnabled()) return false;
            if (!totp && email && (data.getEmail() == null || data.getEmail().isEmpty())) return false;
            if (!totp && !email && (data.getQq() == null || data.getQq().isEmpty())) return false;
            return totp ? plugin.getDatabaseManager().updateTotpSecretStrict(uuid, null, expectedRevision)
                    : email ? plugin.getDatabaseManager().updateEmailStrict(uuid, null, expectedRevision)
                    : plugin.getDatabaseManager().updateQQStrict(uuid, null, expectedRevision);
        }).thenApply(updated -> {
            audit(actor, action, uuid, updated);
            if (updated) forceLogout(actor, uuid);
            return new OperationResult(updated, updated ? "操作成功，目标需重新登录" : "账号不存在、状态未变化或数据版本冲突", null);
        });
    }

    public CompletableFuture<OperationResult> delete(String actor, UUID uuid, long expectedRevision) {
        return executor.database(() -> plugin.getDatabaseManager().deletePlayerStrict(uuid, expectedRevision)).thenApply(deleted -> {
            audit(actor, "DELETE_ACCOUNT", uuid, deleted);
            if (deleted) {
                plugin.getPlatformScheduler().runGlobal(() -> {
                    Player target = Bukkit.getPlayer(uuid);
                    if (target != null) plugin.getPlatformScheduler().runAtPlayer(target, () -> {
                        plugin.getAuthenticationService().onQuit(uuid);
                        target.kickPlayer(plugin.getConfigManager().msg("admin.account-deleted"));
                    });
                });
            }
            return new OperationResult(deleted, deleted ? "账号已删除" : "账号不存在", null);
        });
    }

    public void forceLogout(String actor, UUID uuid) {
        plugin.getPlatformScheduler().runGlobal(() -> {
            Player target = Bukkit.getPlayer(uuid);
            if (target != null && target.isOnline()) {
                plugin.getPlatformScheduler().runAtPlayer(target, () -> {
                    PluxLogin.PlayerSession session = plugin.getPlayerSession(uuid);
                    if (session != null) {
                        session.nextEpoch();
                        plugin.getAuthenticationService().clearTemporaryState(uuid);
                        plugin.getBindingService().clear(uuid);
                        plugin.getAuthenticationService().startState(target, session,
                                PluxLogin.SessionState.LOGIN, plugin.getConfigManager().getLoginTimeout());
                        target.sendMessage(plugin.getConfigManager().getPrefix()
                                + plugin.getConfigManager().msg("admin.force-logout"));
                    }
                });
            }
            audit(actor, "FORCE_LOGOUT", uuid, true);
        });
    }

    public boolean reload(String actor) {
        try {
            plugin.getConfigManager().loadConfig();
            plugin.getEmailManager().reload();
            plugin.getPasswordService().setBcryptCost(plugin.getConfigManager().getBcryptCost());
            plugin.getLogger().info("配置已重载（密码策略/邮件/消息/显示/动作即时生效；"
                    + "存储类型、异步线程池、REST API 与本地控制台监听配置需重启服务器）。");
            audit(actor, "RELOAD", "configuration", true);
            return true;
        } catch (RuntimeException error) {
            audit(actor, "RELOAD", "configuration", false);
            return false;
        }
    }

    private void audit(String actor, String action, UUID uuid, boolean success) {
        audit(actor, action, uuid.toString(), success);
    }

    private void audit(String actor, String action, String target, boolean success) {
        plugin.getAuditLogger().log(actor, action, target, success, "");
    }

    private String temporaryPassword() {
        final char[] chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#$%".toCharArray();
        StringBuilder value = new StringBuilder(18);
        for (int i = 0; i < 18; i++) value.append(chars[com.plux.login.Utils.getSecureRandom().nextInt(chars.length)]);
        return value.toString();
    }

    public static String maskEmail(String email) {
        if (email == null || email.isEmpty()) return "";
        int at = email.indexOf('@');
        if (at <= 1) return "***";
        return email.substring(0, 1) + "***" + email.substring(at);
    }

    public static String maskQQ(String qq) {
        if (qq == null || qq.isEmpty()) return "";
        return qq.length() <= 4 ? "****" : qq.substring(0, 2) + "****" + qq.substring(qq.length() - 2);
    }

    public static final class PlayerPage {
        private final List<PlayerData> players; private final int total; private final int offset; private final int size;
        public PlayerPage(List<PlayerData> players, int total, int offset, int size) {
            this.players = players; this.total = total; this.offset = offset; this.size = size;
        }
        public List<PlayerData> getPlayers() { return players; }
        public int getTotal() { return total; }
        public int getOffset() { return offset; }
        public int getSize() { return size; }
    }

    public static final class Dashboard {
        public final int online, maxPlayers, activeSessions, registered, queueDepth;
        public final boolean databaseHealthy; public final String databaseType, version, keyId;
        private Dashboard(int online, int maxPlayers, int activeSessions, int registered, boolean healthy,
                          String type, int queueDepth, String version, String keyId) {
            this.online = online; this.maxPlayers = maxPlayers; this.activeSessions = activeSessions;
            this.registered = registered; this.databaseHealthy = healthy; this.databaseType = type;
            this.queueDepth = queueDepth; this.version = version; this.keyId = keyId;
        }
    }

    public static final class OperationResult {
        private final boolean success; private final String message; private final String temporaryPassword;
        public OperationResult(boolean success, String message, String temporaryPassword) {
            this.success = success; this.message = message; this.temporaryPassword = temporaryPassword;
        }
        public boolean isSuccess() { return success; }
        public String getMessage() { return message; }
        public String getTemporaryPassword() { return temporaryPassword; }
    }
}
