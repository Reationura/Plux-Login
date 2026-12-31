package com.plux.login.gui;

import com.plux.login.PlayerData;
import com.plux.login.PluxLogin;
import com.plux.login.auth.AdminService;
import com.plux.login.platform.PlatformScheduler;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

/** Click-safe, paginated administration GUI. */
public final class GuiManager implements Listener {
    private static final int PAGE_SIZE = 45;
    private final PluxLogin plugin;

    public GuiManager(PluxLogin plugin) { this.plugin = plugin; }

    public void openDashboard(Player player) {
        if (!canUse(player)) return;
        GuiHolder holder = new GuiHolder(Page.DASHBOARD);
        Inventory inventory = Bukkit.createInventory(holder, 54, color("&6&lPluxLogin &8| &7管理总览"));
        holder.inventory = inventory;
        inventory.setItem(20, item("BOOK", "&a玩家管理", "&7分页搜索、详情与安全操作", "&e点击打开玩家列表"));
        inventory.setItem(22, item("COMMAND_BLOCK", "&e安全重载", "&7仅热重载消息、显示和动作", "&c数据库/密钥/端口需重启", "&e点击执行"));
        inventory.setItem(24, item("REDSTONE", "&b运行状态", "&7正在异步读取..."));
        inventory.setItem(30, item("PAPER", "&bAuthMe 导入", "&7SQLite 预检、确认与任务报告", "&e点击打开导入面板"));
        inventory.setItem(32, item("BOOK", "&d最近审计", "&7正在读取..."));
        inventory.setItem(49, item("ARROW", "&e刷新", "&7重新获取真实运行状态"));
        player.openInventory(inventory);
        refreshDashboard(player, holder);
    }

    private void refreshDashboard(Player player, GuiHolder holder) {
        plugin.getAdminService().dashboard().whenComplete((dashboard, error) ->
                plugin.getPlatformScheduler().runAtPlayer(player, () -> {
                    if (!viewing(player, holder)) return;
                    if (error != null) {
                        holder.inventory.setItem(24, item("REDSTONE", "&c数据库不可用", "&7请查看服务端日志"));
                        return;
                    }
                    holder.inventory.setItem(24, item("REDSTONE", "&b运行状态",
                            "&7在线: &f" + dashboard.online + "/" + dashboard.maxPlayers,
                            "&7注册: &f" + dashboard.registered + " &8| &7会话: &f" + dashboard.activeSessions,
                            "&7数据库: &f" + dashboard.databaseType + " " + (dashboard.databaseHealthy ? "&a健康" : "&c异常"),
                            "&7异步队列: &f" + dashboard.queueDepth,
                            "&7字段加密: &aAES-GCM &8| &7Key: &f" + dashboard.keyId));
                    List<String> recent = plugin.getAuditLogger().recent(8);
                    List<String> lore = new ArrayList<>();
                    for (String line : recent) lore.add(color("&7" + abbreviate(line, 52)));
                    holder.inventory.setItem(32, item("BOOK", "&d最近审计", lore.toArray(new String[0])));
                }));
    }

    public void openPlayers(Player player, int page) {
        if (!canUse(player)) return;
        GuiHolder holder = new GuiHolder(Page.PLAYERS);
        holder.page = Math.max(0, page);
        Inventory inventory = Bukkit.createInventory(holder, 54, color("&6玩家管理 &8| &7第 " + (holder.page + 1) + " 页"));
        holder.inventory = inventory;
        inventory.setItem(49, item("ARROW", "&e刷新"));
        player.openInventory(inventory);
        plugin.getAdminService().players(holder.page * PAGE_SIZE, PAGE_SIZE, "").whenComplete((result, error) ->
                plugin.getPlatformScheduler().runAtPlayer(player, () -> {
                    if (!viewing(player, holder)) return;
                    holder.inventory.clear();
                    if (error != null) { holder.inventory.setItem(22, item("BARRIER", "&c读取失败", "&7数据库异常")); return; }
                    int slot = 0;
                    for (PlayerData data : result.getPlayers()) {
                        holder.targets.put(slot, data.getUuid());
                        holder.revisions.put(data.getUuid(), data.getRevision());
                        holder.inventory.setItem(slot++, item("PLAYER_HEAD", "&a" + data.getUsername(),
                                "&7UUID: &f" + data.getUuid(),
                                "&7邮箱: &f" + nullDash(AdminService.maskEmail(data.getEmail())),
                                "&7QQ: &f" + nullDash(AdminService.maskQQ(data.getQq())),
                                "&72FA: " + (data.is2FAEnabled() ? "&a启用" : "&7关闭"), "&e点击查看详情"));
                    }
                    if (result.getPlayers().isEmpty()) holder.inventory.setItem(22, item("PAPER", "&7没有账号数据"));
                    if (holder.page > 0) holder.inventory.setItem(45, item("ARROW", "&e上一页"));
                    holder.inventory.setItem(48, item("ARROW", "&7返回总览"));
                    holder.inventory.setItem(49, item("ARROW", "&e刷新", "&7总数: &f" + result.getTotal()));
                    holder.hasNext = result.getOffset() + result.getPlayers().size() < result.getTotal();
                    if (holder.hasNext) holder.inventory.setItem(53, item("ARROW", "&e下一页"));
                }));
    }

