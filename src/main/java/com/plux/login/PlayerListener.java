package com.plux.login;

import com.plux.login.PluxLogin.PlayerSession;
import com.plux.login.PluxLogin.SessionState;
import com.plux.login.platform.PlatformScheduler;
import java.util.Locale;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.*;

public final class PlayerListener implements Listener {
    private final PluxLogin plugin;

    public PlayerListener(PluxLogin plugin) { this.plugin = plugin; }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerJoin(PlayerJoinEvent event) {
        plugin.getAuthenticationService().onJoin(event.getPlayer());
        plugin.getConfigManager().executeJoinActions(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onPlayerQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        plugin.getAuthenticationService().onQuit(uuid);
        plugin.getBindingService().clear(uuid);
        plugin.getConfigManager().cancelWelcomeTask(uuid);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onAsyncPlayerChat(AsyncPlayerChatEvent event) {
        if (!authenticated(event.getPlayer())) {
            event.setCancelled(true);
            Player player = event.getPlayer();
            plugin.getPlatformScheduler().runAtPlayer(player, () ->
                    player.sendMessage(plugin.getConfigManager().getPrefix() + message("restrictions.chat-denied")));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerCommandPreprocess(PlayerCommandPreprocessEvent event) {
        Player player = event.getPlayer();
        PlayerSession session = plugin.getPlayerSession(player.getUniqueId());
        if (session != null && session.isLoggedIn()) return;
        String command = commandToken(event.getMessage());
        if (commandAllowed(session, command)) return;
        event.setCancelled(true);
        player.sendMessage(plugin.getConfigManager().getPrefix() + message("restrictions.command-denied"));
    }

    private boolean commandAllowed(PlayerSession session, String command) {
        if ("pluxlogin".equals(command)) return false;
        if (session != null && session.getState() == SessionState.TOTP_VERIFY)
            return command.equals("2fac") || command.equals("resetpass");
        if (session != null && session.getState() == SessionState.FORCE_EMAIL)
            return command.equals("mail") || command.equals("mailc") || command.equals("resetpass");
        for (String allowed : plugin.getConfigManager().getAllowedCommands()) {
            if (command.equals(allowed.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    private String commandToken(String message) {
        String value = message == null ? "" : message.trim();
        if (value.startsWith("/")) value = value.substring(1);
        int space = value.indexOf(' ');
        if (space >= 0) value = value.substring(0, space);
        int namespace = value.indexOf(':');
        if (namespace >= 0) value = value.substring(namespace + 1);
        return value.toLowerCase(Locale.ROOT);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerMove(PlayerMoveEvent event) {
        if (!authenticated(event.getPlayer()) && event.getTo() != null
                && (event.getFrom().getX() != event.getTo().getX()
                || event.getFrom().getY() != event.getTo().getY()
                || event.getFrom().getZ() != event.getTo().getZ())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) { if (!authenticated(event.getPlayer())) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) { if (!authenticated(event.getPlayer())) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) { if (!authenticated(event.getPlayer())) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent event) { if (!authenticated(event.getPlayer())) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPickup(PlayerPickupItemEvent event) { if (!authenticated(event.getPlayer())) event.setCancelled(true); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryOpen(InventoryOpenEvent event) {
        if (event.getPlayer() instanceof Player && !authenticated((Player) event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryClick(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player && !authenticated((Player) event.getWhoClicked())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInventoryDrag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player && !authenticated((Player) event.getWhoClicked())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player && !authenticated((Player) event.getEntity())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onOutgoingDamage(EntityDamageByEntityEvent event) {
        if (event.getDamager() instanceof Player && !authenticated((Player) event.getDamager())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onInteractEntity(PlayerInteractEntityEvent event) {
        if (!authenticated(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onConsume(PlayerItemConsumeEvent event) {
        if (!authenticated(event.getPlayer())) event.setCancelled(true);
    }

    public void startPromptTask(Player player, PlayerSession session) {
        session.cancelTasks();
        session.setLastTitleSecond(Long.MIN_VALUE);
        session.setLastActionbarSecond(Long.MIN_VALUE);
        long epoch = session.getEpoch();
        SessionState expected = session.getState();
        PlatformScheduler.TaskHandle handle = plugin.getPlatformScheduler().runAtPlayerTimer(player, () -> {
            if (!player.isOnline() || plugin.getPlayerSession(player.getUniqueId()) != session
                    || session.getEpoch() != epoch || session.getState() != expected || session.isLoggedIn()) {
                session.cancelTasks(); return;
            }
            long millis = session.getDeadline() - System.currentTimeMillis();
            int remaining = (int) Math.max(0L, (millis + 999L) / 1000L);
            session.setRemainingTime(remaining);
            if (millis <= 0L) {
                session.cancelTasks();
                player.kickPlayer(timeoutMessage(expected));
                return;
            }
            long second = remaining;
            long lastTitle = session.getLastTitleSecond();
            if (plugin.getConfigManager().isTitleEnabled()
                    && (lastTitle == Long.MIN_VALUE || lastTitle - second >= Math.max(1, plugin.getConfigManager().getTitleInterval()))) {
                session.setLastTitleSecond(second);
                sendPromptTitle(player, expected, remaining);
            }
            long lastActionbar = session.getLastActionbarSecond();
            if (plugin.getConfigManager().isActionbarEnabled()
                    && (lastActionbar == Long.MIN_VALUE || lastActionbar - second >= Math.max(1, plugin.getConfigManager().getActionbarInterval()))) {
                session.setLastActionbarSecond(second);
                plugin.getNMSAdapter().sendActionBar(player, actionbar(expected, remaining));
            }
        }, 1L, 20L);
        session.setPromptTask(handle);
        if (plugin.getConfigManager().isTitleEnabled()) {
            session.setLastTitleSecond(session.getRemainingTime());
            sendPromptTitle(player, expected, Math.max(1, session.getRemainingTime()));
        }
    }

    private void sendPromptTitle(Player player, SessionState state, int remaining) {
        if ((state == SessionState.CAPTCHA && !plugin.getConfigManager().isCaptchaTitleEnabled())
                || (state == SessionState.REGISTER && !plugin.getConfigManager().isRegisterTitleEnabled())
                || (state == SessionState.LOGIN && !plugin.getConfigManager().isLoginTitleEnabled())) return;
        String title;
        String subtitle;
        switch (state) {
            case CAPTCHA:
                title = plugin.getConfigManager().getCaptchaTitle();
                subtitle = plugin.getConfigManager().getCaptchaSubtitle(remaining); break;
            case REGISTER:
                title = plugin.getConfigManager().getRegisterTitle();
                subtitle = plugin.getConfigManager().getRegisterSubtitle(remaining); break;
            case LOGIN:
                title = plugin.getConfigManager().getLoginTitle();
                subtitle = plugin.getConfigManager().getLoginSubtitle(remaining); break;
            case FORCE_EMAIL:
                title = Utils.translateColorCodes("&c必须绑定邮箱");
                subtitle = Utils.translateColorCodes("&6/mail <邮箱> &7剩余 " + remaining + "s"); break;
            case TOTP_VERIFY:
                title = Utils.translateColorCodes("&e2FA 验证");
                subtitle = Utils.translateColorCodes("&6/2fac <验证码> &7剩余 " + remaining + "s"); break;
            default: return;
        }
        plugin.getNMSAdapter().sendTitle(player, title, subtitle, 0, 45, 0);
    }

    private String actionbar(SessionState state, int remaining) {
        switch (state) {
            case CAPTCHA: return plugin.getConfigManager().getCaptchaActionbar(remaining);
            case REGISTER: return plugin.getConfigManager().getRegisterActionbar(remaining);
            case LOGIN: return plugin.getConfigManager().getLoginActionbar(remaining);
            case FORCE_EMAIL: return Utils.translateColorCodes("&c[邮箱绑定] &e/mail <邮箱> &7剩余 " + remaining + "s");
            case TOTP_VERIFY: return Utils.translateColorCodes("&e[2FA] &e/2fac <验证码> &7剩余 " + remaining + "s");
            default: return "";
        }
    }

    private String timeoutMessage(SessionState state) {
        if (state == SessionState.LOGIN || state == SessionState.AUTHENTICATING)
            return plugin.getConfigManager().getLoginTimeoutKickMessage();
        if (state == SessionState.FORCE_EMAIL) return plugin.getConfigManager().getForceEmailKickMessage();
        if (state == SessionState.TOTP_VERIFY) return message("totp.code-expired");
        return plugin.getConfigManager().getRegisterTimeoutKickMessage();
    }

    private boolean authenticated(Player player) {
        PlayerSession session = plugin.getPlayerSession(player.getUniqueId());
        return session != null && session.isLoggedIn();
    }

    private String message(String path) { return plugin.getConfigManager().msg(path); }
}
