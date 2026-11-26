package com.plux.login;

import com.plux.login.adapter.NMSAdapter;
import com.plux.login.adapter.NMSAdapterFactory;
import com.plux.login.audit.AuditLogger;
import com.plux.login.auth.AuthenticationService;
import com.plux.login.auth.BindingService;
import com.plux.login.auth.AdminService;
import com.plux.login.gui.GuiManager;
import com.plux.login.importer.authme.AuthMeImportService;
import com.plux.login.importer.authme.AuthMeImportJobs;
import com.plux.login.platform.PlatformScheduler;
import com.plux.login.security.FieldEncryptionService;
import com.plux.login.security.KeyManager;
import com.plux.login.security.PasswordService;
import com.plux.login.storage.AsyncDatabaseExecutor;
import com.plux.login.web.console.LocalWebConsole;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

public class PluxLogin extends JavaPlugin {
    private ConfigManager configManager;
    private DatabaseManager databaseManager;
    private CaptchaManager captchaManager;
    private EmailManager emailManager;
    private TOTPManager totpManager;
    private PlayerListener playerListener;
    private CommandHandler commandHandler;
    private UpdateChecker updateChecker;
    private WebApiServer webApiServer;
    private LocalWebConsole localWebConsole;
    private NMSAdapter nmsAdapter;
    private PlatformScheduler platformScheduler;
    private AsyncDatabaseExecutor asyncExecutor;
    private KeyManager keyManager;
    private FieldEncryptionService encryptionService;
    private PasswordService passwordService;
    private AuthenticationService authenticationService;
    private BindingService bindingService;
    private AdminService adminService;
    private AuthMeImportService authMeImportService;
    private AuthMeImportJobs authMeImportJobs;
    private GuiManager guiManager;
    private AuditLogger auditLogger;
    private volatile boolean ready;

    private final Map<UUID, PlayerSession> playerSessions = new ConcurrentHashMap<>();

