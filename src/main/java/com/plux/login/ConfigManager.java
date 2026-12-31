package com.plux.login;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;

public class ConfigManager {

    private static final int CONFIG_VERSION = 1;
    private static final String[] RESOURCE_NAMES = {"settings.yml", "messages.yml", "gui.yml", "actions.yml"};

    private final PluxLogin plugin;
    private volatile FileConfiguration config;
    private volatile FileConfiguration messageConfig;
    private volatile FileConfiguration guiConfig;
    private volatile FileConfiguration actionConfig;
    private File messageFile;
    private File welcomeFile;
    private File joinFile;
    private volatile List<String> welcomeMessages = Collections.emptyList();
    private volatile List<String> rawWelcomeLines = Collections.emptyList();
    private volatile List<String> rawJoinLines = Collections.emptyList();
    private volatile Pattern passwordPattern = Pattern.compile("^[a-zA-Z0-9_!@#$%^&*]+$");

    private final Map<UUID, com.plux.login.platform.PlatformScheduler.TaskHandle> welcomeTasks = new HashMap<>();
    private Set<String> mappedSettingPaths;

    public ConfigManager(PluxLogin plugin) {
        this.plugin = plugin;
    }

    /**
     * Loads and validates a complete snapshot before publishing any of its fields.
     * Existing administrator files are never replaced by bundled resources.
     */
    public synchronized void loadConfig() {
        try {
            prepareResources();
            FileConfiguration settings = loadYaml(new File(plugin.getDataFolder(), "settings.yml"));
            FileConfiguration messages = loadYaml(new File(plugin.getDataFolder(), "messages.yml"));
            FileConfiguration gui = loadYaml(new File(plugin.getDataFolder(), "gui.yml"));
            FileConfiguration actions = loadYaml(new File(plugin.getDataFolder(), "actions.yml"));
            validateAndPublish(settings, messages, gui, actions);
        } catch (Exception error) {
            if (config != null) {
                plugin.getLogger().severe("配置重载/校验失败，已保留上一次完整配置: " + error.getMessage());
                throw new IllegalStateException("配置重载失败", error);
            }
            plugin.getLogger().severe("首次配置加载/校验失败: " + error.getMessage());
            throw new IllegalStateException("配置无效，插件拒绝使用默认配置覆盖安全策略并启动", error);
        }
    }

    private void prepareResources() throws IOException, InvalidConfigurationException {
        File dataFolder = plugin.getDataFolder();
        if (!dataFolder.exists() && !dataFolder.mkdirs()) {
            throw new IOException("无法创建插件数据目录: " + dataFolder.getAbsolutePath());
        }

        File settingsFile = new File(dataFolder, "settings.yml");
        messageFile = new File(dataFolder, "messages.yml");
        File guiFile = new File(dataFolder, "gui.yml");
        File actionsFile = new File(dataFolder, "actions.yml");
        File legacyConfigFile = new File(dataFolder, "config.yml");
        File legacyMessageFile = new File(dataFolder, "message.yml");
        welcomeFile = new File(dataFolder, "welcome.txt");
        joinFile = new File(dataFolder, "join.txt");

        boolean importSettings = legacyConfigFile.isFile() && !settingsFile.exists();
        boolean importMessages = legacyMessageFile.isFile() && !messageFile.exists();
        boolean importWelcome = welcomeFile.isFile() && !actionsFile.exists();
        boolean importJoin = joinFile.isFile() && !actionsFile.exists();
        if (importSettings || importMessages || importWelcome || importJoin) {
            backupLegacyFiles(legacyConfigFile, legacyMessageFile, welcomeFile, joinFile);
        }

        for (String resourceName : RESOURCE_NAMES) {
            File target = new File(dataFolder, resourceName);
            if (!target.exists()) {
                plugin.saveResource(resourceName, false);
            }
        }

        FileConfiguration settings = loadYaml(settingsFile);
        FileConfiguration messages = loadYaml(messageFile);
        FileConfiguration gui = loadYaml(guiFile);
        FileConfiguration actions = loadYaml(actionsFile);

        boolean settingsChanged = false;
        boolean messagesChanged = false;
        boolean actionsChanged = false;

        if (importSettings) {
            FileConfiguration legacy = loadLegacyYaml(legacyConfigFile);
            mappedSettingPaths = new HashSet<>();
            try {
                migrateSettings(legacy, settings);
                copyUnknownKeys(legacy, settings, "legacy", mappedSettingPaths);
            } finally {
                mappedSettingPaths = null;
            }
            settingsChanged = true;
            plugin.getLogger().info("旧 config.yml 已迁移到 settings.yml，原文件保持不变。");
        }
        if (importMessages) {
            FileConfiguration legacy = loadLegacyYaml(legacyMessageFile);
            copyKnownValues(legacy, messages);
            copyUnknownKeys(legacy, messages, "legacy");
            messagesChanged = true;
            plugin.getLogger().info("旧 message.yml 已迁移到 messages.yml，原文件保持不变。");
        }
        if (importWelcome) {
            actions.set("authenticated", readLegacyActions(welcomeFile));
            actionsChanged = true;
        }
        if (importJoin) {
            actions.set("join", readLegacyActions(joinFile));
            actionsChanged = true;
        }
        if (importWelcome || importJoin) {
            plugin.getLogger().info("旧 welcome.txt/join.txt 已迁移到 actions.yml，原文件保持不变。");
        }

        settingsChanged |= mergeMissing(loadResourceYaml("settings.yml"), settings);
        messagesChanged |= mergeMissing(loadResourceYaml("messages.yml"), messages);
        boolean guiChanged = mergeMissing(loadResourceYaml("gui.yml"), gui);
        actionsChanged |= mergeMissing(loadResourceYaml("actions.yml"), actions);

        if (settingsChanged) settings.save(settingsFile);
        if (messagesChanged) messages.save(messageFile);
        if (guiChanged) gui.save(guiFile);
        if (actionsChanged) actions.save(actionsFile);
    }

    private void backupLegacyFiles(File... files) throws IOException {
        File backupDirectory = new File(new File(plugin.getDataFolder(), "backups"),
                "config-" + new SimpleDateFormat("yyyyMMdd-HHmmss-SSS").format(new Date()));
        for (File file : files) {
            if (file == null || !file.isFile()) continue;
            if (!backupDirectory.exists() && !backupDirectory.mkdirs()) {
                throw new IOException("无法创建配置备份目录: " + backupDirectory.getAbsolutePath());
            }
            Files.copy(file.toPath(), new File(backupDirectory, file.getName()).toPath());
        }
        if (backupDirectory.isDirectory()) {
            plugin.getLogger().info("旧配置已备份到 " + backupDirectory.getAbsolutePath());
        }
    }

