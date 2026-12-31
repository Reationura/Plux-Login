package com.plux.login;

import com.plux.login.importer.authme.ImportCommandHandler;
import com.plux.login.web.console.LocalWebConsole;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;

/** Protocol adapter only; business logic lives in application services. */
public final class CommandHandler implements CommandExecutor {
    private final PluxLogin plugin;

    public CommandHandler(PluxLogin plugin) { this.plugin = plugin; }

    public void registerCommands() {
        String[] commands = {"login", "l", "register", "reg", "captcha", "mail", "mailc", "qq", "qqc",
                "logout", "regdel", "mailzhpass", "qqzhpass", "resetpass", "changepass", "cpss", "changepassword",
                "changemail", "cmail", "changeqq", "cq", "pluxlogin", "2fa", "2fac"};
        for (String name : commands) {
            if (plugin.getCommand(name) != null) plugin.getCommand(name).setExecutor(this);
        }
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        switch (command.getName().toLowerCase()) {
            case "l": case "login": return login(sender, args);
            case "register": case "reg": return register(sender, args);
            case "captcha": return captcha(sender, args);
            case "mail": return mail(sender, args);
            case "mailc": return mailConfirm(sender, args);
            case "qq": return qq(sender, args);
            case "qqc": return qqConfirm(sender, args);
            case "logout": return logout(sender);
            case "regdel": return deleteRegistration(sender, args);
            case "mailzhpass": return resetRequest(sender, "email");
            case "qqzhpass": return resetRequest(sender, "qq");
            case "resetpass": return resetPassword(sender, args);
            case "changepass": case "cpss": case "changepassword": return changePassword(sender, args);
            case "changemail": case "cmail": return changeEmail(sender, args);
            case "changeqq": case "cq": return changeQQ(sender, args);
            case "2fa": return totp(sender, args);
            case "2fac": return totpConfirm(sender, args);
            case "pluxlogin": return main(sender, args);
            default: return false;
        }
    }

    private boolean login(CommandSender sender, String[] args) {
        Player player = player(sender); if (player == null) return true;
        if (args.length != 1) { usage(player, "misc.usage-login"); return true; }
        plugin.getAuthenticationService().login(player, args[0]); return true;
    }

    private boolean register(CommandSender sender, String[] args) {
        Player player = player(sender); if (player == null) return true;
        if (args.length != 2) { usage(player, "misc.usage-register"); return true; }
        plugin.getAuthenticationService().register(player, args[0], args[1]); return true;
    }

    private boolean captcha(CommandSender sender, String[] args) {
        Player player = player(sender); if (player == null) return true;
        if (args.length != 1) { usage(player, "misc.usage-captcha"); return true; }
        plugin.getAuthenticationService().captcha(player, args[0]); return true;
    }

    private boolean mail(CommandSender sender, String[] args) {
        Player player = player(sender); if (player == null) return true;
        if (args.length != 1) { usage(player, "misc.usage-mail"); return true; }
        plugin.getBindingService().requestEmail(player, args[0], null); return true;
    }

    private boolean mailConfirm(CommandSender sender, String[] args) {
        Player player = player(sender); if (player == null) return true;
        if (args.length != 1) { usage(player, "misc.usage-mailc"); return true; }
        plugin.getBindingService().confirmEmail(player, args[0]); return true;
    }

    private boolean qq(CommandSender sender, String[] args) {
        Player player = player(sender); if (player == null) return true;
        if (args.length != 1) { usage(player, "misc.usage-qq"); return true; }
        plugin.getBindingService().requestQQ(player, args[0], null); return true;
    }

    private boolean qqConfirm(CommandSender sender, String[] args) {
        Player player = player(sender); if (player == null) return true;
        if (args.length != 1) { usage(player, "misc.usage-qqc"); return true; }
        plugin.getBindingService().confirmQQ(player, args[0]); return true;
    }

    private boolean logout(CommandSender sender) {
        Player player = player(sender); if (player != null) plugin.getAuthenticationService().logout(player); return true;
    }

