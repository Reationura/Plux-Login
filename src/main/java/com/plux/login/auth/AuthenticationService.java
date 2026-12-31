package com.plux.login.auth;

import com.plux.login.DatabaseManager;
import com.plux.login.PlayerData;
import com.plux.login.PluxLogin;
import com.plux.login.PluxLogin.PlayerSession;
import com.plux.login.PluxLogin.SessionState;
import com.plux.login.security.PasswordService;
import com.plux.login.storage.AsyncDatabaseExecutor;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.entity.Player;

/** Single asynchronous authentication state machine. */
public final class AuthenticationService {
    private final PluxLogin plugin;
    private final DatabaseManager database;
    private final AsyncDatabaseExecutor executor;
    private final Map<UUID, Integer> wrongPasswords = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> totpFailures = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> kickCounts = new ConcurrentHashMap<>();
    private final Map<UUID, PendingTotp> pendingTotp = new ConcurrentHashMap<>();
    private final Map<UUID, PendingReset> pendingResets = new ConcurrentHashMap<>();
    private final Map<UUID, Long> joinTimes = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> fastJoins = new ConcurrentHashMap<>();
    private final Map<UUID, Long> tempBans = new ConcurrentHashMap<>();
    private final Map<UUID, Long> resetCooldowns = new ConcurrentHashMap<>();
    private final java.util.Set<UUID> resetRequests = ConcurrentHashMap.newKeySet();

    public AuthenticationService(PluxLogin plugin) {
        this.plugin = plugin;
        this.database = plugin.getDatabaseManager();
        this.executor = plugin.getAsyncExecutor();
    }

    public void onJoin(Player player) {
        UUID uuid = player.getUniqueId();
        if (!passesJoinRateLimit(player)) return;
        PlayerSession session = new PlayerSession(uuid, player.getName());
        plugin.setPlayerSession(uuid, session);
        long epoch = session.getEpoch();
        executor.database(() -> database.findPlayer(uuid)).whenComplete((data, error) ->
                plugin.getPlatformScheduler().runAtPlayer(player, () -> {
                    if (!isCurrent(player, session, epoch)) return;
                    if (error != null) {
                        session.setState(SessionState.LOCKED);
                        send(player, "error.database-error");
                        player.kickPlayer(message("error.database-error"));
                        return;
                    }
                    if (data == null) {
                        if (plugin.getConfigManager().isCaptchaEnabled()
                                && !player.hasPermission("pluxlogin.bypass.captcha")) {
                            String code = plugin.getCaptchaManager().generateCaptcha(uuid);
                            session.setState(SessionState.CAPTCHA);
                            session.setCaptchaVerified(false);
                            player.sendMessage(plugin.getConfigManager().getRegisterCaptchaMessage(code));
                            startState(player, session, SessionState.CAPTCHA,
                                    plugin.getConfigManager().getCaptchaTimeout());
                        } else {
                            session.setCaptchaVerified(true);
                            startState(player, session, SessionState.REGISTER,
                                    plugin.getConfigManager().getRegistrationTimeout());
                            send(player, "register.need-register");
                        }
                    } else {
                        session.setCaptchaVerified(true);
                        startState(player, session, SessionState.LOGIN, plugin.getConfigManager().getLoginTimeout());
                        send(player, "login.need-login");
                    }
                }));
    }

    private boolean passesJoinRateLimit(Player player) {
        UUID uuid = player.getUniqueId();
        long now = System.currentTimeMillis();
        Long bannedUntil = tempBans.get(uuid);
        if (bannedUntil != null) {
            if (bannedUntil > now) {
                int seconds = (int) Math.max(1L, (bannedUntil - now + 999L) / 1000L);
                player.kickPlayer(plugin.getConfigManager().getAntiBotTempBanKickMessage(seconds));
                return false;
            }
            tempBans.remove(uuid);
        }
        if (!plugin.getConfigManager().isAntiBotEnabled()) return true;
        pruneAntiBotState(now);
        Long previous = joinTimes.put(uuid, now);
        if (previous != null && now - previous < plugin.getConfigManager().getAntiBotMinInterval()) {
            int count = fastJoins.merge(uuid, 1, Integer::sum);
            if (count >= plugin.getConfigManager().getAntiBotMaxFastJoins()) {
                long until = now + plugin.getConfigManager().getAntiBotTempBanDuration() * 1000L;
                tempBans.put(uuid, until);
                fastJoins.remove(uuid);
                player.kickPlayer(plugin.getConfigManager().getAntiBotTempBanKickMessage(
                        (int) plugin.getConfigManager().getAntiBotTempBanDuration()));
                return false;
            }
        } else {
            fastJoins.remove(uuid);
        }
        return true;
    }