    public void openPlayer(Player player, UUID uuid, int returnPage) {
        if (!canUse(player)) return;
        plugin.getAdminService().player(uuid).whenComplete((data, error) ->
                plugin.getPlatformScheduler().runAtPlayer(player, () -> {
                    if (error != null || data == null) { message(player, "&c账号不存在或数据库读取失败"); return; }
                    GuiHolder holder = new GuiHolder(Page.PLAYER);
                    holder.target = uuid; holder.targetRevision = data.getRevision(); holder.page = returnPage;
                    Inventory inventory = Bukkit.createInventory(holder, 45, color("&6玩家详情 &8| &7" + data.getUsername()));
                    holder.inventory = inventory;
                    inventory.setItem(4, item("PLAYER_HEAD", "&a" + data.getUsername(),
                            "&7UUID: &f" + data.getUuid(), "&7数据版本: &f" + data.getRevision(),
                            "&7邮箱: &f" + nullDash(AdminService.maskEmail(data.getEmail())),
                            "&7QQ: &f" + nullDash(AdminService.maskQQ(data.getQq())),
                            "&72FA: " + (data.is2FAEnabled() ? "&a启用" : "&7关闭"),
                            "&7注册时间: &f" + data.getRegisterTime(), "&7最后登录: &f" + data.getLastLogin()));
                    inventory.setItem(10, item("ENDER_PEARL", "&e强制登出", "&7撤销当前认证会话", "&e点击确认"));
                    inventory.setItem(12, item("TRIPWIRE_HOOK", "&6重置密码", "&7生成一次性随机密码", "&c点击确认"));
                    inventory.setItem(14, item("PAPER", "&e解绑邮箱", "&c点击确认"));
                    inventory.setItem(16, item("PAPER", "&e解绑 QQ", "&c点击确认"));
                    inventory.setItem(28, item("REDSTONE", "&c关闭 2FA", "&c点击确认"));
                    inventory.setItem(30, item("BARRIER", "&4删除账号", "&4不可撤销，点击确认"));
                    inventory.setItem(40, item("ARROW", "&7返回玩家列表"));
                    player.openInventory(inventory);
                }));
    }

    private void openImport(Player player, String jobId) {
        if (!canUse(player)) return;
        GuiHolder holder = new GuiHolder(Page.IMPORT);
        holder.importJobId = jobId;
        Inventory inventory = Bukkit.createInventory(holder, 45, color("&6AuthMe 导入 &8| &7安全迁移"));
        holder.inventory = inventory;
        player.openInventory(inventory);
        renderImport(player, holder);
    }