    private boolean resetRequest(CommandSender sender, String type) {
        Player player = player(sender); if (player != null) plugin.getAuthenticationService().requestPasswordReset(player, type); return true;
    }

    private boolean resetPassword(CommandSender sender, String[] args) {
        Player player = player(sender); if (player == null) return true;
        if (args.length != 3) { usage(player, "misc.usage-resetpass"); return true; }
        plugin.getAuthenticationService().resetPassword(player, args[0], args[1], args[2]); return true;
    }

    private boolean changePassword(CommandSender sender, String[] args) {
        Player player = player(sender); if (player == null) return true;
        if (args.length != 2) { usage(player, "misc.usage-changepass"); return true; }
        plugin.getAuthenticationService().changePassword(player, args[0], args[1]); return true;
    }

    private boolean changeEmail(CommandSender sender, String[] args) {
        Player player = player(sender); if (player == null) return true;
        if (args.length != 2) { usage(player, "misc.usage-changemail"); return true; }
        plugin.getBindingService().requestEmail(player, args[1], args[0]); return true;
    }

    private boolean changeQQ(CommandSender sender, String[] args) {
        Player player = player(sender); if (player == null) return true;
        if (args.length != 2) { usage(player, "misc.usage-changeqq"); return true; }
        plugin.getBindingService().requestQQ(player, args[1], args[0]); return true;
    }

    private boolean totp(CommandSender sender, String[] args) {
        Player player = player(sender); if (player == null) return true;
        if (args.length == 2 && "on".equalsIgnoreCase(args[0]))
            plugin.getAuthenticationService().beginTotpSetup(player, args[1]);
        else if (args.length == 3 && "off".equalsIgnoreCase(args[0]))
            plugin.getAuthenticationService().disableTotp(player, args[1], args[2]);
        else usage(player, "totp.usage");
        return true;
    }

    private boolean totpConfirm(CommandSender sender, String[] args) {
        Player player = player(sender); if (player == null) return true;
        if (args.length != 1) { usage(player, "totp.usage-c"); return true; }
        plugin.getAuthenticationService().confirmTotp(player, args[0]); return true;
    }

    private boolean deleteRegistration(CommandSender sender, String[] args) {
        if (!admin(sender)) return true;
        if (args.length != 1) { sender.sendMessage(plugin.getConfigManager().msg("misc.usage-regdel")); return true; }
        plugin.getAsyncExecutor().database(() -> plugin.getDatabaseManager().findPlayerByName(args[0]))
                .thenCompose(data -> data == null
                        ? java.util.concurrent.CompletableFuture.completedFuture(
                                (com.plux.login.auth.AdminService.OperationResult) null)
                        : plugin.getAdminService().delete(sender.getName(), data.getUuid(), data.getRevision()))
                .whenComplete((result, error) -> {
                    String reply;
                    if (error != null) {
                        plugin.getLogger().warning("删除注册数据失败: " + error.getMessage());
                        reply = plugin.getConfigManager().getPrefix()
                                + plugin.getConfigManager().msg("error.database-error");
                    } else if (result == null) {
                        reply = plugin.getConfigManager().getPrefix()
                                + plugin.getConfigManager().msg("error.player-not-found");
                    } else {
                        reply = plugin.getConfigManager().getPrefix() + result.getMessage();
                    }
                    reply(sender, reply);
                });
        return true;
    }

    /** 异步结果必须回到发送者自己的线程再输出，避免跨线程操作 Player/命令发送者。 */
    private void reply(CommandSender sender, String message) {
        if (sender instanceof Player) {
            Player player = (Player) sender;
            plugin.getPlatformScheduler().runAtPlayer(player, () -> player.sendMessage(message));
        } else {
            plugin.getPlatformScheduler().runGlobal(() -> sender.sendMessage(message));
        }
    }