    private void migrateSettings(FileConfiguration legacy, FileConfiguration target) {
        copyValue(legacy, target, "database.type", "storage.type");
        copyValue(legacy, target, "database.sqlite-path", "storage.sqlite.path");
        copyValue(legacy, target, "storage.type", "storage.type");
        copyValue(legacy, target, "storage.revision", "storage.revision");
        copyValue(legacy, target, "storage.sqlite.path", "storage.sqlite.path");
        copyKnownSection(legacy, target, "database.mysql", "storage.mysql");
        copyValue(legacy, target, "database.mysql.use-ssl", "storage.mysql.ssl");
        copyValue(legacy, target, "database.mysql.ssl", "storage.mysql.ssl");

        copyValue(legacy, target, "mysql.host", "storage.mysql.host");
        copyValue(legacy, target, "mysql.port", "storage.mysql.port");
        copyValue(legacy, target, "mysql.database", "storage.mysql.database");
        copyValue(legacy, target, "mysql.username", "storage.mysql.username");
        copyValue(legacy, target, "mysql.password", "storage.mysql.password");
        copyValue(legacy, target, "mysql.use-ssl", "storage.mysql.ssl");
        copyValue(legacy, target, "mysql.ssl", "storage.mysql.ssl");
        copyValue(legacy, target, "mysql.pool-size", "storage.mysql.pool-size");
        copyValue(legacy, target, "mysql.min-idle", "storage.mysql.min-idle");
        copyValue(legacy, target, "mysql.connection-timeout", "storage.mysql.connection-timeout");
        copyValue(legacy, target, "mysql.idle-timeout", "storage.mysql.idle-timeout");
        copyValue(legacy, target, "mysql.max-lifetime", "storage.mysql.max-lifetime");
        copyKnownSection(legacy, target, "storage.mysql", "storage.mysql");
        copyKnownSection(legacy, target, "async", "async");
        copyKnownSection(legacy, target, "bindings", "bindings");

        copyValue(legacy, target, "timeouts.login", "auth.timeouts.login");
        copyValue(legacy, target, "timeouts.register", "auth.timeouts.register");
        copyValue(legacy, target, "login.auto-login-duration", "auth.login.auto-login-duration");
        copyValue(legacy, target, "captcha.enabled", "auth.captcha.enabled");
        copyValue(legacy, target, "captcha.length", "auth.captcha.length");
        copyValue(legacy, target, "captcha.alpha-numeric", "auth.captcha.alpha-numeric");
        copyValue(legacy, target, "captcha.timeout", "auth.captcha.timeout");

        copyValue(legacy, target, "security.max-wrong-password", "security.max-wrong-password");
        copyValue(legacy, target, "security.max-kick-count", "security.max-kick-count");
        if (legacy.isList("security.kick-commands")) {
            if (mappedSettingPaths != null) mappedSettingPaths.add("security.kick-commands");
            target.set("security.kick-commands", legacy.getStringList("security.kick-commands"));
        } else {
            copyValue(legacy, target, "security.kick-command", "security.kick-command");
            String single = legacy.getString("security.kick-command");
            if (single != null && !single.isEmpty()) {
                target.set("security.kick-commands", Collections.singletonList(single));
            }
        }
        copyValue(legacy, target, "security.global-cooldown", "security.global-cooldown");
        copyValue(legacy, target, "security.action-cooldown", "security.action-cooldown");
        copyValue(legacy, target, "allowed-commands", "security.allowed-commands");
        copyValue(legacy, target, "security.allowed-commands", "security.allowed-commands");

        copyValue(legacy, target, "password.min-length", "password-policy.min-length");
        copyValue(legacy, target, "password.max-length", "password-policy.max-length");
        copyValue(legacy, target, "password.pattern", "password-policy.pattern");
        copyValue(legacy, target, "password.bcrypt-cost", "password-policy.bcrypt-cost");
        copyValue(legacy, target, "password-policy.bcrypt-cost", "password-policy.bcrypt-cost");

        copyKnownSection(legacy, target, "totp", "totp");
        copyValue(legacy, target, "anti-bot.enabled", "anti-bot.enabled");
        copyValue(legacy, target, "anti-bot.min-interval", "anti-bot.min-interval");
        copyValue(legacy, target, "anti-bot.max-fast-joins", "anti-bot.max-fast-joins");
        copyValue(legacy, target, "anti-bot.temp-ban-duration", "anti-bot.temp-ban-duration");

        copyValue(legacy, target, "email.enabled", "bindings.email.enabled");
        copyValue(legacy, target, "email.host", "bindings.email.host");
        copyValue(legacy, target, "email.port", "bindings.email.port");
        copyValue(legacy, target, "email.username", "bindings.email.username");
        copyValue(legacy, target, "email.password", "bindings.email.password");
        copyValue(legacy, target, "email.from", "bindings.email.from");
        copyValue(legacy, target, "email.code-validity", "bindings.email.code-validity");
        copyValue(legacy, target, "email.cooldown", "bindings.email.cooldown");
        copyValue(legacy, target, "qq.enabled", "bindings.qq.enabled");
        copyValue(legacy, target, "qq.use-email", "bindings.qq.use-email");
        copyValue(legacy, target, "qq.email-domain", "bindings.qq.email-domain");
        copyValue(legacy, target, "qq.code-validity", "bindings.qq.code-validity");
        copyValue(legacy, target, "qq.cooldown", "bindings.qq.cooldown");
        copyValue(legacy, target, "force-email.enabled", "bindings.force-email.enabled");
        copyValue(legacy, target, "force-email.timeout", "bindings.force-email.timeout");

        copyValue(legacy, target, "display.title.enabled", "display.title.enabled");
        copyValue(legacy, target, "display.title.interval", "display.title.interval");
        copyValue(legacy, target, "display.actionbar.enabled", "display.actionbar.enabled");
        copyValue(legacy, target, "display.actionbar.interval", "display.actionbar.interval");
        copyValue(legacy, target, "actionbar.enabled", "display.actionbar.enabled");
        copyValue(legacy, target, "actionbar.interval", "display.actionbar.interval");
        copyValue(legacy, target, "actionbar.captcha", "display.actionbar.captcha");
        copyValue(legacy, target, "actionbar.register", "display.actionbar.register");
        copyValue(legacy, target, "actionbar.login", "display.actionbar.login");
        copyKnownSection(legacy, target, "titles", "display.titles");
        copyValue(legacy, target, "settings.title-update-interval", "display.settings.title-update-interval");
        copyValue(legacy, target, "settings.login-success-title-duration",
                "display.settings.login-success-title-duration");
        copyValue(legacy, target, "settings.register-success-title-duration",
                "display.settings.register-success-title-duration");

        copyValue(legacy, target, "gui.enabled", "gui.enabled");
        copyValue(legacy, target, "web-api.enabled", "api.enabled");
        copyValue(legacy, target, "web-api.bind-address", "api.bind-address");
        copyValue(legacy, target, "web-api.port", "api.port");
        copyValue(legacy, target, "web-api.secret", "api.secret");
        copyValue(legacy, target, "web-api.allowed-origins", "api.allowed-origins");
        copyValue(legacy, target, "web-api.rate-limit", "api.rate-limit");
        copyValue(legacy, target, "web-api.legacy-enabled", "api.legacy-enabled");
        copyValue(legacy, target, "api.enabled", "api.enabled");
        copyKnownSection(legacy, target, "api", "api");
        copyKnownSection(legacy, target, "display", "display");
        copyKnownSection(legacy, target, "password-policy", "password-policy");
        copyKnownSection(legacy, target, "gui", "gui");
        copyValue(legacy, target, "console.enabled", "console.enabled");
        copyKnownSection(legacy, target, "console", "console");
        copyValue(legacy, target, "update-checker.enabled", "update-checker.enabled");
    }