    private void renderImport(Player player, GuiHolder holder) {
        if (!viewing(player, holder)) return;
        holder.inventory.setItem(10, item("BOOK", "&a预检默认 SQLite", "&7plugins/AuthMe/authme.db",
                "&7只读检查，不写入账号", "&e点击开始 dry-run"));
        holder.inventory.setItem(12, item("ARROW", "&e刷新任务", "&7自定义来源请使用管理命令或网页控制台"));
        holder.inventory.setItem(40, item("ARROW", "&7返回总览"));
        String id = holder.importJobId;
        if (id == null) {
            holder.inventory.setItem(22, item("PAPER", "&b尚未运行导入任务",
                    "&7先点击左侧进行默认 SQLite 预检", "&7MySQL 请在本地网页控制台提交只读凭据"));
            return;
        }
        Map<String, Object> job;
        try { job = plugin.getAuthMeImportJobs().status(id); }
        catch (RuntimeException missing) {
            holder.importJobId = null;
            holder.inventory.setItem(22, item("BARRIER", "&c任务已过期", "&7请重新执行预检"));
            return;
        }
        String status = String.valueOf(job.get("status"));
        boolean dryRun = Boolean.TRUE.equals(job.get("dryRun"));
        List<String> lore = new ArrayList<>();
        lore.add(color("&7任务: &f" + id));
        lore.add(color("&7类型: &f" + (dryRun ? "DRY-RUN" : "真实导入") + " &8| &7状态: &e" + status));
        Object reportValue = job.get("report");
        if (reportValue instanceof Map) {
            Map<?, ?> report = (Map<?, ?>) reportValue;
            lore.add(color("&7总数: &f" + report.get("total") + " &8| &7导入: &a" + report.get("imported")));
            lore.add(color("&7跳过: &f" + report.get("skipped") + " &8| &7冲突: &6" + report.get("conflicts")));
            lore.add(color("&7失败: &c" + report.get("failed") + " &8| &7需重置: &6" + report.get("requiresReset")));
            Object algorithms = report.get("algorithms");
            if (algorithms != null) lore.add(color("&7算法: &f" + abbreviate(String.valueOf(algorithms), 46)));
        } else if (job.get("error") != null) lore.add(color("&c" + String.valueOf(job.get("error"))));
        holder.inventory.setItem(22, item("PAPER", "&b导入任务报告", lore.toArray(new String[0])));
        Object token = job.get("confirmationToken");
        if (dryRun && "SUCCESS".equals(status) && token != null) {
            holder.importToken = String.valueOf(token);
            holder.inventory.setItem(14, item("EMERALD_BLOCK", "&a确认真实导入",
                    "&7沿用预检来源，已有账号不会覆盖", "&c需再次通过管理面板确认", "&e点击继续"));
        } else holder.inventory.setItem(14, null);
        if (("RUNNING".equals(status) || "QUEUED".equals(status)) && !holder.refreshScheduled) {
            holder.refreshScheduled = true;
            plugin.getPlatformScheduler().runGlobalLater(() -> plugin.getPlatformScheduler().runAtPlayer(player, () -> {
                holder.refreshScheduled = false;
                renderImport(player, holder);
            }), 20L);
        }
    }

    private void startDefaultImportPreview(Player player) {
        try {
            java.io.File plugins = plugin.getDataFolder().getParentFile();
            java.io.File source = new java.io.File(new java.io.File(plugins, "AuthMe"), "authme.db");
            Map<String, Object> job = plugin.getAuthMeImportJobs().dryRun(
                    com.plux.login.importer.authme.SourceConfig.sqlite(source.getAbsolutePath(), "authme"), player.getName());
            message(player, "&eAuthMe SQLite 预检已开始");
            openImport(player, String.valueOf(job.get("id")));
        } catch (RuntimeException error) { message(player, "&c无法开始预检: " + error.getMessage()); }
    }