    /** 清理长期未重连的防机器人状态，保证跨重连检测有效同时避免 Map 无限增长。 */
    private void pruneAntiBotState(long now) {
        if (joinTimes.size() > 1024) {
            long staleBefore = now - Math.max(600_000L, plugin.getConfigManager().getAntiBotMinInterval() * 10L);
            joinTimes.entrySet().removeIf(entry -> entry.getValue() < staleBefore);
            fastJoins.keySet().removeIf(uuid -> !joinTimes.containsKey(uuid));
        }
        if (tempBans.size() > 1024) tempBans.entrySet().removeIf(entry -> entry.getValue() <= now);
        if (resetCooldowns.size() > 1024) {
            long staleBefore = now - 3_600_000L;
            resetCooldowns.entrySet().removeIf(entry -> entry.getValue() < staleBefore);
        }
    }

    public void onQuit(UUID uuid) {
        PlayerSession session = plugin.getPlayerSession(uuid);
        if (session != null) session.nextEpoch();
        plugin.removePlayerSession(uuid);
        plugin.getCaptchaManager().removeCaptcha(uuid);
        wrongPasswords.remove(uuid);
        totpFailures.remove(uuid);
        pendingTotp.remove(uuid);
        pendingResets.remove(uuid);
        resetRequests.remove(uuid);
        // 注意：kickCounts（累计踢出惩罚）、joinTimes / fastJoins（快速重入检测）必须跨重连保留，
        // 否则防机器人与达到 max-kick-count 后执行惩罚命令的逻辑永远不会触发；它们由 pruneAntiBotState 有界清理。
    }

    public void captcha(Player player, String input) {
        PlayerSession session = plugin.getPlayerSession(player.getUniqueId());
        if (session == null || session.getState() != SessionState.CAPTCHA) {
            send(player, "error.invalid-state");
            return;
        }
        if (!plugin.getCaptchaManager().validateCaptcha(player.getUniqueId(), input)) {
            send(player, "register.captcha-wrong");
            return;
        }
        session.setCaptchaVerified(true);
        startState(player, session, SessionState.REGISTER, plugin.getConfigManager().getRegistrationTimeout());
        send(player, "captcha.success");
    }

    public void login(Player player, String rawPassword) {
        PlayerSession session = plugin.getPlayerSession(player.getUniqueId());
        if (session == null) { send(player, "error.invalid-state"); return; }
        if (session.isLoggedIn()) { send(player, "login.already-logged-in"); return; }
        if (session.getState() != SessionState.LOGIN) { send(player, "error.invalid-state"); return; }
        session.setState(SessionState.AUTHENTICATING);
        session.cancelTasks();
        long epoch = session.getEpoch();
        UUID uuid = player.getUniqueId();
        executor.database(() -> database.findPlayer(uuid)).thenCompose(data -> {
            if (data == null) return CompletableFuture.completedFuture(new LoginAttempt(null, null));
            return executor.password(() -> plugin.getPasswordService().verify(rawPassword, data.getPasswordHash()))
                    .thenApply(verification -> new LoginAttempt(data, verification));
        }).thenCompose(attempt -> {
            if (attempt.data == null || attempt.verification == null || !attempt.verification.isSuccess())
                return CompletableFuture.completedFuture(attempt);
            if (!attempt.verification.needsRehash()) {
                return executor.database(() -> credentialsUnchanged(attempt.data)).thenApply(unchanged -> {
                    attempt.credentialConflict = !unchanged;
                    return attempt;
                });
            }
            return executor.password(() -> plugin.getPasswordService().hash(rawPassword)).thenCompose(hash ->
                    executor.database(() -> database.updatePasswordStrict(player.getUniqueId(), hash,
                            attempt.data.getPasswordHash(), attempt.data.getCredentialVersion()))
            ).thenApply(updated -> { attempt.credentialConflict = !updated; return attempt; });
        }).whenComplete((attempt, error) -> plugin.getPlatformScheduler().runAtPlayer(player, () -> {
            if (!isCurrent(player, session, epoch)) return;
            if (error != null) {
                session.setState(SessionState.LOGIN);
                startState(player, session, SessionState.LOGIN, plugin.getConfigManager().getLoginTimeout());
                send(player, root(error) instanceof AsyncDatabaseExecutor.BusyException
                        ? "error.service-busy" : "error.database-error");
                return;
            }
            if (attempt.data == null) {
                session.setState(SessionState.REGISTER);
                startState(player, session, SessionState.REGISTER, plugin.getConfigManager().getRegistrationTimeout());
                send(player, "login.not-registered");
                return;
            }
            if (attempt.credentialConflict) {
                session.setState(SessionState.LOGIN);
                startState(player, session, SessionState.LOGIN, plugin.getConfigManager().getLoginTimeout());
                send(player, "auth.credential-changed");
                return;
            }
            if (attempt.verification == null || !attempt.verification.isSuccess()) {
                handleWrongPassword(player, session);
                return;
            }
            wrongPasswords.remove(player.getUniqueId());
            kickCounts.remove(player.getUniqueId());
            afterPassword(player, session, attempt.data);
        }));
    }

