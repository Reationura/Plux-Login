package com.plux.login.web.console;

import com.google.gson.JsonObject;
import com.plux.login.PlayerData;
import com.plux.login.PluxLogin;
import com.plux.login.auth.AdminService;
import com.plux.login.web.WebSupport;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.configuration.file.YamlConfiguration;

/** Loopback-only management UI with independent credentials, sessions and CSRF protection. */
public final class LocalWebConsole {
    private static final String COOKIE_NAME = "plux_console_session";
    private static final long ABSOLUTE_SESSION_MILLIS = 12L * 60L * 60L * 1000L;
    private final PluxLogin plugin;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private HttpServer server;
    private ThreadPoolExecutor executor;
    private WebSupport.RateLimiter loginLimiter;
    private WebSupport.RateLimiter requestLimiter;
    private volatile boolean running;
    private int port;

    public LocalWebConsole(PluxLogin plugin) { this.plugin = plugin; }

    public void start() throws IOException {
        if (running) return;
        File credentials = credentialsFile(plugin);
        if (!credentials.isFile()) {
            plugin.getLogger().warning("本地控制台尚未初始化，HTTP 服务未启动。请在服务端控制台执行 /pluxlogin console setup 生成凭据（生成后自动启动）。");
            return;
        }
        String bind = plugin.getConfigManager().getConsoleBindAddress();
        InetAddress address = InetAddress.getByName(bind == null || bind.trim().isEmpty() ? "127.0.0.1" : bind.trim());
        if (!address.isLoopbackAddress())
            throw new IllegalStateException("本地控制台只允许绑定回环地址；远程访问请使用 SSH 隧道");
        port = plugin.getConfigManager().getConsolePort();
        loginLimiter = new WebSupport.RateLimiter(10, 60_000L);
        requestLimiter = new WebSupport.RateLimiter(plugin.getConfigManager().getConsoleRateLimit(), 60_000L);
        int threads = Math.max(2, plugin.getConfigManager().getAsyncHttpThreads());
        executor = new ThreadPoolExecutor(threads, threads, 30L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(Math.max(16, plugin.getConfigManager().getAsyncQueueCapacity())),
                new ConsoleThreadFactory(), new ThreadPoolExecutor.AbortPolicy());
        server = HttpServer.create(new InetSocketAddress(address, port), 0);
        server.createContext("/", this::handle);
        server.setExecutor(executor);
        server.start();
        running = true;
        plugin.getLogger().info("本地 Web 控制台已监听 http://" + address.getHostAddress() + ":" + port
                + "；仅限回环连接，请勿暴露到公网");
    }

    public void stop() {
        running = false;
        sessions.clear();
        if (server != null) { server.stop(0); server = null; }
        if (executor != null) { executor.shutdownNow(); executor = null; }
    }

    public boolean isRunning() { return running; }

    public static synchronized String resetAdminPassword(PluxLogin plugin) {
        String password = WebSupport.randomToken(12);
        try {
            File file = credentialsFile(plugin);
            File parent = file.getParentFile();
            if (!parent.exists() && !parent.mkdirs()) throw new IOException("无法创建 security 目录");
            YamlConfiguration yaml = new YamlConfiguration();
            yaml.set("username", "admin");
            yaml.set("passwordHash", plugin.getPasswordService().hash(password));
            yaml.set("updatedAt", System.currentTimeMillis());
            saveAtomic(yaml, file);
            LocalWebConsole console = plugin.getLocalWebConsole();
            if (console != null) {
                console.sessions.clear();
                if (!console.isRunning() && plugin.getConfigManager().isConsoleEnabled()) {
                    try {
                        console.start();
                    } catch (Exception startError) {
                        plugin.getLogger().warning("控制台凭据已生成，但 HTTP 服务启动失败: " + startError.getMessage());
                    }
                }
            }
            plugin.getAuditLogger().log("server-console", "CONSOLE_PASSWORD_RESET", "admin", true, "");
            return password;
        } catch (IOException error) {
            throw new IllegalStateException("无法保存本地控制台凭据: " + error.getMessage(), error);
        }
    }

