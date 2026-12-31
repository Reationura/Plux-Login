package com.plux.login;

import com.plux.login.platform.PlatformScheduler;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.regex.Pattern;
import org.bukkit.entity.Player;

public class UpdateChecker {
    private static final long CHECK_INTERVAL_TICKS = 72_000L;
    private final PluxLogin plugin;
    private final Pattern versionPattern = Pattern.compile("^\\d+\\.\\d+\\.\\d+$");
    private volatile String latestVersion;
    private volatile PlatformScheduler.TaskHandle scheduledTask;
    private volatile boolean running;

    public UpdateChecker(PluxLogin plugin) { this.plugin = plugin; }

    public void start() {
        if (!plugin.getConfigManager().isUpdateCheckerEnabled() || running) return;
        running = true;
        schedule(20L);
    }

    public void stop() {
        running = false;
        PlatformScheduler.TaskHandle task = scheduledTask;
        if (task != null) { task.cancel(); scheduledTask = null; }
    }

    private void schedule(long delay) {
        if (!running) return;
        scheduledTask = plugin.getPlatformScheduler().runGlobalLater(() -> {
            if (!running) return;
            try {
                plugin.getAsyncExecutor().http(() -> { checkForUpdates(); return null; });
            } catch (RuntimeException error) {
                plugin.getLogger().warning("更新检查任务提交失败: " + error.getMessage());
            } finally {
                // 即使本次提交失败也必须继续下一次调度，否则更新检查会永久停止。
                schedule(CHECK_INTERVAL_TICKS);
            }
        }, delay);
    }

    public void checkForUpdates() {
        try {
            String currentVersion = plugin.getVersion();
            String latest = fetchLatestVersion();
            if (latest != null) latestVersion = latest;
            if (latest != null && isNewerVersion(latest, currentVersion)) {
                plugin.getLogger().info("============== PluxLogin ==============");
                plugin.getLogger().info("检测到有新版本可用，当前使用版本: " + currentVersion + "，最新版本: " + latest);
                plugin.getLogger().info("请前往 MineBBS 或项目发布页下载");
                plugin.getLogger().info("===================================");
                sendUpdateNotificationToAdmins(currentVersion, latest);
            }
        } catch (Exception error) {
            plugin.getLogger().warning("检查更新时出错: " + error.getMessage());
        }
    }

    public void sendUpdateNotificationToAdmins(String currentVersion, String latestVersion) {
        plugin.getPlatformScheduler().runGlobal(() -> {
            for (Player online : new ArrayList<>(plugin.getServer().getOnlinePlayers())) {
                plugin.getPlatformScheduler().runAtPlayer(online, () -> notify(online, currentVersion, latestVersion));
            }
        });
    }

    public void notifyAdminOnLogin(Player player, String currentVersion, String latestVersion) {
        if (latestVersion == null || !isNewerVersion(latestVersion, currentVersion)) return;
        plugin.getPlatformScheduler().runAtPlayer(player, () -> notify(player, currentVersion, latestVersion));
    }

    private void notify(Player player, String currentVersion, String latestVersion) {
        if (!player.isOnline() || !player.hasPermission("pluxlogin.admin")) return;
        player.sendMessage("============== PluxLogin ==============");
        player.sendMessage("§e检测到新版本，当前: §a" + currentVersion + "§e，最新: §a" + latestVersion);
        player.sendMessage("§e请前往 MineBBS 或项目发布页下载");
        player.sendMessage("===================================");
    }

    public String getLatestVersion() { return latestVersion; }

    public String fetchLatestVersion() {
        HttpURLConnection connection = null;
        try {
            URL url = new URL("https://gitee.com/cllupdate/pluginupdate/raw/master/lcloginversion.txt");
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(10_000);
            connection.setReadTimeout(10_000);
            connection.setRequestMethod("GET");
            connection.setRequestProperty("User-Agent", "PluxLogin-UpdateChecker");
            connection.setRequestProperty("Accept", "text/plain");
            int responseCode = connection.getResponseCode();
            if (responseCode == 200) {
                String version;
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                    String line = reader.readLine();
                    version = line == null ? null : line.trim();
                }
                if (version != null && versionPattern.matcher(version).matches()) return version;
                plugin.getLogger().warning("版本号格式不正确: " + version);
            } else plugin.getLogger().warning("更新检查失败，响应码: " + responseCode);
        } catch (Exception error) {
            plugin.getLogger().warning("获取最新版本时出错: " + error.getMessage());
        } finally {
            if (connection != null) connection.disconnect();
        }
        return null;
    }

    private boolean isNewerVersion(String latestVersion, String currentVersion) {
        try {
            String[] latestParts = latestVersion.split("\\.");
            String[] currentParts = currentVersion.split("\\.");
            int i = 0;
            while (true) {
                if (i >= Math.max(latestParts.length, currentParts.length)) return false;
                int latest = i < latestParts.length ? Integer.parseInt(latestParts[i]) : 0;
                int current = i < currentParts.length ? Integer.parseInt(currentParts[i]) : 0;
                if (latest > current) return true;
                if (latest < current) return false;
                i++;
            }
        } catch (NumberFormatException error) { return false; }
    }
}