    private boolean credentialsUnchanged(PlayerData original) {
        PlayerData current = database.findPlayer(original.getUuid());
        return current != null && current.getCredentialVersion() == original.getCredentialVersion()
                && MessageDigest.isEqual(original.getPasswordHash().getBytes(StandardCharsets.UTF_8),
                current.getPasswordHash().getBytes(StandardCharsets.UTF_8));
    }

    private void handleWrongPassword(Player player, PlayerSession session) {
        UUID uuid = player.getUniqueId();
        int count = wrongPasswords.merge(uuid, 1, Integer::sum);
        int max = plugin.getConfigManager().getMaxWrongPassword();
        if (count >= max) {
            wrongPasswords.remove(uuid);
            int kicks = kickCounts.merge(uuid, 1, Integer::sum);
            player.kickPlayer(plugin.getConfigManager().getLoginMaxWrongKickMessage());
            if (kicks >= plugin.getConfigManager().getMaxKickCount()) {
                plugin.executeKickCommands(player.getName());
                kickCounts.remove(uuid);
            }
            return;
        }
        session.setState(SessionState.LOGIN);
        startState(player, session, SessionState.LOGIN, plugin.getConfigManager().getLoginTimeout());
        player.sendMessage(prefix() + plugin.getConfigManager().getLoginWrongPasswordMessage(max - count));
    }

    public void register(Player player, String password, String confirmation) {
        PlayerSession session = plugin.getPlayerSession(player.getUniqueId());
        if (session == null || session.getState() != SessionState.REGISTER) {
            send(player, "error.invalid-state"); return;
        }
        if (!session.isCaptchaVerified()) { send(player, "register.need-captcha"); return; }
        if (!password.equals(confirmation)) { send(player, "register.password-mismatch"); return; }
        String error = validatePassword(password);
        if (error != null) { player.sendMessage(prefix() + error); return; }
        session.setState(SessionState.AUTHENTICATING);
        session.cancelTasks();
        long epoch = session.getEpoch();
        UUID uuid = player.getUniqueId();
        executor.password(() -> plugin.getPasswordService().hash(password)).thenCompose(hash ->
                executor.database(() -> database.insertPlayer(uuid, player.getName(), hash))
        ).whenComplete((inserted, failure) -> plugin.getPlatformScheduler().runAtPlayer(player, () -> {
            if (!isCurrent(player, session, epoch)) return;
            if (failure != null) {
                session.setState(SessionState.REGISTER);
                startState(player, session, SessionState.REGISTER, plugin.getConfigManager().getRegistrationTimeout());
                send(player, "error.database-error");
                return;
            }
            if (!inserted) {
                startState(player, session, SessionState.LOGIN, plugin.getConfigManager().getLoginTimeout());
                send(player, "register.already-registered");
                return;
            }
            send(player, "register.success");
            afterRegistration(player, session);
        }));
    }

    private void afterRegistration(Player player, PlayerSession session) {
        if (requiresEmail(player, null)) {
            startState(player, session, SessionState.FORCE_EMAIL, plugin.getConfigManager().getForceEmailTimeout());
            send(player, "force-email.required");
            send(player, "force-email.prompt");
        } else {
            completeAuthentication(player, session);
        }
    }