    private void handle(HttpExchange exchange) {
        String requestId = WebSupport.requestId();
        exchange.getResponseHeaders().set("X-Request-Id", requestId);
        try {
            if (!running || exchange.getRemoteAddress() == null || exchange.getRemoteAddress().getAddress() == null
                    || !exchange.getRemoteAddress().getAddress().isLoopbackAddress()) {
                WebSupport.error(exchange, 403, "仅允许回环连接", requestId); return;
            }
            if (!validHost(exchange)) {
                WebSupport.error(exchange, 421, "无效 Host", requestId); return;
            }
            String path = normalize(exchange.getRequestURI().getPath());
            if (!path.startsWith("/console/api/")) {
                staticResource(exchange, path, requestId); return;
            }
            if (!requestLimiter.allow(WebSupport.client(exchange))) {
                WebSupport.error(exchange, 429, "请求过于频繁", requestId); return;
            }
            if ("/console/api/login".equals(path)) {
                require(exchange, "POST"); requireOrigin(exchange); login(exchange, requestId); return;
            }
            Session session = authenticated(exchange);
            if (session == null) {
                WebSupport.error(exchange, 401, "会话无效或已过期", requestId); return;
            }
            if (!WebSupport.constantTimeEquals(session.client, WebSupport.client(exchange))) {
                sessions.remove(session.id);
                WebSupport.error(exchange, 401, "会话来源已变化", requestId); return;
            }
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                require(exchange, "POST"); requireOrigin(exchange);
                String csrf = exchange.getRequestHeaders().getFirst("X-CSRF-Token");
                if (!WebSupport.constantTimeEquals(session.csrf, csrf)) {
                    WebSupport.error(exchange, 403, "CSRF 校验失败", requestId); return;
                }
            }
            route(exchange, path, session, requestId);
        } catch (IllegalArgumentException error) {
            WebSupport.error(exchange, 400, error.getMessage(), requestId);
        } catch (IllegalStateException error) {
            WebSupport.error(exchange, 409, "当前状态不允许执行该操作", requestId);
        } catch (Throwable error) {
            if (!(error instanceof WebSupport.RequestException))
                plugin.getLogger().warning("本地控制台请求失败 requestId=" + requestId + ": " + error.getMessage());
            WebSupport.failure(exchange, error, requestId);
        }
    }

    private void login(HttpExchange exchange, String requestId) throws Exception {
        if (!loginLimiter.allow(WebSupport.client(exchange))) {
            exchange.getResponseHeaders().set("Retry-After", "60");
            WebSupport.error(exchange, 429, "登录尝试过多，请稍后再试", requestId); return;
        }
        JsonObject body = WebSupport.body(exchange);
        String username = WebSupport.text(body, "username", "");
        String password = WebSupport.text(body, "password", "");
        if (username.length() > 64 || password.length() > 256)
            throw new WebSupport.RequestException(400, "凭据长度无效");
        YamlConfiguration credentials = YamlConfiguration.loadConfiguration(credentialsFile(plugin));
        String expectedUser = credentials.getString("username", "admin");
        String hash = credentials.getString("passwordHash", "");
        if (hash.isEmpty()) throw new IOException("控制台凭据不可用");
        boolean valid = WebSupport.await(plugin.getAsyncExecutor().password(
                () -> plugin.getPasswordService().verify(password, hash).isSuccess()))
                && WebSupport.constantTimeEquals(expectedUser, username);
        if (!valid) {
            plugin.getAuditLogger().log("web-console@" + WebSupport.client(exchange), "CONSOLE_LOGIN", "admin", false, "");
            WebSupport.error(exchange, 401, "用户名或密码错误", requestId); return;
        }
        cleanupSessions();
        while (sessions.size() >= 128) sessions.remove(sessions.keySet().iterator().next());
        long now = System.currentTimeMillis();
        Session session = new Session(WebSupport.randomToken(32), WebSupport.randomToken(32), expectedUser,
                WebSupport.client(exchange), now, now + absoluteTimeout());
        sessions.put(session.id, session);
        exchange.getResponseHeaders().add("Set-Cookie", COOKIE_NAME + "=" + session.id
                + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=" + (absoluteTimeout() / 1000L));
        Map<String, Object> result = session(session);
        WebSupport.success(exchange, 200, result);
        plugin.getAuditLogger().log("web-console@" + session.client, "CONSOLE_LOGIN", "admin", true, "");
    }

    private void route(HttpExchange exchange, String path, Session session, String requestId) throws Exception {
        String method = exchange.getRequestMethod();
        if ("/console/api/session".equals(path)) {
            require(exchange, "GET"); WebSupport.success(exchange, 200, session(session)); return;
        }
        if ("/console/api/logout".equals(path)) {
            sessions.remove(session.id);
            exchange.getResponseHeaders().add("Set-Cookie", COOKIE_NAME
                    + "=deleted; Path=/; HttpOnly; SameSite=Strict; Max-Age=0");
            WebSupport.success(exchange, 200, message("已安全登出")); return;
        }
        if ("/console/api/dashboard".equals(path)) {
            require(exchange, "GET");
            WebSupport.success(exchange, 200, WebSupport.await(plugin.getAdminService().dashboard())); return;
        }
        if ("/console/api/players".equals(path)) {
            require(exchange, "GET");
            Map<String, List<String>> query = WebSupport.query(exchange.getRequestURI().getRawQuery());
            int offset = WebSupport.intParameter(query, "offset", 0, 0, 10_000_000);
            int limit = WebSupport.intParameter(query, "limit", 25, 1, 100);
            String search = WebSupport.parameter(query, "search", "");
            if (search.length() > 64) throw new WebSupport.RequestException(400, "search 最长 64 字符");
            AdminService.PlayerPage page = WebSupport.await(plugin.getAdminService().players(offset, limit, search));
            List<Map<String, Object>> rows = new ArrayList<>();
            for (PlayerData data : page.getPlayers()) rows.add(WebSupport.player(data, true));
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("players", rows); result.put("total", page.getTotal());
            result.put("offset", page.getOffset()); result.put("limit", page.getSize());
            WebSupport.success(exchange, 200, result); return;
        }
        if ("/console/api/audit".equals(path)) {
            require(exchange, "GET");
            Map<String, List<String>> query = WebSupport.query(exchange.getRequestURI().getRawQuery());
            int limit = WebSupport.intParameter(query, "limit", 80, 1, 200);
            WebSupport.success(exchange, 200, plugin.getAuditLogger().recent(limit)); return;
        }
        if ("/console/api/admin-password".equals(path)) {
            changeAdminPassword(exchange, session); return;
        }
        if ("/console/api/imports/authme/dry-run".equals(path)) {
            com.plux.login.importer.authme.SourceConfig source = WebSupport.authMeSource(WebSupport.body(exchange));
            WebSupport.success(exchange, 202, plugin.getAuthMeImportJobs().dryRun(source,
                    "web-console:" + session.username)); return;
        }
        if ("/console/api/imports/authme/confirm".equals(path)) {
            JsonObject body = WebSupport.body(exchange);
            String jobId = WebSupport.text(body, "jobId", WebSupport.text(body, "sourceJobId", ""));
            String token = WebSupport.text(body, "confirmationToken", WebSupport.text(body, "confirmToken", ""));
            WebSupport.success(exchange, 202, plugin.getAuthMeImportJobs().confirm(jobId, token,
                    "web-console:" + session.username)); return;
        }
        if ("/console/api/imports".equals(path)) {
            require(exchange, "GET"); WebSupport.success(exchange, 200, plugin.getAuthMeImportJobs().recent()); return;
        }
        if (path.startsWith("/console/api/imports/")) {
            require(exchange, "GET");
            String id = path.substring("/console/api/imports/".length());
            if (id.indexOf('/') >= 0) { WebSupport.error(exchange, 404, "接口不存在", requestId); return; }
            try { WebSupport.success(exchange, 200, plugin.getAuthMeImportJobs().status(id)); }
            catch (IllegalArgumentException missing) { WebSupport.error(exchange, 404, "导入任务不存在", requestId); }
            return;
        }
        if (path.startsWith("/console/api/players/")) {
            playerAction(exchange, method, path, session, requestId); return;
        }
        WebSupport.error(exchange, 404, "接口不存在", requestId);
    }

    private void playerAction(HttpExchange exchange, String method, String path,
                              Session session, String requestId) throws Exception {
        String remainder = path.substring("/console/api/players/".length());
        String[] parts = remainder.split("/", -1);
        if (parts.length < 1 || parts.length > 2) throw new WebSupport.RequestException(404, "接口不存在");
        UUID uuid;
        try { uuid = UUID.fromString(parts[0]); }
        catch (RuntimeException error) { throw new WebSupport.RequestException(400, "无效 UUID"); }
        PlayerData data = WebSupport.await(plugin.getAdminService().player(uuid));
        if (data == null) throw new WebSupport.RequestException(404, "账号不存在");
        if (parts.length == 1) {
            require(exchange, "GET"); WebSupport.success(exchange, 200, WebSupport.player(data, true)); return;
        }
        require(exchange, "POST");
        String actor = "web-console:" + session.username;
        if ("logout".equals(parts[1])) {
            plugin.getAdminService().forceLogout(actor, uuid);
            WebSupport.success(exchange, 200, message("会话撤销已调度")); return;
        }
        JsonObject body = WebSupport.body(exchange);
        long revision = WebSupport.longValue(body, "revision", -1L);
        if (revision < 0) throw new WebSupport.RequestException(400, "必须提供 revision");
        if (revision != data.getRevision()) throw new WebSupport.RequestException(409, "账号已变化，请刷新后重试");
        String confirmation = WebSupport.text(body, "confirmation", "");
        if (!WebSupport.constantTimeEquals(data.getUsername(), confirmation))
            throw new WebSupport.RequestException(400, "请输入完整玩家名确认危险操作");
        AdminService.OperationResult result;
        switch (parts[1]) {
            case "password-reset": result = WebSupport.await(plugin.getAdminService().resetPassword(actor, uuid, data.getRevision())); break;
            case "unbind-email": result = WebSupport.await(plugin.getAdminService().unbindEmail(actor, uuid, data.getRevision())); break;
            case "unbind-qq": result = WebSupport.await(plugin.getAdminService().unbindQQ(actor, uuid, data.getRevision())); break;
            case "disable-2fa": result = WebSupport.await(plugin.getAdminService().disableTotp(actor, uuid, data.getRevision())); break;
            case "delete": result = WebSupport.await(plugin.getAdminService().delete(actor, uuid, data.getRevision())); break;
            default: WebSupport.error(exchange, 404, "接口不存在", requestId); return;
        }
        if (!result.isSuccess()) throw new WebSupport.RequestException(409, result.getMessage());
        Map<String, Object> response = message(result.getMessage());
        if (result.getTemporaryPassword() != null) response.put("temporaryPassword", result.getTemporaryPassword());
        WebSupport.success(exchange, 200, response);
    }

    private void changeAdminPassword(HttpExchange exchange, Session session) throws Exception {
        JsonObject body = WebSupport.body(exchange);
        String current = WebSupport.text(body, "currentPassword", "");
        String replacement = WebSupport.text(body, "newPassword", "");
        String repeat = WebSupport.text(body, "confirmPassword", "");
        if (replacement.length() < 12 || replacement.length() > 72
                || replacement.getBytes(StandardCharsets.UTF_8).length > 72)
            throw new WebSupport.RequestException(400, "新密码须为 12-72 字符，且 UTF-8 编码不超过 72 字节");
        if (!WebSupport.constantTimeEquals(replacement, repeat))
            throw new WebSupport.RequestException(400, "两次输入的新密码不一致");
        YamlConfiguration credentials = YamlConfiguration.loadConfiguration(credentialsFile(plugin));
        String hash = credentials.getString("passwordHash", "");
        boolean valid = WebSupport.await(plugin.getAsyncExecutor().password(
                () -> plugin.getPasswordService().verify(current, hash).isSuccess()));
        if (!valid) throw new WebSupport.RequestException(403, "当前密码错误");
        String newHash = WebSupport.await(plugin.getAsyncExecutor().password(
                () -> plugin.getPasswordService().hash(replacement)));
        synchronized (LocalWebConsole.class) {
            credentials.set("passwordHash", newHash);
            credentials.set("updatedAt", System.currentTimeMillis());
            saveAtomic(credentials, credentialsFile(plugin));
            sessions.clear();
        }
        exchange.getResponseHeaders().add("Set-Cookie", COOKIE_NAME
                + "=deleted; Path=/; HttpOnly; SameSite=Strict; Max-Age=0");
        plugin.getAuditLogger().log("web-console:" + session.username, "CONSOLE_PASSWORD_CHANGE", "admin", true, "");
        WebSupport.success(exchange, 200, message("密码已修改，请重新登录"));
    }

    private Session authenticated(HttpExchange exchange) {
        String cookies = exchange.getRequestHeaders().getFirst("Cookie");
        if (cookies == null) return null;
        String id = null;
        for (String cookie : cookies.split(";")) {
            String[] pair = cookie.trim().split("=", 2);
            if (pair.length == 2 && COOKIE_NAME.equals(pair[0])) { id = pair[1]; break; }
        }
        if (id == null || id.length() != 64) return null;
        Session session = sessions.get(id);
        if (session == null) return null;
        long now = System.currentTimeMillis();
        if (now > session.absoluteExpiresAt || now - session.lastSeen > idleTimeout()) {
            sessions.remove(id); return null;
        }
        session.lastSeen = now;
        cleanupSessions();
        return session;
    }

    private void staticResource(HttpExchange exchange, String path, String requestId) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            WebSupport.error(exchange, 405, "静态资源仅允许 GET", requestId); return;
        }
        String resource;
        String type;
        if ("/".equals(path) || "/index.html".equals(path)) { resource = "web-console/index.html"; type = "text/html; charset=utf-8"; }
        else if ("/assets/app.css".equals(path)) { resource = "web-console/app.css"; type = "text/css; charset=utf-8"; }
        else if ("/assets/app.js".equals(path)) { resource = "web-console/app.js"; type = "application/javascript; charset=utf-8"; }
        else if ("/assets/favicon.svg".equals(path)) { resource = "web-console/favicon.svg"; type = "image/svg+xml"; }
        else { WebSupport.error(exchange, 404, "资源不存在", requestId); return; }
        try (InputStream input = plugin.getResource(resource)) {
            if (input == null) throw new IOException("缺少内置资源 " + resource);
            java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[4096]; int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
            WebSupport.send(exchange, 200, type, new String(output.toByteArray(), StandardCharsets.UTF_8));
        }
    }

    private boolean validHost(HttpExchange exchange) {
        String host = exchange.getRequestHeaders().getFirst("Host");
        if (host == null) return false;
        host = host.toLowerCase(java.util.Locale.ROOT);
        return ("127.0.0.1:" + port).equals(host) || ("localhost:" + port).equals(host)
                || ("[::1]:" + port).equals(host);
    }

    private void requireOrigin(HttpExchange exchange) {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        String expected = "http://" + exchange.getRequestHeaders().getFirst("Host").toLowerCase(java.util.Locale.ROOT);
        if (!WebSupport.constantTimeEquals(expected, origin))
            throw new WebSupport.RequestException(403, "Origin 校验失败");
    }

    private Map<String, Object> session(Session session) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("username", session.username); value.put("csrfToken", session.csrf);
        value.put("idleMinutes", idleTimeout() / 60_000L);
        value.put("absoluteExpiresAt", session.absoluteExpiresAt); return value;
    }

    private long idleTimeout() {
        return Math.max(5, Math.min(plugin.getConfigManager().getConsoleSessionMinutes(), 240)) * 60_000L;
    }

    private long absoluteTimeout() { return Math.max(idleTimeout(), ABSOLUTE_SESSION_MILLIS); }

    private void cleanupSessions() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Session> entry : sessions.entrySet()) {
            Session value = entry.getValue();
            if (now > value.absoluteExpiresAt || now - value.lastSeen > idleTimeout()) sessions.remove(entry.getKey(), value);
        }
    }

    private static File credentialsFile(PluxLogin plugin) {
        return new File(new File(plugin.getDataFolder(), "security"), "console.yml");
    }

    private static void saveAtomic(YamlConfiguration yaml, File target) throws IOException {
        File temp = new File(target.getParentFile(), target.getName() + ".tmp");
        yaml.save(temp);
        try { Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (AtomicMoveNotSupportedException error) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static Map<String, Object> message(String text) {
        Map<String, Object> value = new LinkedHashMap<>(); value.put("message", text); return value;
    }

    private static void require(HttpExchange exchange, String method) {
        if (!method.equalsIgnoreCase(exchange.getRequestMethod()))
            throw new WebSupport.RequestException(405, "仅允许 " + method + " 请求");
    }

    private static String normalize(String path) {
        if (path == null || path.isEmpty()) return "/";
        while (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
        return path;
    }

    private static final class Session {
        private final String id, csrf, username, client;
        private final long absoluteExpiresAt;
        private volatile long lastSeen;
        private Session(String id, String csrf, String username, String client, long now, long absoluteExpiresAt) {
            this.id = id; this.csrf = csrf; this.username = username; this.client = client;
            this.lastSeen = now; this.absoluteExpiresAt = absoluteExpiresAt;
        }
    }

    private static final class ConsoleThreadFactory implements ThreadFactory {
        private final AtomicInteger sequence = new AtomicInteger();
        @Override public Thread newThread(Runnable task) {
            Thread thread = new Thread(task, "PluxLogin-Console-" + sequence.incrementAndGet());
            thread.setDaemon(true); return thread;
        }
    }
}