    private void copyKnownSection(FileConfiguration source, FileConfiguration target,
                                  String sourcePath, String targetPath) {
        if (source.isConfigurationSection(sourcePath) && target.isConfigurationSection(targetPath)) {
            org.bukkit.configuration.ConfigurationSection sourceSection = source.getConfigurationSection(sourcePath);
            org.bukkit.configuration.ConfigurationSection targetSection = target.getConfigurationSection(targetPath);
            copyKnownValues(sourceSection, targetSection);
            if (mappedSettingPaths != null) {
                for (String path : sourceSection.getKeys(true)) {
                    if (!sourceSection.isConfigurationSection(path) && targetSection.contains(path)) {
                        mappedSettingPaths.add(sourcePath + "." + path);
                    }
                }
            }
        }
    }

    private void copyKnownValues(org.bukkit.configuration.ConfigurationSection source,
                                 org.bukkit.configuration.ConfigurationSection target) {
        if (source == null || target == null) return;
        for (String path : source.getKeys(true)) {
            if (source.isConfigurationSection(path)) continue;
            if (target.contains(path)) {
                target.set(path, source.get(path));
            }
        }
    }

    private void copyValue(FileConfiguration source, FileConfiguration target,
                           String sourcePath, String targetPath) {
        if (source.contains(sourcePath)) {
            if (mappedSettingPaths != null) mappedSettingPaths.add(sourcePath);
            target.set(targetPath, source.get(sourcePath));
        }
    }

    private void copyUnknownKeys(FileConfiguration source, FileConfiguration target, String legacyRoot) {
        copyUnknownKeys(source, target, legacyRoot, Collections.<String>emptySet());
    }

    private void copyUnknownKeys(FileConfiguration source, FileConfiguration target, String legacyRoot,
                                 Set<String> mappedPaths) {
        for (String path : source.getKeys(true)) {
            if (source.isConfigurationSection(path) || target.contains(path) || mappedPaths.contains(path)) continue;
            String destination = legacyRoot + "." + path;
            target.set(destination, source.get(path));
            plugin.getLogger().warning("旧配置键 " + path + " 没有标准映射，已保留到 " + destination + "。");
        }
    }