    private void afterPassword(Player player, PlayerSession session, PlayerData data) {
        if (data.getTotpSecret() != null && !data.getTotpSecret().isEmpty()) {
            startState(player, session, SessionState.TOTP_VERIFY, plugin.getConfigManager().getLoginTimeout());
            send(player, "totp.need-verify");
            return;
        }
        if (requiresEmail(player, data)) {
            startState(player, session, SessionState.FORCE_EMAIL, plugin.getConfigManager().getForceEmailTimeout());
            send(player, "force-email.required");
            send(player, "force-email.prompt");
            return;
        }
        completeAuthentication(player, session);
    }

    private void afterTotp(Player player, PlayerSession session, PlayerData data) {
        totpFailures.remove(player.getUniqueId());
        if (requiresEmail(player, data)) {
            startState(player, session, SessionState.FORCE_EMAIL, plugin.getConfigManager().getForceEmailTimeout());
            send(player, "force-email.required");
            send(player, "force-email.prompt");
        } else completeAuthentication(player, session);
    }

    private boolean requiresEmail(Player player, PlayerData data) {
        return plugin.getConfigManager().isForceEmailEnabled()
                && !player.hasPermission("pluxlogin.bypass.force-email")
                && (data == null || data.getEmail() == null || data.getEmail().isEmpty());
    }

    public void completeAuthentication(Player player, PlayerSession session) {
        if (session == null || !player.isOnline()) return;
        session.setState(SessionState.AUTHENTICATED);
        session.nextEpoch();
        pendingTotp.remove(player.getUniqueId());
        executor.database(() -> database.updateLastLoginStrict(player.getUniqueId()))
                .whenComplete((updated, error) -> {
                    if (error != null) plugin.getLogger().warning("更新最后登录时间失败: " + root(error).getMessage());
                });
        player.sendMessage(prefix() + plugin.getConfigManager().getLoginSuccessMessage());
        plugin.getConfigManager().executeWelcomeActions(player);
        if (plugin.getUpdateChecker() != null) {
            plugin.getUpdateChecker().notifyAdminOnLogin(player, plugin.getVersion(),
                    plugin.getUpdateChecker().getLatestVersion());
        }
    }

    public void onEmailBound(Player player) {
        PlayerSession session = plugin.getPlayerSession(player.getUniqueId());
        if (session != null && session.getState() == SessionState.FORCE_EMAIL) completeAuthentication(player, session);
    }

    public void logout(Player player) {
        PlayerSession session = plugin.getPlayerSession(player.getUniqueId());
        if (session == null || !session.isLoggedIn()) { send(player, "error.need-login-first"); return; }
        session.nextEpoch();
        clearTemporaryState(player.getUniqueId());
        plugin.getBindingService().clear(player.getUniqueId());
        startState(player, session, SessionState.LOGIN, plugin.getConfigManager().getLoginTimeout());
        send(player, "login.logout-success");
        send(player, "login.need-login");
    }

    public void forceLogout(UUID uuid) {
        plugin.getPlatformScheduler().runGlobal(() -> {
            Player player = org.bukkit.Bukkit.getPlayer(uuid);
            if (player == null || !player.isOnline()) return;
            plugin.getPlatformScheduler().runAtPlayer(player, () -> {
                PlayerSession current = plugin.getPlayerSession(uuid);
                if (current == null) return;
                current.nextEpoch();
                clearTemporaryState(uuid);
                plugin.getBindingService().clear(uuid);
                startState(player, current, SessionState.LOGIN, plugin.getConfigManager().getLoginTimeout());
                player.sendMessage(prefix() + message("admin.force-logout"));
            });
        });
    }

    public void changePassword(Player player, String oldPassword, String newPassword) {
        PlayerSession session = authenticated(player);
        if (session == null) return;
        String validation = validatePassword(newPassword);
        if (validation != null) { player.sendMessage(prefix() + validation); return; }
        if (oldPassword.equals(newPassword)) { send(player, "change-password.same-password"); return; }
        UUID uuid = player.getUniqueId();
        long epoch = session.getEpoch();
        executor.database(() -> database.findPlayer(uuid)).thenCompose(data -> {
            if (data == null) return CompletableFuture.completedFuture(ResetResult.CONFLICT);
            return executor.password(() -> plugin.getPasswordService().verify(oldPassword, data.getPasswordHash()))
                    .thenCompose(verified -> {
                        if (!verified.isSuccess()) return CompletableFuture.completedFuture(ResetResult.WRONG_CODE);
                        return executor.password(() -> plugin.getPasswordService().hash(newPassword)).thenCompose(hash ->
                                executor.database(() -> database.updatePasswordStrict(uuid, hash,
                                        data.getPasswordHash(), data.getCredentialVersion())))
                                .thenApply(ok -> ok ? ResetResult.SUCCESS : ResetResult.CONFLICT);
                    });
        }).whenComplete((result, error) -> plugin.getPlatformScheduler().runAtPlayer(player, () -> {
            if (!isCurrent(player, session, epoch)) return;
            if (error != null) send(player, "error.database-error");
            else if (result == ResetResult.WRONG_CODE) send(player, "change-password.wrong-old-password");
            else if (result != ResetResult.SUCCESS) send(player, "auth.credential-changed");
            else {
                send(player, "change-password.success");
                logout(player);
            }
        }));
    }

