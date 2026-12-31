package com.plux.login.auth;

import com.plux.login.PlayerData;
import com.plux.login.PluxLogin;
import com.plux.login.PluxLogin.PlayerSession;
import com.plux.login.PluxLogin.SessionState;
import com.plux.login.Utils;
import com.plux.login.storage.AsyncDatabaseExecutor;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.entity.Player;

/** Asynchronous, expiring email/QQ binding workflows with session and revision checks. */
public final class BindingService {
    private final PluxLogin plugin;
    private final Map<UUID, PendingBinding> emailBindings = new ConcurrentHashMap<>();
    private final Map<UUID, PendingBinding> qqBindings = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> emailCooldowns = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Long> qqCooldowns = new ConcurrentHashMap<>();
    private final java.util.Set<UUID> requesting = ConcurrentHashMap.newKeySet();

    public BindingService(PluxLogin plugin) { this.plugin = plugin; }

    public void requestEmail(Player player, String email, String expectedOld) {
        PlayerSession session = allowedEmailState(player);
        if (session == null) return;
        if (!plugin.getConfigManager().isEmailEnabled()) { send(player, "email.disabled"); return; }
        String normalized = plugin.getEncryptionService().normalizeEmail(email);
        if (!Utils.isValidEmail(normalized)) { send(player, "email.invalid"); return; }
        UUID uuid = player.getUniqueId();
        if (!requesting.add(uuid)) { send(player, "error.service-busy"); return; }
        long reservedAt = startCooldown(player, uuid, true);
        if (reservedAt < 0L) { requesting.remove(uuid); return; }
        long epoch = session.getEpoch();
        plugin.getAsyncExecutor().database(() -> plugin.getDatabaseManager().findPlayer(uuid)).thenCompose(data -> {
            if (data == null) throw new IllegalArgumentException("not-found");
            String stateError = validateOldValue(data.getEmail(), expectedOld);
            if (stateError != null) throw new IllegalArgumentException(stateError);
            String code = Utils.generateCode(6);
            PendingBinding pending = new PendingBinding(normalized,
                    plugin.getAuthenticationService().digestCode(uuid, "email", code), data.getRevision(),
                    plugin.getConfigManager().getEmailCodeValidity());
            emailBindings.put(uuid, pending);
            return plugin.getAsyncExecutor().email(() -> plugin.getEmailManager().sendVerificationCode(normalized, code))
                    .thenApply(sent -> { if (!sent) emailBindings.remove(uuid, pending); return sent; });
        }).whenComplete((sent, error) -> {
            requesting.remove(uuid);
            if (error != null || !Boolean.TRUE.equals(sent)) emailCooldowns.remove(uuid, reservedAt);
            plugin.getPlatformScheduler().runAtPlayer(player, () -> {
                if (!isCurrent(player, session, epoch)) return;
                if (error != null) requestError(player, error, true);
                else if (Boolean.TRUE.equals(sent)) { send(player, "email.code-sent"); send(player, "email.need-verify"); }
                else send(player, "error.email-error");
            });
        });
    }

    public void confirmEmail(Player player, String code) {
        PlayerSession session = allowedEmailState(player);
        if (session == null) return;
        UUID uuid = player.getUniqueId();
        PendingBinding pending = emailBindings.get(uuid);
        if (!validPending(player, pending, code, "email")) return;
        long epoch = session.getEpoch();
        if (!beginConfirmation(player, pending)) return;
        plugin.getAsyncExecutor().database(() -> sessionCurrent(session, epoch)
                        && plugin.getDatabaseManager().updateEmailStrict(uuid, pending.value, pending.revision))
                .whenComplete((updated, error) -> plugin.getPlatformScheduler().runAtPlayer(player, () -> {
                    endConfirmation(pending);
                    if (!isCurrent(player, session, epoch)) return;
                    if (error != null) confirmationError(player, error, true);
                    else if (Boolean.TRUE.equals(updated)) {
                        emailBindings.remove(uuid, pending);
                        send(player, "email.bind-success");
                        plugin.getAuditLogger().log(player.getName(), "EMAIL_BIND", uuid.toString(), true, "verified");
                        plugin.getAuthenticationService().onEmailBound(player);
                    } else { emailBindings.remove(uuid, pending); send(player, "email.bind-failed"); }
                }));
    }