    private void openConfirmation(Player player, GuiHolder previous, Action action) {
        GuiHolder holder = new GuiHolder(Page.CONFIRM);
        holder.target = previous.target; holder.targetRevision = previous.targetRevision;
        holder.page = previous.page; holder.action = action;
        holder.importJobId = previous.importJobId; holder.importToken = previous.importToken;
        int confirmSeconds = Math.max(1, plugin.getConfigManager().getGuiConfirmTimeoutSeconds());
        holder.expiresAt = System.currentTimeMillis() + confirmSeconds * 1000L;
        Inventory inventory = Bukkit.createInventory(holder, 27, color("&4确认操作 &8| &7" + action.display));
        holder.inventory = inventory;
        inventory.setItem(11, item("EMERALD_BLOCK", "&a确认 " + action.display,
                "&7目标: &f" + (action == Action.IMPORT ? holder.importJobId : holder.target),
                "&7" + confirmSeconds + " 秒内有效，仅可使用一次"));
        inventory.setItem(15, item("REDSTONE_BLOCK", "&c取消"));
        player.openInventory(inventory);
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player)) return;
        if (!(event.getView().getTopInventory().getHolder() instanceof GuiHolder)) return;
        event.setCancelled(true);
        if (event.getRawSlot() < 0 || event.getRawSlot() >= event.getView().getTopInventory().getSize()) return;
        Player player = (Player) event.getWhoClicked();
        if (!canUse(player)) { player.closeInventory(); return; }
        GuiHolder holder = (GuiHolder) event.getView().getTopInventory().getHolder();
        int slot = event.getRawSlot();
        if (holder.pageType == Page.DASHBOARD) {
            if (slot == 20) openPlayers(player, 0);
            else if (slot == 22) {
                boolean ok = plugin.getAdminService().reload(player.getName());
                message(player, ok ? "&a配置已安全重载" : "&c配置校验失败，已保留原配置");
                refreshDashboard(player, holder);
            } else if (slot == 49) refreshDashboard(player, holder);
            else if (slot == 30) openImport(player, plugin.getAuthMeImportJobs().latestId());
            return;
        }
        if (holder.pageType == Page.IMPORT) {
            if (slot == 10) startDefaultImportPreview(player);
            else if (slot == 12) renderImport(player, holder);
            else if (slot == 40) openDashboard(player);
            else if (slot == 14 && holder.importToken != null) {
                try {
                    Map<String, Object> job = plugin.getAuthMeImportJobs().status(holder.importJobId);
                    Object token = job.get("confirmationToken");
                    if (token == null) { message(player, "&c确认令牌已过期，请重新预检"); renderImport(player, holder); }
                    else { holder.importToken = String.valueOf(token); openConfirmation(player, holder, Action.IMPORT); }
                } catch (RuntimeException error) { message(player, "&c任务状态不可用"); }
            }
            return;
        }
        if (holder.pageType == Page.PLAYERS) {
            UUID target = holder.targets.get(slot);
            if (target != null) openPlayer(player, target, holder.page);
            else if (slot == 45 && holder.page > 0) openPlayers(player, holder.page - 1);
            else if (slot == 53 && holder.hasNext) openPlayers(player, holder.page + 1);
            else if (slot == 48) openDashboard(player);
            else if (slot == 49) openPlayers(player, holder.page);
            return;
        }
        if (holder.pageType == Page.PLAYER) {
            if (slot == 40) { openPlayers(player, holder.page); return; }
            Action action = actionForSlot(slot);
            if (action != null) openConfirmation(player, holder, action);
            return;
        }
        if (holder.pageType == Page.CONFIRM) {
            if (slot == 15) {
                if (holder.action == Action.IMPORT) openImport(player, holder.importJobId);
                else openPlayer(player, holder.target, holder.page);
                return;
            }
            if (slot == 11) executeConfirmed(player, holder);
        }
    }

    private void executeConfirmed(Player player, GuiHolder holder) {
        if (System.currentTimeMillis() > holder.expiresAt || !holder.consumed.compareAndSet(false, true)) {
            message(player, "&c确认已过期或已经执行"); player.closeInventory(); return;
        }
        if (holder.action == Action.IMPORT) {
            try {
                Map<String, Object> job = plugin.getAuthMeImportJobs().confirm(
                        holder.importJobId, holder.importToken, player.getName());
                message(player, "&a真实导入已开始，已有账号不会被覆盖");
                openImport(player, String.valueOf(job.get("id")));
            } catch (RuntimeException error) {
                message(player, "&c导入确认失败: " + error.getMessage());
                openImport(player, holder.importJobId);
            }
            return;
        }
        plugin.getAdminService().player(holder.target).whenComplete((data, error) ->
                plugin.getPlatformScheduler().runAtPlayer(player, () -> {
                    if (error != null || data == null || data.getRevision() != holder.targetRevision) {
                        message(player, "&c目标数据已变化，请重新打开详情"); openPlayer(player, holder.target, holder.page); return;
                    }
                    perform(player, holder).whenComplete((result, failure) ->
                            plugin.getPlatformScheduler().runAtPlayer(player, () -> {
                                if (failure != null || result == null) message(player, "&c操作失败: 数据库异常");
                                else {
                                    message(player, (result.isSuccess() ? "&a" : "&c") + result.getMessage());
                                    if (result.getTemporaryPassword() != null)
                                        message(player, "&e一次性密码: &f" + result.getTemporaryPassword() + " &7仅本次显示");
                                }
                                if (holder.action == Action.DELETE && result != null && result.isSuccess()) openPlayers(player, holder.page);
                                else openPlayer(player, holder.target, holder.page);
                            }));
                }));
    }

    private java.util.concurrent.CompletableFuture<AdminService.OperationResult> perform(Player player, GuiHolder holder) {
        String actor = player.getName();
        switch (holder.action) {
            case LOGOUT:
                plugin.getAdminService().forceLogout(actor, holder.target);
                return java.util.concurrent.CompletableFuture.completedFuture(
                        new AdminService.OperationResult(true, "已撤销会话", null));
            case RESET: return plugin.getAdminService().resetPassword(actor, holder.target, holder.targetRevision);
            case EMAIL: return plugin.getAdminService().unbindEmail(actor, holder.target, holder.targetRevision);
            case QQ: return plugin.getAdminService().unbindQQ(actor, holder.target, holder.targetRevision);
            case TOTP: return plugin.getAdminService().disableTotp(actor, holder.target, holder.targetRevision);
            case DELETE: return plugin.getAdminService().delete(actor, holder.target, holder.targetRevision);
            default: return java.util.concurrent.CompletableFuture.completedFuture(
                    new AdminService.OperationResult(false, "未知操作", null));
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof GuiHolder) event.setCancelled(true);
    }

    private Action actionForSlot(int slot) {
        switch (slot) {
            case 10: return Action.LOGOUT; case 12: return Action.RESET; case 14: return Action.EMAIL;
            case 16: return Action.QQ; case 28: return Action.TOTP; case 30: return Action.DELETE;
            default: return null;
        }
    }

    private boolean canUse(Player player) {
        PluxLogin.PlayerSession session = plugin.getPlayerSession(player.getUniqueId());
        return player.hasPermission("pluxlogin.gui") && player.hasPermission("pluxlogin.admin")
                && session != null && session.isLoggedIn();
    }

    private boolean viewing(Player player, GuiHolder holder) {
        return player.isOnline() && player.getOpenInventory().getTopInventory().getHolder() == holder;
    }

    private ItemStack item(String materialName, String name, String... lore) {
        Material material = Material.matchMaterial(materialName);
        if (material == null) material = Material.matchMaterial("PAPER");
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(color(name));
            List<String> lines = new ArrayList<>();
            for (String line : lore) lines.add(color(line));
            meta.setLore(lines); item.setItemMeta(meta);
        }
        return item;
    }

    private String color(String text) { return com.plux.login.Utils.translateColorCodes(text); }
    private String nullDash(String value) { return value == null || value.isEmpty() ? "-" : value; }
    private String abbreviate(String value, int length) { return value.length() <= length ? value : value.substring(0, length - 1) + "…"; }
    private void message(Player player, String text) { player.sendMessage(color("&6[PluxLogin] " + text)); }

    private enum Page { DASHBOARD, PLAYERS, PLAYER, CONFIRM, IMPORT }
    private enum Action {
        LOGOUT("强制登出"), RESET("重置密码"), EMAIL("解绑邮箱"), QQ("解绑QQ"), TOTP("关闭2FA"), DELETE("删除账号"),
        IMPORT("执行 AuthMe 真实导入");
        private final String display; Action(String display) { this.display = display; }
    }

    private static final class GuiHolder implements InventoryHolder {
        private final Page pageType;
        private Inventory inventory;
        private int page;
        private UUID target;
        private long targetRevision;
        private long expiresAt;
        private String importJobId;
        private String importToken;
        private boolean refreshScheduled;
        private boolean hasNext;
        private Action action;
        private final AtomicBoolean consumed = new AtomicBoolean();
        private final Map<Integer, UUID> targets = new HashMap<>();
        private final Map<UUID, Long> revisions = new HashMap<>();
        private GuiHolder(Page pageType) { this.pageType = pageType; }
        @Override public Inventory getInventory() { return inventory; }
    }
}