    public void requestPasswordReset(Player player, String type) {
        UUID uuid = player.getUniqueId();
        boolean email = "email".equals(type);
        if (email && !plugin.getConfigManager().isEmailEnabled()) { send(player, "email.disabled"); return; }
        if (!email && !plugin.getConfigManager().isQQEnabled()) { send(player, "qq.disabled"); return; }
        // 同一玩家同一时间只允许一个找回请求，避免并发请求重复发送验证码邮件。
        if (!resetRequests.add(uuid)) { send(player, "error.service-busy"); return; }
        long cooldownMillis = Math.max(1L,
                (email ? plugin.getConfigManager().getEmailCooldown()
                        : plugin.getConfigManager().getQQCooldown()) * 1000L);
        long now = System.currentTimeMillis();
        Long previousRequest = resetCooldowns.get(uuid);
        if (previousRequest != null && now - previousRequest < cooldownMillis) {
            resetRequests.remove(uuid);
            int remaining = (int) Math.max(1L, (cooldownMillis - (now - previousRequest) + 999L) / 1000L);
            player.sendMessage(prefix() + (email
                    ? plugin.getConfigManager().getEmailCooldownMessage(remaining)
                    : plugin.getConfigManager().getQQCooldownMessage(remaining)));
            return;
        }
        // 冷却独立于 PendingReset 记录：成功重置或发送失败后仍要遵守冷却，防止重复刷取验证码。
        resetCooldowns.put(uuid, now);
        pendingResets.remove(uuid);
        executor.database(() -> database.findPlayer(uuid)).thenCompose(data -> {
            if (data == null) throw new IllegalStateException("not-registered");
            String target = email ? data.getEmail() : data.getQq();
            if (target == null || target.isEmpty()) throw new IllegalStateException("no-binding");
            String recipient = email ? target : target + "@" + plugin.getConfigManager().getQQEmailDomain();
            String code = com.plux.login.Utils.generateCode(6);
            PendingReset pending = new PendingReset(type, digest(uuid, code), data.getPasswordHash(), data.getCredentialVersion());
            pendingResets.put(uuid, pending);
            return executor.email(() -> plugin.getEmailManager().sendEmail(recipient, "PluxLogin 密码重置",
                    "您的验证码是: " + code + "\n验证码 5 分钟内有效，验证后请使用 /resetpass 完成重置。\n- PluxLogin"))
                    .thenApply(sent -> {
                        if (!sent) pendingResets.remove(uuid, pending);
                        return sent;
                    });
        }).whenComplete((sent, error) -> {
            resetRequests.remove(uuid);
            plugin.getPlatformScheduler().runAtPlayer(player, () -> {
                if (!player.isOnline()) return;
                if (error != null) {
                    Throwable cause = root(error);
                    String reason = cause.getMessage();
                    if ("no-binding".equals(reason))
                        player.sendMessage(prefix() + plugin.getConfigManager().getPasswordResetNoBindingMessage(type));
                    else if ("not-registered".equals(reason)) send(player, "login.not-registered");
                    else if (cause instanceof AsyncDatabaseExecutor.BusyException) send(player, "error.service-busy");
                    else send(player, "error.email-error");
                }
                else if (Boolean.TRUE.equals(sent)) send(player, email
                        ? "password-reset.email-code-sent" : "password-reset.qq-code-sent");
                else send(player, "error.email-error");
            });
        });
    }