    @Override
    public void onEnable() {
        try {
            configManager = new ConfigManager(this);
            configManager.loadConfig();
            nmsAdapter = NMSAdapterFactory.createAdapter(getLogger());
            platformScheduler = new PlatformScheduler(this);
            asyncExecutor = new AsyncDatabaseExecutor(
                    configManager.getAsyncDbThreads(), configManager.getAsyncQueueCapacity(),
                    configManager.getAsyncPasswordThreads(), configManager.getAsyncEmailThreads(),
                    configManager.getAsyncHttpThreads(), getLogger());
            keyManager = new KeyManager(getDataFolder());
            keyManager.loadOrCreate();
            encryptionService = new FieldEncryptionService(keyManager);
            passwordService = new PasswordService(configManager.getBcryptCost());
            auditLogger = new AuditLogger(getDataFolder());

            databaseManager = new DatabaseManager(this);
            databaseManager.initialize();
            captchaManager = new CaptchaManager(this);
            emailManager = new EmailManager(this);
            totpManager = new TOTPManager();
            authenticationService = new AuthenticationService(this);
            bindingService = new BindingService(this);
            adminService = new AdminService(this);
            authMeImportService = new AuthMeImportService(this);
            authMeImportJobs = new AuthMeImportJobs(this);
            guiManager = new GuiManager(this);

            playerListener = new PlayerListener(this);
            getServer().getPluginManager().registerEvents((Listener) playerListener, this);
            getServer().getPluginManager().registerEvents(guiManager, this);
            commandHandler = new CommandHandler(this);
            commandHandler.registerCommands();

            if (configManager.isWebApiEnabled()) {
                webApiServer = new WebApiServer(this);
                webApiServer.start();
            }
            if (configManager.isConsoleEnabled()) {
                localWebConsole = new LocalWebConsole(this);
                localWebConsole.start();
            }
            updateChecker = new UpdateChecker(this);
            updateChecker.start();
            ready = true;
            printStartupSummary();
        } catch (Throwable error) {
            ready = false;
            getLogger().log(java.util.logging.Level.SEVERE,
                    "PluxLogin 安全初始化失败，插件将停止启用。原配置、数据库和密钥不会被自动覆盖。", error);
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    private void printStartupSummary() {
        getLogger().info("============================================================");
        getLogger().info("  PluxLogin v" + getVersion() + " | 安全认证服务已就绪");
        getLogger().info("  服务端: " + getServer().getVersion());
        getLogger().info("  Java: " + System.getProperty("java.version") + " | 调度: "
                + (platformScheduler.isFolia() ? "Folia Region" : "Bukkit"));
        getLogger().info("  数据库: " + (databaseManager.isMySQL() ? "MySQL" : "SQLite")
                + " | 字段加密: AES-256-GCM | 密钥ID: " + keyManager.getKeyId());
        getLogger().info("  异步: DB=" + configManager.getAsyncDbThreads() + ", Password="
                + configManager.getAsyncPasswordThreads() + ", HTTP=" + configManager.getAsyncHttpThreads()
                + " | 队列容量=" + configManager.getAsyncQueueCapacity());
        getLogger().info("  GUI=" + state(configManager.isGuiEnabled()) + " | REST API="
                + state(webApiServer != null && webApiServer.isRunning())
                + " | 本地控制台=" + state(localWebConsole != null && localWebConsole.isRunning()));
        getLogger().info("  请将 security/keys.yml 与数据库一起离线备份；勿将密钥提交到版本库。");
        getLogger().info("============================================================");
    }

    private String state(boolean enabled) { return enabled ? "启用" : "停用"; }

    @Override
    public void onDisable() {
        ready = false;
        if (localWebConsole != null) localWebConsole.stop();
        if (webApiServer != null) webApiServer.stop();
        if (updateChecker != null) updateChecker.stop();
        for (PlayerSession session : playerSessions.values()) session.cancelTasks();
        playerSessions.clear();
        if (configManager != null) configManager.cancelWelcomeTask();
        if (asyncExecutor != null) asyncExecutor.shutdown();
        if (databaseManager != null) databaseManager.close();
        if (auditLogger != null) auditLogger.close();
        if (configManager != null) getLogger().info(configManager.getPluginDisableMessage());
    }

    public boolean isReady() { return ready; }
    public PlayerSession getPlayerSession(UUID uuid) { return playerSessions.get(uuid); }
    public void setPlayerSession(UUID uuid, PlayerSession session) { playerSessions.put(uuid, session); }
    public void removePlayerSession(UUID uuid) { playerSessions.remove(uuid); }
    public Map<UUID, PlayerSession> getPlayerSessions() { return playerSessions; }

    public void executeKickCommands(String playerName) {
        platformScheduler.runGlobal(() -> {
            for (String command : configManager.getKickCommands()) {
                String formatted = command.replace("{player}", playerName).replace("%player%", playerName);
                getServer().dispatchCommand((CommandSender) getServer().getConsoleSender(), formatted);
            }
        });
    }

    public ConfigManager getConfigManager() { return configManager; }
    public DatabaseManager getDatabaseManager() { return databaseManager; }
    public CaptchaManager getCaptchaManager() { return captchaManager; }
    public EmailManager getEmailManager() { return emailManager; }
    public TOTPManager getTOTPManager() { return totpManager; }
    public PlayerListener getPlayerListener() { return playerListener; }
    public NMSAdapter getNMSAdapter() { return nmsAdapter; }
    public UpdateChecker getUpdateChecker() { return updateChecker; }
    public WebApiServer getWebApiServer() { return webApiServer; }
    public LocalWebConsole getLocalWebConsole() { return localWebConsole; }
    public PlatformScheduler getPlatformScheduler() { return platformScheduler; }
    public AsyncDatabaseExecutor getAsyncExecutor() { return asyncExecutor; }
    public FieldEncryptionService getEncryptionService() { return encryptionService; }
    public PasswordService getPasswordService() { return passwordService; }
    public AuthenticationService getAuthenticationService() { return authenticationService; }
    public BindingService getBindingService() { return bindingService; }
    public AdminService getAdminService() { return adminService; }
    public AuthMeImportService getAuthMeImportService() { return authMeImportService; }
    public AuthMeImportJobs getAuthMeImportJobs() { return authMeImportJobs; }
    public GuiManager getGuiManager() { return guiManager; }
    public AuditLogger getAuditLogger() { return auditLogger; }
    public String getVersion() { return getDescription().getVersion(); }

    public static final class PlayerSession {
        private final UUID uuid;
        private final String playerName;
        private final long joinTime = System.currentTimeMillis();
        private final AtomicLong epoch = new AtomicLong();
        private volatile SessionState state = SessionState.LOADING;
        private volatile boolean captchaVerified;
        private volatile long deadline;
        private volatile int remainingTime;
        private volatile PlatformScheduler.TaskHandle promptTask;
        private volatile long lastTitleSecond = Long.MIN_VALUE;
        private volatile long lastActionbarSecond = Long.MIN_VALUE;

        public PlayerSession(UUID uuid, String playerName) { this.uuid = uuid; this.playerName = playerName; }
        public UUID getUuid() { return uuid; }
        public String getPlayerName() { return playerName; }
        public long getJoinTime() { return joinTime; }
        public boolean isLoggedIn() { return state == SessionState.AUTHENTICATED; }
        public void setLoggedIn(boolean loggedIn) { state = loggedIn ? SessionState.AUTHENTICATED : SessionState.LOGIN; }
        public boolean isCaptchaVerified() { return captchaVerified; }
        public void setCaptchaVerified(boolean value) { captchaVerified = value; }
        public SessionState getState() { return state; }
        public void setState(SessionState state) { this.state = state; }
        public long getEpoch() { return epoch.get(); }
        public long nextEpoch() { cancelTasks(); return epoch.incrementAndGet(); }
        public long getDeadline() { return deadline; }
        public void setDeadline(long deadline) { this.deadline = deadline; }
        public int getRemainingTime() { return remainingTime; }
        public void setRemainingTime(int value) { remainingTime = value; }
        public PlatformScheduler.TaskHandle getPromptTask() { return promptTask; }
        public void setPromptTask(PlatformScheduler.TaskHandle task) { promptTask = task; }
        public long getLastTitleSecond() { return lastTitleSecond; }
        public void setLastTitleSecond(long value) { lastTitleSecond = value; }
        public long getLastActionbarSecond() { return lastActionbarSecond; }
        public void setLastActionbarSecond(long value) { lastActionbarSecond = value; }
        public synchronized void cancelTasks() {
            if (promptTask != null) { promptTask.cancel(); promptTask = null; }
        }
    }

    public enum SessionState {
        LOADING, CAPTCHA, REGISTER, LOGIN, AUTHENTICATING,
        TOTP_VERIFY, FORCE_EMAIL, AUTHENTICATED, LOCKED
    }
}