    private boolean main(CommandSender sender, String[] args) {
        if (args.length == 0) {
            sender.sendMessage(Utils.translateColorCodes("&6PluxLogin &ev" + plugin.getVersion()
                    + " &7| &b安全认证 · 异步存储 · 本地管理")); return true;
        }
        switch (args[0].toLowerCase()) {
            case "help": help(sender); break;
            case "version": sender.sendMessage(plugin.getConfigManager().getMainCommandVersion()
                    .replace("{version}", plugin.getVersion())); break;
            case "reload":
                if (!admin(sender)) return true;
                sender.sendMessage(plugin.getConfigManager().getPrefix() + (plugin.getAdminService().reload(sender.getName())
                        ? plugin.getConfigManager().msg("main-command.reload-success")
                        : plugin.getConfigManager().msg("error.reload-failed"))); break;
            case "update":
                if (!admin(sender)) return true;
                plugin.getAsyncExecutor().http(() -> { plugin.getUpdateChecker().checkForUpdates(); return true; });
                sender.sendMessage(plugin.getConfigManager().getMainCommandUpdateChecking()); break;
            case "gui":
                Player player = player(sender); if (player == null || !admin(sender)) return true;
                if (!plugin.getConfigManager().isGuiEnabled()) { sender.sendMessage(plugin.getConfigManager().msg("gui.disabled")); return true; }
                plugin.getGuiManager().openDashboard(player); break;
            case "import":
                if (!admin(sender)) return true;
                new ImportCommandHandler(plugin).execute(sender, args); break;
            case "console":
                if (!(sender instanceof ConsoleCommandSender)) { sender.sendMessage("只能从服务端控制台执行"); return true; }
                if (args.length >= 2 && ("setup".equalsIgnoreCase(args[1]) || "reset-password".equalsIgnoreCase(args[1]))) {
                    String password = LocalWebConsole.resetAdminPassword(plugin);
                    sender.sendMessage("[PluxLogin] 本地控制台管理员: admin");
                    sender.sendMessage("[PluxLogin] 一次性初始密码: " + password);
                    sender.sendMessage("[PluxLogin] 首次登录后请立即修改；地址: http://127.0.0.1:"
                            + plugin.getConfigManager().getConsolePort());
                } else sender.sendMessage("用法: /pluxlogin console <setup|reset-password>");
                break;
            default: sender.sendMessage(plugin.getConfigManager().msg("error.unknown-subcommand"));
        }
        return true;
    }

    private void help(CommandSender sender) {
        String[] lines = {
                "&6========== PluxLogin v" + plugin.getVersion() + " ==========",
                "&a/login <密码> &7登录 &8| &a/register <密码> <确认> &7注册",
                "&a/captcha <验证码> &7注册验证码 &8| &a/logout &7登出",
                "&a/mail <邮箱> /mailc <码> &7邮箱绑定",
                "&a/qq <QQ> /qqc <码> &7QQ绑定",
                "&a/changepass <旧密码> <新密码> &7修改密码",
                "&a/mailzhpass /qqzhpass &7发送找回码",
                "&a/resetpass <码> <新密码> <确认> &7完成密码重置",
                "&a/2fa on <密码> &7开始设置 &8| &a/2fa off <密码> <码> &7关闭",
                "&a/2fac <验证码> &7启用确认或登录二次验证"
        };
        for (String line : lines) sender.sendMessage(Utils.translateColorCodes(line));
        if (sender.hasPermission("pluxlogin.admin")) {
            sender.sendMessage(Utils.translateColorCodes("&e/pluxlogin gui | reload | update | import authme &7管理"));
        }
    }

    private Player player(CommandSender sender) {
        if (sender instanceof Player) return (Player) sender;
        sender.sendMessage(plugin.getConfigManager().getErrorPlayerOnlyMessage()); return null;
    }

    private boolean admin(CommandSender sender) {
        if (sender.hasPermission("pluxlogin.admin")) return true;
        sender.sendMessage(plugin.getConfigManager().getErrorNoPermissionMessage()); return false;
    }

    private void usage(Player player, String path) {
        player.sendMessage(plugin.getConfigManager().getPrefix() + plugin.getConfigManager().msg(path));
    }
}