    public void resetPassword(Player player, String code, String password, String confirmation) {
        UUID uuid = player.getUniqueId();
        PendingReset pending = pendingResets.get(uuid);
        if (pending == null || pending.expired()) { pendingResets.remove(uuid); send(player, "password-reset.invalid-code"); return; }
        if (!password.equals(confirmation)) { send(player, "register.password-mismatch"); return; }
        String validation = validatePassword(password);
        if (validation != null) { player.sendMessage(prefix() + validation); return; }
        if (!constantTimeEquals(pending.codeDigest, digest(uuid, code))) {
            pending.attempts++;
            if (pending.attempts >= 5) pendingResets.remove(uuid);
            send(player, "password-reset.invalid-code");
            return;
        }
        PlayerSession session = plugin.getPlayerSession(uuid);
        long epoch = session == null ? -1 : session.getEpoch();
        synchronized (pending) {
            if (pending.inFlight) { send(player, "error.service-busy"); return; }
            pending.inFlight = true;
        }
        executor.password(() -> plugin.getPasswordService().hash(password)).thenCompose(hash ->
                executor.database(() -> database.updatePasswordStrict(uuid, hash, pending.oldHash, pending.credentialVersion))
        ).whenComplete((updated, error) -> plugin.getPlatformScheduler().runAtPlayer(player, () -> {
            boolean current = player.isOnline() && (session == null || isCurrent(player, session, epoch));
            if (error != null || !Boolean.TRUE.equals(updated)) {
                synchronized (pending) { pending.inFlight = false; }
                if (current) send(player, error != null ? "error.database-error" : "auth.credential-changed");
                return;
            }
            pendingResets.remove(uuid, pending);
            if (!current) return;
            send(player, "password-reset.success");
            if (session != null) {
                session.nextEpoch();
                startState(player, session, SessionState.LOGIN, plugin.getConfigManager().getLoginTimeout());
            }
        }));
    }

    public void beginTotpSetup(Player player, String password) {
        PlayerSession session = authenticated(player);
        if (session == null) return;
        if (!plugin.getConfigManager().isTOTPEnabled()) { send(player, "totp.feature-disabled"); return; }
        UUID uuid = player.getUniqueId();
        long epoch = session.getEpoch();
        PendingTotp existing = pendingTotp.get(uuid);
        if (existing != null && !existing.expired()) {
            presentTotpSetup(player, existing.secret);
            return;
        }
        if (existing != null) pendingTotp.remove(uuid, existing);
        executor.database(() -> database.findPlayer(uuid)).thenCompose(data -> {
            if (data == null || (data.getTotpSecret() != null && !data.getTotpSecret().isEmpty()))
                throw new IllegalStateException("already-enabled");
            return executor.password(() -> plugin.getPasswordService().verify(password, data.getPasswordHash()))
                    .thenApply(verified -> { if (!verified.isSuccess()) throw new IllegalArgumentException("wrong-password"); return true; });
        }).whenComplete((ignored, error) -> plugin.getPlatformScheduler().runAtPlayer(player, () -> {
            if (!isCurrent(player, session, epoch)) return;
            if (error != null) {
                Throwable cause = root(error);
                if (cause instanceof IllegalArgumentException) send(player, "change-password.wrong-old-password");
                else if (cause instanceof IllegalStateException && "already-enabled".equals(cause.getMessage()))
                    send(player, "totp.already-enabled");
                else send(player, "error.database-error");
                return;
            }
            String secret = plugin.getTOTPManager().generateSecret();
            pendingTotp.put(uuid, new PendingTotp(secret));
            presentTotpSetup(player, secret);
        }));
    }

    private void presentTotpSetup(Player player, String secret) {
        send(player, "totp.setup-pending");
        String uri = plugin.getTOTPManager().generateQRCodeURL(player.getName(), secret,
                plugin.getConfigManager().getTOTPIssuer());
        player.sendMessage(prefix() + message("totp.otpauth").replace("{url}", uri));
        send(player, "totp.need-verify");
    }