    public void requestQQ(Player player, String qq, String expectedOld) {
        PlayerSession session = authenticated(player);
        if (session == null) return;
        if (!plugin.getConfigManager().isQQEnabled()) { send(player, "qq.disabled"); return; }
        String normalized = plugin.getEncryptionService().normalizeQQ(qq);
        if (!Utils.isValidQQ(normalized)) { send(player, "qq.invalid"); return; }
        UUID uuid = player.getUniqueId();
        if (!requesting.add(uuid)) { send(player, "error.service-busy"); return; }
        long reservedAt = startCooldown(player, uuid, false);
        if (reservedAt < 0L) { requesting.remove(uuid); return; }
        long epoch = session.getEpoch();
        plugin.getAsyncExecutor().database(() -> plugin.getDatabaseManager().findPlayer(uuid)).thenCompose(data -> {
            if (data == null) throw new IllegalArgumentException("not-found");
            String stateError = validateOldValue(data.getQq(), expectedOld);
            if (stateError != null) throw new IllegalArgumentException(stateError);
            String code = Utils.generateCode(6);
            PendingBinding pending = new PendingBinding(normalized,
                    plugin.getAuthenticationService().digestCode(uuid, "qq", code), data.getRevision(),
                    plugin.getConfigManager().getQQCodeValidity());
            qqBindings.put(uuid, pending);
            String recipient = normalized + "@" + plugin.getConfigManager().getQQEmailDomain();
            int minutes = Math.max(1, (plugin.getConfigManager().getQQCodeValidity() + 59) / 60);
            return plugin.getAsyncExecutor().email(() -> plugin.getEmailManager().sendEmail(recipient,
                    "PluxLogin QQ 验证", "您的验证码是: " + code + "\n有效期 " + minutes + " 分钟。\n- PluxLogin"))
                    .thenApply(sent -> { if (!sent) qqBindings.remove(uuid, pending); return sent; });
        }).whenComplete((sent, error) -> {
            requesting.remove(uuid);
            if (error != null || !Boolean.TRUE.equals(sent)) qqCooldowns.remove(uuid, reservedAt);
            plugin.getPlatformScheduler().runAtPlayer(player, () -> {
                if (!isCurrent(player, session, epoch)) return;
                if (error != null) requestError(player, error, false);
                else if (Boolean.TRUE.equals(sent)) { send(player, "qq.code-sent"); send(player, "qq.need-verify"); }
                else send(player, "error.email-error");
            });
        });
    }

    public void confirmQQ(Player player, String code) {
        PlayerSession session = authenticated(player);
        if (session == null) return;
        UUID uuid = player.getUniqueId();
        PendingBinding pending = qqBindings.get(uuid);
        if (!validPending(player, pending, code, "qq")) return;
        long epoch = session.getEpoch();
        if (!beginConfirmation(player, pending)) return;
        plugin.getAsyncExecutor().database(() -> sessionCurrent(session, epoch)
                        && plugin.getDatabaseManager().updateQQStrict(uuid, pending.value, pending.revision))
                .whenComplete((updated, error) -> plugin.getPlatformScheduler().runAtPlayer(player, () -> {
                    endConfirmation(pending);
                    if (!isCurrent(player, session, epoch)) return;
                    if (error != null) confirmationError(player, error, false);
                    else if (Boolean.TRUE.equals(updated)) {
                        qqBindings.remove(uuid, pending);
                        send(player, "qq.bind-success");
                        plugin.getAuditLogger().log(player.getName(), "QQ_BIND", uuid.toString(), true, "verified");
                    } else { qqBindings.remove(uuid, pending); send(player, "qq.bind-failed"); }
                }));
    }

    public void clear(UUID uuid) {
        emailBindings.remove(uuid); qqBindings.remove(uuid);
        emailCooldowns.remove(uuid); qqCooldowns.remove(uuid);
        requesting.remove(uuid);
    }

    /** 返回本次预留的冷却时间戳；被拒绝时返回 -1。 */
    private long startCooldown(Player player, UUID uuid, boolean email) {
        Map<UUID, PendingBinding> pendingMap = email ? emailBindings : qqBindings;
        PendingBinding pending = pendingMap.get(uuid);
        if (pending != null && pending.expired()) pendingMap.remove(uuid, pending);
        else if (pending != null) {
            send(player, email ? "email.need-verify" : "qq.need-verify");
            return -1L;
        }
        ConcurrentHashMap<UUID, Long> cooldowns = email ? emailCooldowns : qqCooldowns;
        long now = System.currentTimeMillis();
        long cooldown = (email ? plugin.getConfigManager().getEmailCooldown()
                : plugin.getConfigManager().getQQCooldown()) * 1000L;
        synchronized (cooldowns) {
            Long previous = cooldowns.get(uuid);
            if (previous != null && now - previous < cooldown) {
                int remaining = (int) Math.max(1L, (cooldown - (now - previous) + 999L) / 1000L);
                player.sendMessage(plugin.getConfigManager().getPrefix() + (email
                        ? plugin.getConfigManager().getEmailCooldownMessage(remaining)
                        : plugin.getConfigManager().getQQCooldownMessage(remaining)));
                return -1L;
            }
            cooldowns.put(uuid, now);
            return now;
        }
    }