    private List<String> readLegacyActions(File file) throws IOException {
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.trim().isEmpty() || line.trim().startsWith("#")) continue;
                lines.add(line);
            }
        }
        return lines;
    }

    private boolean mergeMissing(FileConfiguration defaults, FileConfiguration target) {
        boolean changed = false;
        for (String path : defaults.getKeys(true)) {
            // 只写叶子键；配置节由 set() 自动创建，避免把来源文件的 ConfigurationSection 对象存入用户配置。
            if (defaults.isConfigurationSection(path)) continue;
            if (!target.contains(path)) {
                target.set(path, defaults.get(path));
                changed = true;
            }
        }
        return changed;
    }

    private FileConfiguration loadLegacyYaml(File file) {
        return YamlConfiguration.loadConfiguration(file);
    }

    private FileConfiguration loadYaml(File file) throws IOException, InvalidConfigurationException {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.load(file);
        return yaml;
    }

    private FileConfiguration loadResourceYaml(String resourceName)
            throws IOException, InvalidConfigurationException {
        InputStream stream = plugin.getResource(resourceName);
        if (stream == null) throw new IOException("缺少内置资源 " + resourceName);
        try (Reader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.load(reader);
            return yaml;
        }
    }

    private void validateAndPublish(FileConfiguration settings, FileConfiguration messages,
                                    FileConfiguration gui, FileConfiguration actions)
            throws IOException, InvalidConfigurationException {
        validateAgainstDefaults(loadResourceYaml("settings.yml"), settings);
        validateAgainstDefaults(loadResourceYaml("messages.yml"), messages);
        validateAgainstDefaults(loadResourceYaml("gui.yml"), gui);
        validateAgainstDefaults(loadResourceYaml("actions.yml"), actions);
        validateSettings(settings);
        validateGui(gui);
        validateActions(actions);

        List<String> join = Collections.unmodifiableList(new ArrayList<>(actions.getStringList("join")));
        List<String> authenticated = Collections.unmodifiableList(
                new ArrayList<>(actions.getStringList("authenticated")));
        List<String> coloredWelcome = new ArrayList<>();
        for (String line : authenticated) coloredWelcome.add(Utils.translateColorCodes(line));
        Pattern compiledPattern = Pattern.compile(
                settings.getString("password-policy.pattern", "^[a-zA-Z0-9_!@#$%^&*]+$"));

        this.config = settings;
        this.passwordPattern = compiledPattern;
        this.messageConfig = messages;
        this.guiConfig = gui;
        this.actionConfig = actions;
        this.rawJoinLines = join;
        this.rawWelcomeLines = authenticated;
        this.welcomeMessages = Collections.unmodifiableList(coloredWelcome);
    }

    private void validateAgainstDefaults(FileConfiguration defaults, FileConfiguration actual)
            throws InvalidConfigurationException {
        for (String path : defaults.getKeys(true)) {
            if (!actual.contains(path)) {
                throw new InvalidConfigurationException("缺少配置键 " + path);
            }
            if (defaults.isConfigurationSection(path)) {
                if (!actual.isConfigurationSection(path)) typeError(path, "配置节");
            } else if (defaults.isList(path)) {
                if (!actual.isList(path)) typeError(path, "列表");
            } else {
                Object expected = defaults.get(path);
                if (expected instanceof Boolean && !actual.isBoolean(path)) typeError(path, "布尔值");
                if (expected instanceof Integer && !actual.isInt(path)) typeError(path, "整数");
                if (expected instanceof Long && !actual.isLong(path)) typeError(path, "长整数");
                if (expected instanceof Double && !actual.isDouble(path)) typeError(path, "小数");
                if (expected instanceof String && !actual.isString(path)) typeError(path, "字符串");
            }
        }
    }

    private void typeError(String path, String expected) throws InvalidConfigurationException {
        throw new InvalidConfigurationException("配置键 " + path + " 必须是" + expected);
    }

    private void validateSettings(FileConfiguration settings) throws InvalidConfigurationException {
        if (settings.getInt("config-version") != CONFIG_VERSION) {
            throw new InvalidConfigurationException("settings.yml 的 config-version 必须为 " + CONFIG_VERSION);
        }
        String storage = settings.getString("storage.type", "").toLowerCase(java.util.Locale.ROOT);
        if (!"sqlite".equals(storage) && !"mysql".equals(storage)) {
            throw new InvalidConfigurationException("storage.type 仅支持 sqlite 或 mysql");
        }
        requirePort(settings, "storage.mysql.port");
        requirePort(settings, "api.port");
        requirePort(settings, "console.port");
        requirePositive(settings, "async.db-threads");
        requirePositive(settings, "async.queue-capacity");
        requirePositive(settings, "async.password-threads");
        requirePositive(settings, "async.email-threads");
        requirePositive(settings, "async.http-threads");
        requirePositive(settings, "storage.mysql.pool-size");
        if (settings.getInt("storage.mysql.min-idle") < 0) {
            throw new InvalidConfigurationException("storage.mysql.min-idle 不能小于 0");
        }
        int bcryptCost = settings.getInt("password-policy.bcrypt-cost");
        int min = settings.getInt("password-policy.min-length");
        int max = settings.getInt("password-policy.max-length");
        if (min < 1 || max < min) {
            throw new InvalidConfigurationException("password-policy 长度范围无效");
        }
        try {
            Pattern.compile(settings.getString("password-policy.pattern", ""));
        } catch (RuntimeException error) {
            throw new InvalidConfigurationException("password-policy.pattern 不是有效正则表达式", error);
        }
        requireStringList(settings, "security.allowed-commands");
        requireStringList(settings, "security.kick-commands");
        requireStringList(settings, "api.allowed-origins");

        // 同步对齐 PasswordService 的安全边界：BCrypt cost 必须在 10-14。
        if (bcryptCost < 10 || bcryptCost > 14) {
            throw new InvalidConfigurationException(
                    "password-policy.bcrypt-cost 必须在 10-14 之间（当前 PasswordService 钳制范围）");
        }
        // BCrypt 只取原始密码前 72 字节，超出部分会被静默截断，配置应避免误导。
        int maxBytes = max * 4; // UTF-8 最坏每字符 4 字节
        if (maxBytes > 72) {
            throw new InvalidConfigurationException(
                    "password-policy.max-length 过大；按 UTF-8 计算不能超过 BCrypt 的 72 字节上限");
        }

        // 线程池/队列/连接池上限，防止服务器资源被不合理配置耗尽。
        requireRange(settings, "async.db-threads", 1, 16);
        requireRange(settings, "async.password-threads", 1, 8);
        requireRange(settings, "async.email-threads", 1, 4);
        requireRange(settings, "async.http-threads", 1, 8);
        requireRange(settings, "async.queue-capacity", 1, 4096);

        // MySQL 特定约束
        if ("mysql".equals(storage)) {
            requireRange(settings, "storage.mysql.pool-size", 1, 32);
            int minIdle = settings.getInt("storage.mysql.min-idle");
            int poolSize = settings.getInt("storage.mysql.pool-size");
            if (minIdle > poolSize) {
                throw new InvalidConfigurationException("storage.mysql.min-idle 不能大于 pool-size");
            }
            requirePositive(settings, "storage.mysql.connection-timeout");
            requirePositive(settings, "storage.mysql.idle-timeout");
            requirePositive(settings, "storage.mysql.max-lifetime");
        } else {
            String sqlitePath = settings.getString("storage.sqlite.path", "").trim();
            if (sqlitePath.isEmpty()) {
                throw new InvalidConfigurationException("storage.sqlite.path 不能为空");
            }
        }

        // 认证/超时/验证码/冷却等数值均要求正数且处于合理范围。
        requireRange(settings, "auth.timeouts.login", 5, 3600);
        requireRange(settings, "auth.timeouts.register", 5, 3600);
        requirePositive(settings, "auth.login.auto-login-duration");
        requireRange(settings, "auth.captcha.length", 1, 10);
        requirePositive(settings, "auth.captcha.timeout");

        requirePositive(settings, "security.max-wrong-password");
        requirePositive(settings, "security.max-kick-count");
        requirePositive(settings, "security.global-cooldown");
        requirePositive(settings, "security.action-cooldown");

        requirePositive(settings, "totp.code-validity");
        requireNonNegative(settings, "totp.cooldown");

        requirePositive(settings, "bindings.email.code-validity");
        requireNonNegative(settings, "bindings.email.cooldown");
        requirePositive(settings, "bindings.qq.code-validity");
        requireNonNegative(settings, "bindings.qq.cooldown");
        requirePositive(settings, "bindings.force-email.timeout");

        requirePositive(settings, "anti-bot.min-interval");
        requirePositive(settings, "anti-bot.max-fast-joins");
        requirePositive(settings, "anti-bot.temp-ban-duration");

        // 本地控制台
        if (settings.getBoolean("console.enabled")) {
            requireRange(settings, "console.session-minutes", 1, 1440);
            requirePositive(settings, "console.rate-limit");
        }

        // REST API
        if (settings.getBoolean("api.enabled")) {
            requirePositive(settings, "api.rate-limit");
            String secret = settings.getString("api.secret", "");
            if (secret.length() < 32) {
                throw new InvalidConfigurationException(
                        "api.enabled=true 时，api.secret 必须至少 32 个字符");
            }
            for (Object originObj : settings.getList("api.allowed-origins", Collections.emptyList())) {
                String origin = originObj.toString().trim();
                if (!origin.isEmpty() && !isOriginSafe(origin)) {
                    throw new InvalidConfigurationException(
                            "api.allowed-origins 中的 \"" + origin + "\" 格式不安全（不能使用 *，且必须是带协议的完整 Origin）");
                }
            }
        }
    }

    private boolean isOriginSafe(String origin) {
        if ("*".equals(origin)) return false;
        return origin.startsWith("http://") || origin.startsWith("https://");
    }

    private void requireRange(FileConfiguration configuration, String path, int min, int max) throws InvalidConfigurationException {
        int value = configuration.getInt(path);
        if (value < min || value > max) {
            throw new InvalidConfigurationException(path + " 必须在 " + min + "-" + max + " 之间");
        }
    }

    private void requireNonNegative(FileConfiguration configuration, String path) throws InvalidConfigurationException {
        if (configuration.getInt(path) < 0) {
            throw new InvalidConfigurationException(path + " 不能小于 0");
        }
    }

    private void validateGui(FileConfiguration gui) throws InvalidConfigurationException {
        if (gui.getInt("config-version") != CONFIG_VERSION) {
            throw new InvalidConfigurationException("gui.yml 的 config-version 必须为 " + CONFIG_VERSION);
        }
        int pageSize = gui.getInt("page-size");
        if (pageSize < 9 || pageSize > 54 || pageSize % 9 != 0) {
            throw new InvalidConfigurationException("gui.page-size 必须是 9-54 之间 9 的倍数");
        }
        requirePositive(gui, "confirm-timeout-seconds");
    }

    private void validateActions(FileConfiguration actions) throws InvalidConfigurationException {
        if (actions.getInt("config-version") != CONFIG_VERSION) {
            throw new InvalidConfigurationException("actions.yml 的 config-version 必须为 " + CONFIG_VERSION);
        }
        requireStringList(actions, "join");
        requireStringList(actions, "authenticated");
    }

    private void requirePort(FileConfiguration configuration, String path) throws InvalidConfigurationException {
        int value = configuration.getInt(path);
        if (value < 1 || value > 65535) {
            throw new InvalidConfigurationException(path + " 必须是 1-65535 的端口");
        }
    }

    private void requirePositive(FileConfiguration configuration, String path) throws InvalidConfigurationException {
        if (configuration.getInt(path) < 1) {
            throw new InvalidConfigurationException(path + " 必须大于 0");
        }
    }

    private void requireStringList(FileConfiguration configuration, String path) throws InvalidConfigurationException {
        for (Object value : configuration.getList(path, Collections.emptyList())) {
            if (!(value instanceof String)) typeError(path, "字符串列表");
        }
    }

    // ========== 通用消息 ==========

    public String msg(String path) {
        return Utils.translateColorCodes(messageConfig.getString(path, ""));
    }

    public String msg(String path, String defaultValue) {
        return Utils.translateColorCodes(messageConfig.getString(path, defaultValue));
    }

    public String msg(String path, String placeholder, String value) {
        return msg(path).replace(placeholder, value);
    }

    public String prefix() { return getMessagePrefix(); }

    public String getMessagePrefix() {
        String prefix = messageConfig.getString("prefix");
        if (prefix == null || prefix.isEmpty()) return "";
        return Utils.translateColorCodes(prefix);
    }

    // ========== 登录/注册消息 ==========

    public String getLoginSuccessMessage() { return msg("login.success"); }
    public String getLoginWrongPasswordMessage(int remaining) { return msg("login.wrong-password", "{remaining}", String.valueOf(remaining)); }
    public String getLoginNotRegisteredMessage() { return msg("login.not-registered"); }
    public String getLoginAlreadyLoggedInMessage() { return msg("login.already-logged-in"); }
    public String getLoginAutoLoginMessage() { return msg("login.auto-login"); }
    public String getLoginNeedLoginMessage() { return msg("login.need-login"); }
    public String getLoginTimeoutKickMessage() { return msg("login.timeout-kick"); }
    public String getLoginMaxWrongKickMessage() { return msg("login.max-wrong-kick"); }
    public String getLoginLogoutSuccessMessage() { return msg("login.logout-success"); }
    public String getRegisterSuccessMessage() { return msg("register.success"); }
    public String getRegisterPasswordMismatchMessage() { return msg("register.password-mismatch"); }
    public String getRegisterPasswordTooShortMessage(int min) { return msg("register.password-too-short", "{min}", String.valueOf(min)); }
    public String getRegisterPasswordTooLongMessage(int max) { return msg("register.password-too-long", "{max}", String.valueOf(max)); }
    public String getRegisterPasswordInvalidMessage() { return msg("register.password-invalid"); }
    public String getRegisterAlreadyRegisteredMessage() { return msg("register.already-registered"); }
    public String getRegisterNeedCaptchaMessage() { return msg("register.need-captcha"); }
    public String getRegisterCaptchaWrongMessage() { return msg("register.captcha-wrong"); }
    public String getRegisterCaptchaExpiredMessage() { return msg("register.captcha-expired"); }
    public String getRegisterTimeoutKickMessage() { return msg("register.timeout-kick"); }
    public String getRegisterNeedRegisterMessage() { return prefix() + msg("register.need-register"); }
    public String getRegisterCaptchaMessage(String captcha) { return prefix() + msg("register.captcha-message", "{captcha}", captcha); }

    // ========== 验证码/邮箱/QQ 消息 ==========

    public String getCaptchaMessage(String captcha) { return msg("captcha.message", "{code}", captcha); }
    public String getCaptchaPromptMessage() { return msg("captcha.prompt"); }
    public String getCaptchaSuccessMessage() { return msg("captcha.success"); }
    public String getEmailBindSuccessMessage() { return msg("email.bind-success"); }
    public String getEmailBindFailedMessage() { return msg("email.bind-failed"); }
    public String getEmailAlreadyBoundMessage() { return msg("email.already-bound"); }
    public String getEmailCodeSentMessage() { return msg("email.code-sent"); }
    public String getEmailCodeWrongMessage() { return msg("email.code-wrong"); }
    public String getEmailCodeExpiredMessage() { return msg("email.code-expired"); }
    public String getEmailCooldownMessage(int time) { return msg("email.cooldown", "{time}", String.valueOf(time)); }
    public String getEmailNeedVerifyMessage() { return msg("email.need-verify"); }
    public String getEmailNotBoundMessage() { return msg("email.not-bound"); }
    public String getEmailInvalidMessage() { return msg("email.invalid"); }
    public String getEmailNoPendingMessage() { return msg("email.no-pending"); }
    public String getQQBindSuccessMessage() { return msg("qq.bind-success"); }
    public String getQQBindFailedMessage() { return msg("qq.bind-failed"); }
    public String getQQAlreadyBoundMessage() { return msg("qq.already-bound"); }
    public String getQQCodeSentMessage() { return msg("qq.code-sent"); }
    public String getQQCodeWrongMessage() { return msg("qq.code-wrong"); }
    public String getQQCodeExpiredMessage() { return msg("qq.code-expired"); }
    public String getQQCooldownMessage(int time) { return msg("qq.cooldown", "{time}", String.valueOf(time)); }
    public String getQQNeedVerifyMessage() { return msg("qq.need-verify"); }
    public String getQQNotBoundMessage() { return msg("qq.not-bound"); }
    public String getQQInvalidMessage() { return msg("qq.invalid"); }
    public String getQQNoPendingMessage() { return msg("qq.no-pending"); }

    // ========== 限制/错误消息 ==========

    public String getChatDeniedMessage() { return msg("restrictions.chat-denied"); }
    public String getCommandDeniedMessage() { return msg("restrictions.command-denied"); }
    public String getMoveDeniedMessage() { return msg("restrictions.move-denied"); }
    public String getInteractDeniedMessage() { return msg("restrictions.interact-denied"); }
    public String getBreakDeniedMessage() { return msg("restrictions.break-denied"); }
    public String getPlaceDeniedMessage() { return msg("restrictions.place-denied"); }
    public String getDamageDeniedMessage() { return msg("restrictions.damage-denied"); }
    public String getInventoryDeniedMessage() { return msg("restrictions.inventory-denied"); }
    public String getErrorDatabaseErrorMessage() { return msg("error.database-error"); }
    public String getErrorEmailErrorMessage() { return msg("error.email-error"); }
    public String getErrorUnknownErrorMessage() { return msg("error.unknown-error"); }
    public String getErrorPlayerOnlyMessage() { return msg("error.player-only"); }
    public String getErrorNeedLoginFirstMessage() { return msg("error.need-login-first"); }
    public String getErrorNoPermissionMessage() { return msg("error.no-permission"); }
    public String getErrorPlayerNotFoundMessage() { return msg("error.player-not-found"); }

    // ========== 密码与绑定变更消息 ==========

    public String getPasswordResetEmailCodeSentMessage() { return msg("password-reset.email-code-sent"); }
    public String getPasswordResetQQCodeSentMessage() { return msg("password-reset.qq-code-sent"); }
    public String getPasswordResetVerifySuccessMessage() { return msg("password-reset.verify-success"); }
    public String getPasswordResetNoBindingMessage(String method) { return msg("password-reset.no-binding", "{method}", method); }
    public String getPasswordResetInvalidMethodMessage() { return msg("password-reset.invalid-method"); }
    public String getChangePasswordSuccessMessage() { return msg("change-password.success"); }
    public String getChangePasswordWrongOldMessage() { return msg("change-password.wrong-old-password"); }
    public String getChangePasswordSameMessage() { return msg("change-password.same-password"); }
    public String getChangePasswordNeedLoginMessage() { return msg("change-password.need-login"); }
    public String getChangeEmailSuccessMessage() { return msg("change-email.success"); }
    public String getChangeEmailWrongOldMessage() { return msg("change-email.wrong-old-email"); }
    public String getChangeEmailCodeSentMessage() { return msg("change-email.code-sent"); }
    public String getChangeEmailVerifySuccessMessage(String email) { return msg("change-email.verify-success", "{email}", email); }
    public String getChangeEmailSameMessage() { return msg("change-email.same-email"); }
    public String getChangeEmailNeedLoginMessage() { return msg("change-email.need-login"); }
    public String getChangeEmailNeedVerifyFirstMessage() { return msg("change-email.need-verify-first"); }
    public String getChangeQQSuccessMessage() { return msg("change-qq.success"); }
    public String getChangeQQWrongOldMessage() { return msg("change-qq.wrong-old-qq"); }
    public String getChangeQQCodeSentMessage() { return msg("change-qq.code-sent"); }
    public String getChangeQQVerifySuccessMessage(String qq) { return msg("change-qq.verify-success", "{qq}", qq); }
    public String getChangeQQSameMessage() { return msg("change-qq.same-qq"); }
    public String getChangeQQNeedLoginMessage() { return msg("change-qq.need-login"); }
    public String getChangeQQNeedVerifyFirstMessage() { return msg("change-qq.need-verify-first"); }

    // ========== 主命令/TOTP/插件/其他消息 ==========

    public String getMainCommandHelpHeader() { return msg("main-command.help-header"); }
    public String getMainCommandHelpFooter() { return msg("main-command.help-footer"); }
    public String getMainCommandReloadSuccess() { return msg("main-command.reload-success"); }
    public String getMainCommandUpdateChecking() { return msg("main-command.update-checking"); }
    public String getMainCommandUpdateCheckComplete() { return msg("main-command.update-check-complete"); }
    public String getMainCommandVersion() { return msg("main-command.version"); }
    public String getTotpEnabledMessage() { return msg("totp.enabled"); }
    public String getTotpDisabledMessage() { return msg("totp.disabled"); }
    public String getTotpQrCodeMessage(String url) { return msg("totp.qr-code", "{url}", url); }
    public String getTotpCodeSentMessage() { return msg("totp.code-sent"); }
    public String getTotpCodeWrongMessage() { return msg("totp.code-wrong"); }
    public String getTotpCodeExpiredMessage() { return msg("totp.code-expired"); }
    public String getTotpCooldownMessage(int time) { return msg("totp.cooldown", "{time}", String.valueOf(time)); }
    public String getTotpNeedVerifyMessage() { return msg("totp.need-verify"); }
    public String getTotpAlreadyEnabledMessage() { return msg("totp.already-enabled"); }
    public String getTotpNotEnabledMessage() { return msg("totp.not-enabled"); }
    public String getTotpNeedLoginMessage() { return msg("totp.need-login"); }
    public String getTotpVerifySuccessMessage() { return msg("totp.verify-success"); }
    public String getTotpVerifyFailedMessage() { return msg("totp.verify-failed"); }
    public String getTotpUsageMessage() { return msg("totp.usage"); }
    public String getTotpUsageConfirmMessage() { return msg("totp.usage-c"); }
    public String getPluginEnableMessage() {
        return msg("plugin.enable.message")
                .replace("{version}", plugin.getDescription().getVersion())
                .replace("{storage}", getStorageType().toUpperCase(java.util.Locale.ROOT))
                .replace("{revision}", String.valueOf(getDatabaseRevision()))
                .replace("{queue}", String.valueOf(getAsyncQueueCapacity()))
                .replace("{cost}", String.valueOf(getBcryptCost()))
                .replace("{api}", String.valueOf(isWebApiEnabled()))
                .replace("{console}", String.valueOf(isConsoleEnabled()));
    }
    public String getPluginDisableMessage() { return msg("plugin.disable.message"); }
    public String getGlobalCooldownMessage(int time) { return msg("global.cooldown", "{time}", String.valueOf(time)); }
    public String getForceEmailRequiredMessage() { return msg("force-email.required"); }
    public String getForceEmailPromptMessage() { return msg("force-email.prompt"); }
    public String getForceEmailKickMessage() { return msg("force-email.kick-message"); }
    public String getUsageLoginMessage() { return msg("misc.usage-login"); }
    public String getUsageRegisterMessage() { return msg("misc.usage-register"); }
    public String getUsageCaptchaMessage() { return msg("misc.usage-captcha"); }
    public String getUsageMailMessage() { return msg("misc.usage-mail"); }
    public String getUsageMailcMessage() { return msg("misc.usage-mailc"); }
    public String getUsageQQMessage() { return msg("misc.usage-qq"); }
    public String getUsageQQcMessage() { return msg("misc.usage-qqc"); }
    public String getUsageLogoutMessage() { return msg("misc.usage-logout"); }
    public String getUsageRegdelMessage() { return msg("misc.usage-regdel"); }
    public String getUsageMailzhpassMessage() { return msg("misc.usage-mailzhpass"); }
    public String getUsageQqzhpassMessage() { return msg("misc.usage-qqzhpass"); }
    public String getUsageChangepassMessage() { return msg("misc.usage-changepass"); }
    public String getUsageChangemailMessage() { return msg("misc.usage-changemail"); }
    public String getUsageChangeqqMessage() { return msg("misc.usage-changeqq"); }
    public String getAdminRegdelSuccessMessage(String player) { return msg("admin.regdel-success", "{player}", player); }
    public String getAdminRegdelFailedMessage() { return msg("admin.regdel-failed"); }

    // ========== Title / Actionbar ==========

    public boolean isTitleEnabled() { return config.getBoolean("display.title.enabled", true); }
    public int getTitleInterval() { return config.getInt("display.title.interval", 3); }
    public String getCaptchaTitle() { return coloredSetting("display.titles.captcha.title", "&e请输入验证码"); }
    public String getCaptchaSubtitle() { return coloredSetting("display.titles.captcha.subtitle", "&6使用 /captcha <验证码>"); }
    public String getCaptchaSubtitle(int remaining) { return getCaptchaSubtitle().replace("{time}", String.valueOf(remaining)); }
    public String getRegisterTitle() { return coloredSetting("display.titles.register.title", "&e请注册账号"); }
    public String getRegisterSubtitle() { return coloredSetting("display.titles.register.subtitle", "&6使用 /register <密码> <重复密码>"); }
    public String getRegisterSubtitle(int remaining) { return getRegisterSubtitle().replace("{time}", String.valueOf(remaining)); }
    public String getLoginTitle() { return coloredSetting("display.titles.login.title", "&e请登录"); }
    public String getLoginSubtitle() { return coloredSetting("display.titles.login.subtitle", "&6使用 /login <密码>"); }
    public String getLoginSubtitle(int remaining) { return getLoginSubtitle().replace("{time}", String.valueOf(remaining)); }
    public String getCaptchaActionbar(int remaining) { return coloredSetting("display.actionbar.captcha", "&e剩余时间: &6{time} &e| 请输入验证码").replace("{time}", String.valueOf(remaining)); }
    public String getRegisterActionbar(int remaining) { return coloredSetting("display.actionbar.register", "&e剩余时间: &6{time} &e| 请注册账号").replace("{time}", String.valueOf(remaining)); }
    public String getLoginActionbar(int remaining) { return coloredSetting("display.actionbar.login", "&e剩余时间: &6{time} &e| 请登录").replace("{time}", String.valueOf(remaining)); }
    public String getLoginSuccessTitle() { return coloredSetting("display.titles.login-success.title", "&a登录成功"); }
    public String getLoginSuccessSubtitle() { return coloredSetting("display.titles.login-success.subtitle", "&a欢迎回来！"); }
    public String getRegisterSuccessTitle() { return coloredSetting("display.titles.register-success.title", "&a注册成功"); }
    public String getRegisterSuccessSubtitle() { return coloredSetting("display.titles.register-success.subtitle", "&a欢迎加入服务器！"); }
    public boolean isCaptchaTitleEnabled() { return config.getBoolean("display.titles.captcha.enabled", true); }
    public boolean isRegisterTitleEnabled() { return config.getBoolean("display.titles.register.enabled", true); }
    public boolean isLoginTitleEnabled() { return config.getBoolean("display.titles.login.enabled", true); }
    public boolean isLoginSuccessTitleEnabled() { return config.getBoolean("display.titles.login-success.enabled", true); }
    public boolean isRegisterSuccessTitleEnabled() { return config.getBoolean("display.titles.register-success.enabled", true); }
    public boolean isActionbarEnabled() { return config.getBoolean("display.actionbar.enabled", true); }
    public int getActionbarInterval() { return config.getInt("display.actionbar.interval", 1); }
    public int getTitleUpdateInterval() { return config.getInt("display.settings.title-update-interval", 20); }
    public int getLoginSuccessTitleDuration() { return config.getInt("display.settings.login-success-title-duration", 3); }
    public int getRegisterSuccessTitleDuration() { return config.getInt("display.settings.register-success-title-duration", 3); }

    private String coloredSetting(String path, String defaultValue) {
        return Utils.translateColorCodes(config.getString(path, defaultValue));
    }

    // ========== 旧核心配置（新路径） ==========

    public int getLoginTimeout() { return config.getInt("auth.timeouts.login", 300); }
    public int getRegistrationTimeout() { return config.getInt("auth.timeouts.register", 300); }
    public int getAutoLoginDuration() { return config.getInt("auth.login.auto-login-duration", 7200); }
    public int getMaxWrongPassword() { return config.getInt("security.max-wrong-password", 5); }
    public int getMaxKickCount() { return config.getInt("security.max-kick-count", 3); }
    public List<String> getKickCommands() { return new ArrayList<>(config.getStringList("security.kick-commands")); }
    public int getMaxPasswordLength() { return config.getInt("password-policy.max-length", 32); }
    public int getMinPasswordLength() { return config.getInt("password-policy.min-length", 6); }
    public Pattern getPasswordPattern() { return passwordPattern; }
    public boolean isCaptchaEnabled() { return config.getBoolean("auth.captcha.enabled", true); }
    public int getCaptchaLength() { return config.getInt("auth.captcha.length", 4); }
    public boolean isAlphaNumCaptcha() { return config.getBoolean("auth.captcha.alpha-numeric", false); }
    public int getCaptchaTimeout() { return config.getInt("auth.captcha.timeout", 120); }
    public boolean isEmailEnabled() { return config.getBoolean("bindings.email.enabled", false); }
    public String getEmailHost() { return config.getString("bindings.email.host", "smtp.qq.com"); }
    public int getEmailPort() { return config.getInt("bindings.email.port", 465); }
    public String getEmailUsername() { return config.getString("bindings.email.username", ""); }
    public String getEmailPassword() { return config.getString("bindings.email.password", ""); }
    public String getEmailFrom() { return config.getString("bindings.email.from", "PluxLogin <noreply@example.com>"); }
    public int getEmailCodeValidity() { return config.getInt("bindings.email.code-validity", 300); }
    public int getEmailCooldown() { return config.getInt("bindings.email.cooldown", 60); }
    public boolean isQQEnabled() { return config.getBoolean("bindings.qq.enabled", false); }
    public boolean isQQUseEmail() { return config.getBoolean("bindings.qq.use-email", true); }
    public String getQQEmailDomain() { return config.getString("bindings.qq.email-domain", "qq.com"); }
    public int getQQCodeValidity() { return config.getInt("bindings.qq.code-validity", 300); }
    public int getQQCooldown() { return config.getInt("bindings.qq.cooldown", 60); }
    public boolean isUpdateCheckerEnabled() { return config.getBoolean("update-checker.enabled", true); }
    public boolean isTOTPEnabled() { return config.getBoolean("totp.enabled", true); }
    public String getTOTPIssuer() { return config.getString("totp.issuer", "PluxLogin"); }
    public int getTOTPCodeValidity() { return config.getInt("totp.code-validity", 300); }
    public int getTOTPCooldown() { return config.getInt("totp.cooldown", 60); }
    public int getGlobalActionCooldown() { return config.getInt("security.action-cooldown", 5); }
    public List<String> getAllowedCommands() { return new ArrayList<>(config.getStringList("security.allowed-commands")); }
    public boolean isForceEmailEnabled() { return config.getBoolean("bindings.force-email.enabled", false); }
    public int getForceEmailTimeout() { return config.getInt("bindings.force-email.timeout", 120); }
    public boolean isAntiBotEnabled() { return config.getBoolean("anti-bot.enabled", true); }
    public long getAntiBotMinInterval() { return config.getLong("anti-bot.min-interval", 5000L); }
    public int getAntiBotMaxFastJoins() { return config.getInt("anti-bot.max-fast-joins", 3); }
    public long getAntiBotTempBanDuration() { return config.getLong("anti-bot.temp-ban-duration", 300L); }
    public String getAntiBotTempBanKickMessage(int remaining) { return prefix() + msg("login.temp-ban-kick", "{time}", String.valueOf(remaining)); }

    // ========== 存储、异步、安全服务、GUI ==========

    public int getConfigVersion() { return config.getInt("config-version", CONFIG_VERSION); }
    public String getStorageType() { return config.getString("storage.type", "sqlite").toLowerCase(java.util.Locale.ROOT); }
    public int getDatabaseRevision() { return config.getInt("storage.revision", 1); }
    public String getSqlitePath() { return config.getString("storage.sqlite.path", "plugins/PluxLogin/data.db"); }
    public String getMysqlHost() { return config.getString("storage.mysql.host", "127.0.0.1"); }
    public int getMysqlPort() { return config.getInt("storage.mysql.port", 3306); }
    public String getMysqlDatabase() { return config.getString("storage.mysql.database", "pluxlogin"); }
    public String getMysqlUsername() { return config.getString("storage.mysql.username", "root"); }
    public String getMysqlPassword() { return config.getString("storage.mysql.password", ""); }
    public int getMysqlPoolSize() { return config.getInt("storage.mysql.pool-size", 10); }
    public int getMysqlMinIdle() { return config.getInt("storage.mysql.min-idle", 2); }
    public long getMysqlConnectionTimeout() { return config.getLong("storage.mysql.connection-timeout", 30000L); }
    public long getMysqlIdleTimeout() { return config.getLong("storage.mysql.idle-timeout", 600000L); }
    public long getMysqlMaxLifetime() { return config.getLong("storage.mysql.max-lifetime", 1800000L); }
    public boolean isMysqlSsl() { return config.getBoolean("storage.mysql.ssl", false); }
    public int getAsyncDbThreads() { return config.getInt("async.db-threads", 2); }
    public int getAsyncQueueCapacity() { return config.getInt("async.queue-capacity", 256); }
    public int getAsyncPasswordThreads() { return config.getInt("async.password-threads", 2); }
    public int getAsyncEmailThreads() { return config.getInt("async.email-threads", 1); }
    public int getAsyncHttpThreads() { return config.getInt("async.http-threads", 2); }
    public int getBcryptCost() { return config.getInt("password-policy.bcrypt-cost", 12); }
    public boolean isGuiEnabled() { return config.getBoolean("gui.enabled", true); }
    public String getGuiTitle() { return Utils.translateColorCodes(guiConfig.getString("title", "&6&lPluxLogin 管理面板")); }
    public int getGuiPageSize() { return guiConfig.getInt("page-size", 27); }
    public int getGuiConfirmTimeoutSeconds() { return guiConfig.getInt("confirm-timeout-seconds", 15); }
    public boolean isWebApiEnabled() { return config.getBoolean("api.enabled", false); }
    public String getApiBindAddress() { return config.getString("api.bind-address", "127.0.0.1"); }
    public int getWebApiPort() { return config.getInt("api.port", 8701); }
    public String getWebApiSecret() { return config.getString("api.secret", ""); }
    public String getWebApiBindAddress() { return getApiBindAddress(); }
    public List<String> getApiAllowedOrigins() { return new ArrayList<>(config.getStringList("api.allowed-origins")); }
    public List<String> getWebApiAllowedOrigins() { return getApiAllowedOrigins(); }
    public int getApiRateLimit() { return config.getInt("api.rate-limit", 120); }
    public int getWebApiRateLimit() { return getApiRateLimit(); }
    public boolean getApiLegacyEnabled() { return config.getBoolean("api.legacy-enabled", false); }
    public boolean isWebApiLegacyEnabled() { return getApiLegacyEnabled(); }
    public boolean isConsoleEnabled() { return config.getBoolean("console.enabled", false); }
    public String getConsoleBindAddress() { return config.getString("console.bind-address", "127.0.0.1"); }
    public int getConsolePort() { return config.getInt("console.port", 8702); }
    public int getConsoleSessionMinutes() { return config.getInt("console.session-minutes", 30); }
    public int getConsoleRateLimit() { return config.getInt("console.rate-limit", 30); }

    // ========== 动作执行 ==========

    public void executeActions(Player player, List<String> lines) {
        if (player == null) return;
        cancelWelcomeTask(player);
        if (lines == null || lines.isEmpty()) return;
        final List<String> snapshot = new ArrayList<>(lines);
        final UUID playerId = player.getUniqueId();
        final com.plux.login.platform.PlatformScheduler.TaskHandle[] self =
                new com.plux.login.platform.PlatformScheduler.TaskHandle[1];
        Runnable action = new Runnable() {
            private int index;
            private long delayTicks;

            @Override public void run() {
                if (!player.isOnline() || index >= snapshot.size()) {
                    finish(playerId, self[0]);
                    if (self[0] != null) self[0].cancel();
                    return;
                }
                if (delayTicks > 0L) { delayTicks--; return; }
                String line = snapshot.get(index++);
                String processed = line.replace("{player}", player.getName()).replace("%player%", player.getName());
                if (line.startsWith("[DELAY]")) {
                    try {
                        int seconds = Integer.parseInt(processed.substring("[DELAY]".length()).trim());
                        if (seconds < 0) throw new NumberFormatException("negative");
                        delayTicks = seconds * 20L;
                    } catch (NumberFormatException error) {
                        player.sendMessage(Utils.translateColorCodes("&c延时失败: 格式应为 [DELAY] 秒数"));
                    }
                } else if (line.startsWith("[TP]")) {
                    handleTeleport(player, processed);
                } else if (line.startsWith("[COMMAND]")) {
                    String command = processed.substring("[COMMAND]".length()).trim();
                    if (command.startsWith("/")) command = command.substring(1);
                    if (!command.isEmpty()) {
                        final String consoleCommand = command;
                        plugin.getPlatformScheduler().runGlobal(() ->
                                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), consoleCommand));
                    }
                } else player.sendMessage(Utils.translateColorCodes(processed));
            }
        };
        com.plux.login.platform.PlatformScheduler.TaskHandle handle =
                plugin.getPlatformScheduler().runAtPlayerTimer(player, action, 0L, 1L);
        self[0] = handle;
        synchronized (welcomeTasks) { welcomeTasks.put(playerId, handle); }
    }

    public void executeJoinActions(Player player) { executeActions(player, rawJoinLines); }
    public void executeWelcomeActions(Player player) { executeActions(player, rawWelcomeLines); }

    private void handleTeleport(Player player, String processed) {
        String[] parts = processed.substring("[TP]".length()).trim().split("\\s+");
        if (parts.length < 4) {
            player.sendMessage(Utils.translateColorCodes("&c传送失败: 格式应为 [TP] world x y z [yaw] [pitch]"));
            return;
        }
        try {
            World world = Bukkit.getWorld(parts[0]);
            if (world == null) {
                player.sendMessage(Utils.translateColorCodes("&c传送失败: 找不到世界 " + parts[0]));
                return;
            }
            double x = Double.parseDouble(parts[1]);
            double y = Double.parseDouble(parts[2]);
            double z = Double.parseDouble(parts[3]);
            float yaw = parts.length >= 5 ? Float.parseFloat(parts[4]) : player.getLocation().getYaw();
            float pitch = parts.length >= 6 ? Float.parseFloat(parts[5]) : player.getLocation().getPitch();
            player.teleport(new Location(world, x, y, z, yaw, pitch));
        } catch (NumberFormatException error) {
            player.sendMessage(Utils.translateColorCodes("&c传送失败: 坐标格式错误"));
        }
    }

    private void finish(UUID playerId, com.plux.login.platform.PlatformScheduler.TaskHandle task) {
        synchronized (welcomeTasks) {
            com.plux.login.platform.PlatformScheduler.TaskHandle current = welcomeTasks.get(playerId);
            if (current != null && current == task) welcomeTasks.remove(playerId);
        }
    }

    public void cancelWelcomeTask(Player player) {
        if (player != null) cancelWelcomeTask(player.getUniqueId());
    }

    public void cancelWelcomeTask(UUID playerId) {
        com.plux.login.platform.PlatformScheduler.TaskHandle task;
        synchronized (welcomeTasks) { task = welcomeTasks.remove(playerId); }
        if (task != null) task.cancel();
    }

    /** Cancels every per-player action task without touching a global shared task. */
    public void cancelWelcomeTask() {
        List<com.plux.login.platform.PlatformScheduler.TaskHandle> tasks;
        synchronized (welcomeTasks) {
            tasks = new ArrayList<>(welcomeTasks.values());
            welcomeTasks.clear();
        }
        for (com.plux.login.platform.PlatformScheduler.TaskHandle task : tasks) task.cancel();
    }

    // ========== 辅助方法 ==========

    public List<String> getWelcomeMessages(String playerName) {
        ArrayList<String> messages = new ArrayList<>(welcomeMessages.size());
        for (String line : welcomeMessages) messages.add(line.replace("{player}", playerName));
        return messages;
    }

    public String translateColorCodes(String message) { return Utils.translateColorCodes(message); }
    public String getPrefix() { return getMessagePrefix(); }
}