    public void disableTotp(Player player, String password, String code) {
        PlayerSession session = authenticated(player);
        if (session == null) return;
        UUID uuid = player.getUniqueId();
        long epoch = session.getEpoch();
        executor.database(() -> database.findPlayer(uuid)).thenCompose(data -> {
            if (data == null || !data.is2FAEnabled())
                return CompletableFuture.completedFuture(DisableResult.NOT_ENABLED);
            return executor.password(() -> plugin.getPasswordService().verify(password, data.getPasswordHash()).isSuccess()
                            && plugin.getTOTPManager().verifyTOTP(data.getTotpSecret(), code))
                    .thenCompose(valid -> valid
                            ? executor.database(() -> database.updateTotpSecretStrict(uuid, null, data.getRevision()))
                                    .thenApply(ok -> ok ? DisableResult.SUCCESS : DisableResult.CONFLICT)
                            : CompletableFuture.completedFuture(DisableResult.INVALID));
        }).whenComplete((result, error) -> plugin.getPlatformScheduler().runAtPlayer(player, () -> {
            if (!isCurrent(player, session, epoch)) return;
            if (error != null) send(player, "error.database-error");
            else if (result == DisableResult.SUCCESS) { clearTemporaryState(uuid); send(player, "totp.disabled"); }
            else if (result == DisableResult.NOT_ENABLED) send(player, "totp.not-enabled");
            else if (result == DisableResult.CONFLICT) send(player, "error.data-changed");
            else send(player, "totp.verify-failed");
        }));
    }

    public void confirmTotp(Player player, String code) {
        UUID uuid = player.getUniqueId();
        PlayerSession session = plugin.getPlayerSession(uuid);
        PendingTotp setup = pendingTotp.get(uuid);
        if (setup != null && session != null && session.isLoggedIn()) { confirmTotpSetup(player, session, setup, code); return; }
        if (session == null || session.getState() != SessionState.TOTP_VERIFY) { send(player, "totp.not-enabled"); return; }
        long epoch = session.getEpoch();
        session.setState(SessionState.AUTHENTICATING);
        session.cancelTasks();
        executor.database(() -> database.findPlayer(uuid)).thenCompose(data -> {
            if (data == null || data.getTotpSecret() == null || data.getTotpSecret().isEmpty())
                throw new IllegalStateException("not-enabled");
            return executor.password(() -> plugin.getTOTPManager().verifyTOTPStep(
                    data.getTotpSecret(), code, System.currentTimeMillis())).thenCompose(step -> {
                if (step < 0 || step <= data.getTotpLastStep()) return CompletableFuture.completedFuture(false);
                return executor.database(() -> database.updateTotpLastStepStrict(uuid, data.getRevision(), step));
            });
        }).whenComplete((verified, error) -> plugin.getPlatformScheduler().runAtPlayer(player, () -> {
            if (!isCurrent(player, session, epoch)) return;
            if (error != null) {
                startState(player, session, SessionState.TOTP_VERIFY, plugin.getConfigManager().getLoginTimeout());
                send(player, "error.database-error");
            } else if (Boolean.TRUE.equals(verified)) {
                executor.database(() -> database.findPlayer(uuid)).whenComplete((data, reloadError) ->
                        plugin.getPlatformScheduler().runAtPlayer(player, () -> {
                            if (!isCurrent(player, session, epoch)) return;
                            if (reloadError != null || data == null) {
                                startState(player, session, SessionState.TOTP_VERIFY, plugin.getConfigManager().getLoginTimeout());
                                send(player, "error.database-error");
                            } else afterTotp(player, session, data);
                        }));
            } else handleTotpFailure(player, session);
        }));
    }

    private void handleTotpFailure(Player player, PlayerSession session) {
        UUID uuid = player.getUniqueId();
        int failures = totpFailures.merge(uuid, 1, Integer::sum);
        if (failures >= plugin.getConfigManager().getMaxWrongPassword()) {
            totpFailures.remove(uuid);
            player.kickPlayer(message("totp.verify-failed"));
            return;
        }
        startState(player, session, SessionState.TOTP_VERIFY, plugin.getConfigManager().getLoginTimeout());
        send(player, "totp.verify-failed");
    }

    private void confirmTotpSetup(Player player, PlayerSession session, PendingTotp setup, String code) {
        UUID uuid = player.getUniqueId();
        if (setup.expired()) { pendingTotp.remove(uuid, setup); send(player, "totp.code-expired"); return; }
        long epoch = session.getEpoch();
        synchronized (setup) {
            if (setup.inFlight) { send(player, "error.service-busy"); return; }
            setup.inFlight = true;
        }
        executor.password(() -> plugin.getTOTPManager().verifyTOTP(setup.secret, code)).thenCompose(valid -> {
            if (!valid) return CompletableFuture.completedFuture(false);
            return executor.database(() -> {
                PlayerData data = database.findPlayer(uuid);
                return data != null && !data.is2FAEnabled()
                        && database.updateTotpSecretStrict(uuid, setup.secret, data.getRevision());
            });
        }).whenComplete((updated, error) -> plugin.getPlatformScheduler().runAtPlayer(player, () -> {
            synchronized (setup) { setup.inFlight = false; }
            if (!isCurrent(player, session, epoch) || session.getState() != SessionState.AUTHENTICATED) return;
            if (error != null) send(player, "error.database-error");
            else if (Boolean.TRUE.equals(updated)) { pendingTotp.remove(uuid, setup); send(player, "totp.enabled"); }
            else send(player, "totp.verify-failed");
        }));
    }