    private boolean validPending(Player player, PendingBinding pending, String code, String type) {
        if (pending == null || pending.expired()) {
            if (pending != null) {
                if ("email".equals(type)) emailBindings.remove(player.getUniqueId(), pending);
                else qqBindings.remove(player.getUniqueId(), pending);
            }
            send(player, type + ".no-pending"); return false;
        }
        String digest = plugin.getAuthenticationService().digestCode(player.getUniqueId(), type, code);
        if (!AuthenticationService.constantTimeEquals(pending.codeDigest, digest)) {
            pending.attempts++;
            if (pending.attempts >= 5) {
                if ("email".equals(type)) emailBindings.remove(player.getUniqueId(), pending);
                else qqBindings.remove(player.getUniqueId(), pending);
            }
            send(player, type + ".code-wrong");
            return false;
        }
        return true;
    }

    private boolean beginConfirmation(Player player, PendingBinding pending) {
        synchronized (pending) {
            if (pending.inFlight) { send(player, "error.service-busy"); return false; }
            pending.inFlight = true; return true;
        }
    }

    private void endConfirmation(PendingBinding pending) {
        synchronized (pending) { pending.inFlight = false; }
    }

    private void requestError(Player player, Throwable error, boolean email) {
        Throwable cause = root(error);
        String reason = cause.getMessage();
        if ("wrong-old".equals(reason)) send(player, email ? "change-email.wrong-old-email" : "change-qq.wrong-old-qq");
        else if ("already-bound".equals(reason)) send(player, email ? "email.already-bound" : "qq.already-bound");
        else if ("not-found".equals(reason)) send(player, "error.player-not-found");
        else if (cause instanceof AsyncDatabaseExecutor.BusyException) send(player, "error.service-busy");
        else send(player, "error.database-error");
    }

    private void confirmationError(Player player, Throwable error, boolean email) {
        Throwable cause = root(error);
        if (cause instanceof com.plux.login.storage.StorageException && cause.getMessage() != null
                && cause.getMessage().contains("已被")) send(player, email ? "email.already-bound" : "qq.already-bound");
        else send(player, "error.database-error");
    }

    private String validateOldValue(String current, String expectedOld) {
        if (current == null && expectedOld == null) return null;
        if (expectedOld == null && current != null && !current.isEmpty()) return "already-bound";
        if (expectedOld != null && (current == null || !current.equalsIgnoreCase(expectedOld))) return "wrong-old";
        return null;
    }

    private PlayerSession allowedEmailState(Player player) {
        PlayerSession session = plugin.getPlayerSession(player.getUniqueId());
        if (session == null || !(session.isLoggedIn() || session.getState() == SessionState.FORCE_EMAIL)) {
            send(player, "error.need-login-first"); return null;
        }
        return session;
    }

    private PlayerSession authenticated(Player player) {
        PlayerSession session = plugin.getPlayerSession(player.getUniqueId());
        if (session == null || !session.isLoggedIn()) { send(player, "error.need-login-first"); return null; }
        return session;
    }

    private boolean sessionCurrent(PlayerSession session, long epoch) {
        return plugin.getPlayerSession(session.getUuid()) == session && session.getEpoch() == epoch;
    }

    private boolean isCurrent(Player player, PlayerSession session, long epoch) {
        return player.isOnline() && sessionCurrent(session, epoch);
    }

    private Throwable root(Throwable error) {
        Throwable current = error;
        while ((current instanceof java.util.concurrent.CompletionException
                || current instanceof java.util.concurrent.ExecutionException) && current.getCause() != null)
            current = current.getCause();
        return current;
    }

    private void send(Player player, String path) {
        player.sendMessage(plugin.getConfigManager().getPrefix() + plugin.getConfigManager().msg(path));
    }

    private static final class PendingBinding {
        private final String value;
        private final String codeDigest;
        private final long revision;
        private final long createdAt = System.currentTimeMillis();
        private final long validityMillis;
        private int attempts;
        private boolean inFlight;
        private PendingBinding(String value, String codeDigest, long revision, int validitySeconds) {
            this.value = value; this.codeDigest = codeDigest; this.revision = revision;
            this.validityMillis = Math.max(30, validitySeconds) * 1000L;
        }
        private boolean expired() { return System.currentTimeMillis() - createdAt > validityMillis; }
    }
}
