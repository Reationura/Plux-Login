package com.plux.login.platform;

import java.lang.reflect.Method;
import java.util.function.Consumer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

/** Bukkit/Folia scheduling boundary without compile-time Folia dependencies. */
public final class PlatformScheduler {
    private final Plugin plugin;
    private final boolean folia;

    public PlatformScheduler(Plugin plugin) {
        this.plugin = plugin;
        boolean detected;
        try {
            Class.forName("io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler");
            detected = true;
        } catch (Throwable absent) {
            detected = false;
        }
        this.folia = detected;
    }

    public boolean isFolia() { return folia; }

    public void runGlobal(Runnable task) {
        if (!folia) {
            if (Bukkit.isPrimaryThread()) task.run();
            else Bukkit.getScheduler().runTask(plugin, task);
            return;
        }
        try {
            Object scheduler = Bukkit.class.getMethod("getGlobalRegionScheduler").invoke(null);
            Method execute = scheduler.getClass().getMethod("execute", Plugin.class, Runnable.class);
            execute.invoke(scheduler, plugin, task);
        } catch (Throwable error) {
            throw new IllegalStateException("无法调度 Folia 全局任务", error);
        }
    }

    public TaskHandle runGlobalLater(Runnable task, long ticks) {
        if (!folia) return new BukkitHandle(Bukkit.getScheduler().runTaskLater(plugin, task, Math.max(1L, ticks)));
        try {
            Object scheduler = Bukkit.class.getMethod("getGlobalRegionScheduler").invoke(null);
            // Folia 的 GlobalRegionScheduler#runDelayed 接收 Consumer<ScheduledTask> 而非 Runnable。
            Consumer<Object> consumer = ignored -> task.run();
            Method method = scheduler.getClass().getMethod("runDelayed", Plugin.class, Consumer.class, long.class);
            return new ReflectiveHandle(method.invoke(scheduler, plugin, consumer, Math.max(1L, ticks)));
        } catch (Throwable error) {
            throw new IllegalStateException("无法调度 Folia 延迟任务", error);
        }
    }

    public void runAtPlayer(Player player, Runnable task) {
        if (player == null || !player.isOnline()) return;
        if (!folia) {
            if (Bukkit.isPrimaryThread()) task.run();
            else Bukkit.getScheduler().runTask(plugin, task);
            return;
        }
        try {
            Object scheduler = player.getClass().getMethod("getScheduler").invoke(player);
            Method execute = scheduler.getClass().getMethod("execute", Plugin.class, Runnable.class, Runnable.class, long.class);
            execute.invoke(scheduler, plugin, task, null, 1L);
        } catch (Throwable error) {
            // 玩家可能在调度前退出或所在区域已卸载，这时不应让异步回调抛出异常中断后续逻辑。
            plugin.getLogger().warning("无法调度 Folia 玩家任务: " + error.getMessage());
        }
    }

    public TaskHandle runAtPlayerTimer(Player player, Runnable task, long delay, long period) {
        if (player == null || !player.isOnline()) return NO_OP;
        if (!folia) {
            return new BukkitHandle(Bukkit.getScheduler().runTaskTimer(plugin, task,
                    Math.max(0L, delay), Math.max(1L, period)));
        }
        try {
            Object scheduler = player.getClass().getMethod("getScheduler").invoke(player);
            Method method = scheduler.getClass().getMethod("runAtFixedRate", Plugin.class, Runnable.class,
                    Runnable.class, long.class, long.class);
            Object handle = method.invoke(scheduler, plugin, task, null,
                    Math.max(1L, delay), Math.max(1L, period));
            return handle == null ? NO_OP : new ReflectiveHandle(handle);
        } catch (Throwable error) {
            plugin.getLogger().warning("无法调度 Folia 玩家定时任务: " + error.getMessage());
            return NO_OP;
        }
    }

    public interface TaskHandle { void cancel(); }

    private static final TaskHandle NO_OP = () -> { };

    private static final class BukkitHandle implements TaskHandle {
        private final BukkitTask task;
        private BukkitHandle(BukkitTask task) { this.task = task; }
        @Override public void cancel() { task.cancel(); }
    }

    private static final class ReflectiveHandle implements TaskHandle {
        private final Object task;
        private ReflectiveHandle(Object task) { this.task = task; }
        @Override public void cancel() {
            try { task.getClass().getMethod("cancel").invoke(task); }
            catch (Throwable ignored) { }
        }
    }
}