    public void clearTemporaryState(UUID uuid) {
        pendingTotp.remove(uuid); pendingResets.remove(uuid); wrongPasswords.remove(uuid); totpFailures.remove(uuid);
    }

    private PlayerSession authenticated(Player player) {
        PlayerSession session = plugin.getPlayerSession(player.getUniqueId());
        if (session == null || !session.isLoggedIn()) { send(player, "error.need-login-first"); return null; }
        return session;
    }

    public void startState(Player player, PlayerSession session, SessionState state, int timeoutSeconds) {
        session.setState(state);
        session.setDeadline(System.currentTimeMillis() + Math.max(5, timeoutSeconds) * 1000L);
        session.setRemainingTime(Math.max(5, timeoutSeconds));
        if (plugin.getPlayerListener() != null) plugin.getPlayerListener().startPromptTask(player, session);
    }

    private String validatePassword(String password) {
        if (password.length() < plugin.getConfigManager().getMinPasswordLength())
            return plugin.getConfigManager().getRegisterPasswordTooShortMessage(plugin.getConfigManager().getMinPasswordLength());
        if (password.length() > plugin.getConfigManager().getMaxPasswordLength())
            return plugin.getConfigManager().getRegisterPasswordTooLongMessage(plugin.getConfigManager().getMaxPasswordLength());
        if (!plugin.getConfigManager().getPasswordPattern().matcher(password).matches())
            return plugin.getConfigManager().getRegisterPasswordInvalidMessage();
        return null;
    }

    private boolean isCurrent(Player player, PlayerSession session, long epoch) {
        return player.isOnline() && plugin.getPlayerSession(player.getUniqueId()) == session && session.getEpoch() == epoch;
    }

    private String digest(UUID uuid, String code) {
        return plugin.getEncryptionService().blindIndex("password-reset:" + uuid, code.trim());
    }

    static boolean constantTimeEquals(String left, String right) {
        return left != null && right != null && MessageDigest.isEqual(
                left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));
    }

    String digestCode(UUID uuid, String type, String code) {
        return plugin.getEncryptionService().blindIndex("binding:" + type + ":" + uuid, code.trim());
    }

    private String message(String path) { return plugin.getConfigManager().msg(path); }
    private String prefix() { return plugin.getConfigManager().getPrefix(); }
    private void send(Player player, String path) { player.sendMessage(prefix() + message(path)); }

    private Throwable root(Throwable error) {
        Throwable current = error;
        while ((current instanceof java.util.concurrent.CompletionException
                || current instanceof java.util.concurrent.ExecutionException) && current.getCause() != null)
            current = current.getCause();
        return current;
    }

    private static final class LoginAttempt {
        private final PlayerData data;
        private final PasswordService.Verification verification;
        private boolean credentialConflict;
        private LoginAttempt(PlayerData data, PasswordService.Verification verification) {
            this.data = data; this.verification = verification;
        }
    }

    private enum ResetResult { SUCCESS, WRONG_CODE, CONFLICT }

    private enum DisableResult { SUCCESS, NOT_ENABLED, CONFLICT, INVALID }

    private static final class PendingTotp {
        private final String secret;
        private final long createdAt = System.currentTimeMillis();
        private boolean inFlight;
        private PendingTotp(String secret) { this.secret = secret; }
        private boolean expired() { return System.currentTimeMillis() - createdAt > 300_000L; }
    }

    private static final class PendingReset {
        private final String type;
        private final String codeDigest;
        private final String oldHash;
        private final long credentialVersion;
        private final long createdAt = System.currentTimeMillis();
        private int attempts;
        private boolean inFlight;
        private PendingReset(String type, String codeDigest, String oldHash, long credentialVersion) {
            this.type = type; this.codeDigest = codeDigest; this.oldHash = oldHash; this.credentialVersion = credentialVersion;
        }
        private boolean expired() { return System.currentTimeMillis() - createdAt > 300_000L; }
    }
}
