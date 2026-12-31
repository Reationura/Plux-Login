package com.plux.login;

import com.google.gson.JsonObject;
import com.plux.login.auth.AdminService;
import com.plux.login.web.WebSupport;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Versioned, authenticated REST API. No Bukkit or blocking DB work runs on the server thread. */
public final class WebApiServer {
    private final PluxLogin plugin;
    private HttpServer server;
    private ThreadPoolExecutor executor;
    private WebSupport.RateLimiter rateLimiter;
    private volatile boolean running;
    private long startTime;
    private String secret;
    private Set<String> allowedOrigins = new HashSet<>();

    public WebApiServer(PluxLogin plugin) { this.plugin = plugin; }

    public void start() throws IOException {
        if (running) return;
        secret = trim(plugin.getConfigManager().getWebApiSecret());
        if (secret.length() < 32)
            throw new IllegalStateException("Web API 已启用，但 api.secret 少于 32 个字符；已拒绝启动 HTTP 服务");
        String bind = trim(plugin.getConfigManager().getWebApiBindAddress());
        if (bind.isEmpty()) bind = "127.0.0.1";
        int port = plugin.getConfigManager().getWebApiPort();
        allowedOrigins = new HashSet<>(plugin.getConfigManager().getWebApiAllowedOrigins());
        rateLimiter = new WebSupport.RateLimiter(plugin.getConfigManager().getWebApiRateLimit(), 60_000L);
        executor = new ThreadPoolExecutor(Math.max(2, plugin.getConfigManager().getAsyncHttpThreads()),
                Math.max(2, plugin.getConfigManager().getAsyncHttpThreads()), 30L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(Math.max(16, plugin.getConfigManager().getAsyncQueueCapacity())),
                new HttpThreadFactory(), new ThreadPoolExecutor.AbortPolicy());
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName(bind), port), 0);
        server.createContext("/api", this::handle);
        server.setExecutor(executor);
        server.start();
        startTime = System.currentTimeMillis();
        running = true;
        plugin.getLogger().info("REST API 已监听 " + bind + ":" + port + "（/api/v1，CORS "
                + (allowedOrigins.isEmpty() ? "关闭" : "白名单") + "）");
    }

    public void stop() {
        running = false;
        if (server != null) { server.stop(0); server = null; }
        if (executor != null) { executor.shutdownNow(); executor = null; }
    }

    public boolean isRunning() { return running; }

    private void handle(HttpExchange exchange) {
        String requestId = WebSupport.requestId();
        exchange.getResponseHeaders().set("X-Request-Id", requestId);
        try {
            if (!applyCors(exchange, requestId)) return;
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                WebSupport.send(exchange, 204, null, "");
                return;
            }
            if (!rateLimiter.allow(WebSupport.client(exchange))) {
                exchange.getResponseHeaders().set("Retry-After", "60");
                WebSupport.error(exchange, 429, "请求过于频繁", requestId);
                return;
            }
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            if (!WebSupport.constantTimeEquals("Bearer " + secret, authorization)) {
                exchange.getResponseHeaders().set("WWW-Authenticate", "Bearer realm=\"PluxLogin\"");
                WebSupport.error(exchange, 401, "无效或缺失 Bearer 凭据", requestId);
                return;
            }
            String path = normalize(exchange.getRequestURI().getPath());
            if (path.startsWith("/api/v1/")) routeV1(exchange, path, requestId);
            else if (plugin.getConfigManager().isWebApiLegacyEnabled() && path.startsWith("/api/"))
                routeLegacy(exchange, path, requestId);
            else WebSupport.error(exchange, 404, "接口不存在", requestId);
        } catch (IllegalArgumentException error) {
            WebSupport.error(exchange, 400, error.getMessage(), requestId);
        } catch (IllegalStateException error) {
            WebSupport.error(exchange, 409, "当前状态不允许执行该操作", requestId);
        } catch (Throwable error) {
            if (!(error instanceof WebSupport.RequestException))
                plugin.getLogger().warning("REST 请求失败 requestId=" + requestId + ": " + error.getMessage());
            WebSupport.failure(exchange, error, requestId);
        }
    }

    private void routeV1(HttpExchange exchange, String path, String requestId) throws Exception {
        String method = exchange.getRequestMethod().toUpperCase(java.util.Locale.ROOT);
        if ("/api/v1/status".equals(path)) {
            require(method, "GET");
            WebSupport.success(exchange, 200, status());
            return;
        }
        if ("/api/v1/players".equals(path)) {
            require(method, "GET");
            Map<String, List<String>> query = WebSupport.query(exchange.getRequestURI().getRawQuery());
            int offset = WebSupport.intParameter(query, "offset", 0, 0, 10_000_000);
            int limit = WebSupport.intParameter(query, "limit", 50, 1, 100);
            String search = WebSupport.parameter(query, "search", "");
            if (search.length() > 64) throw new WebSupport.RequestException(400, "search 最长 64 字符");
            AdminService.PlayerPage page = WebSupport.await(plugin.getAdminService().players(offset, limit, search));
            List<Map<String, Object>> rows = new ArrayList<>();
            for (PlayerData data : page.getPlayers()) rows.add(WebSupport.player(data, true));
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("players", rows); result.put("total", page.getTotal());
            result.put("offset", page.getOffset()); result.put("limit", page.getSize());
            WebSupport.success(exchange, 200, result);
            return;
        }
        if ("/api/v1/audit".equals(path)) {
            require(method, "GET");
            Map<String, List<String>> query = WebSupport.query(exchange.getRequestURI().getRawQuery());
            int limit = WebSupport.intParameter(query, "limit", 50, 1, 200);
            WebSupport.success(exchange, 200, plugin.getAuditLogger().recent(limit));
            return;
        }
        if ("/api/v1/imports/authme/dry-run".equals(path)) {
            require(method, "POST");
            com.plux.login.importer.authme.SourceConfig source = WebSupport.authMeSource(WebSupport.body(exchange));
            WebSupport.success(exchange, 202, plugin.getAuthMeImportJobs().dryRun(source,
                    "api@" + WebSupport.client(exchange)));
            return;
        }
        if ("/api/v1/imports/authme/confirm".equals(path)) {
            require(method, "POST");
            JsonObject body = WebSupport.body(exchange);
            // 兼容 jobId/confirmationToken（2.1.x 实际字段）与 sourceJobId/confirmToken（旧文档别名）。
            String jobId = WebSupport.text(body, "jobId", WebSupport.text(body, "sourceJobId", ""));
            String token = WebSupport.text(body, "confirmationToken", WebSupport.text(body, "confirmToken", ""));
            WebSupport.success(exchange, 202, plugin.getAuthMeImportJobs().confirm(jobId, token,
                    "api@" + WebSupport.client(exchange)));
            return;
        }
        if ("/api/v1/imports".equals(path)) {
            require(method, "GET");
            WebSupport.success(exchange, 200, plugin.getAuthMeImportJobs().recent());
            return;
        }
        if (path.startsWith("/api/v1/imports/")) {
            require(method, "GET");
            String id = path.substring("/api/v1/imports/".length());
            if (id.indexOf('/') >= 0) { WebSupport.error(exchange, 404, "接口不存在", requestId); return; }
            try { WebSupport.success(exchange, 200, plugin.getAuthMeImportJobs().status(id)); }
            catch (IllegalArgumentException missing) { WebSupport.error(exchange, 404, "导入任务不存在", requestId); }
            return;
        }
        if (path.startsWith("/api/v1/players/")) {
            routePlayer(exchange, method, path, requestId);
            return;
        }
        WebSupport.error(exchange, 404, "接口不存在", requestId);
    }

    private void routePlayer(HttpExchange exchange, String method, String path, String requestId) throws Exception {
        String remainder = path.substring("/api/v1/players/".length());
        String[] parts = remainder.split("/", -1);
        if (parts.length < 1 || parts.length > 2 || parts[0].isEmpty()) {
            WebSupport.error(exchange, 404, "接口不存在", requestId); return;
        }
        UUID uuid;
        try { uuid = UUID.fromString(parts[0]); }
        catch (IllegalArgumentException error) { throw new WebSupport.RequestException(400, "无效 UUID"); }
        PlayerData data = WebSupport.await(plugin.getAdminService().player(uuid));
        if (data == null) throw new WebSupport.RequestException(404, "账号不存在");
        if (parts.length == 1) {
            if ("GET".equalsIgnoreCase(method)) {
                WebSupport.success(exchange, 200, WebSupport.player(data, true));
                return;
            }
            if ("DELETE".equalsIgnoreCase(method)) {
                JsonObject body = WebSupport.body(exchange);
                checkRevision(data, body);
                AdminService.OperationResult deleted = WebSupport.await(plugin.getAdminService().delete(
                        "api@" + WebSupport.client(exchange), uuid, data.getRevision()));
                if (!deleted.isSuccess()) throw new WebSupport.RequestException(409, deleted.getMessage());
                WebSupport.success(exchange, 200, message(deleted.getMessage()));
                return;
            }
            throw new WebSupport.RequestException(405, "仅允许 GET 或 DELETE 请求");
        }
        String action = parts[1];
        String actor = "api@" + WebSupport.client(exchange);
        if ("logout".equals(action)) {
            require(method, "POST");
            plugin.getAdminService().forceLogout(actor, uuid);
            WebSupport.success(exchange, 200, message("会话撤销已调度"));
            return;
        }
        boolean knownAction = "password-reset".equals(action) || "unbind-email".equals(action)
                || "unbind-qq".equals(action) || "disable-2fa".equals(action);
        if (!knownAction) { WebSupport.error(exchange, 404, "接口不存在", requestId); return; }
        // 先校验方法，避免对非 POST 请求读取/校验请求体并返回误导性的 400。
        require(method, "POST");
        JsonObject body = WebSupport.body(exchange);
        checkRevision(data, body);
        AdminService.OperationResult result;
        if ("password-reset".equals(action)) {
            result = WebSupport.await(plugin.getAdminService().resetPassword(actor, uuid, data.getRevision()));
        } else if ("unbind-email".equals(action)) {
            result = WebSupport.await(plugin.getAdminService().unbindEmail(actor, uuid, data.getRevision()));
        } else if ("unbind-qq".equals(action)) {
            result = WebSupport.await(plugin.getAdminService().unbindQQ(actor, uuid, data.getRevision()));
        } else {
            result = WebSupport.await(plugin.getAdminService().disableTotp(actor, uuid, data.getRevision()));
        }
        if (result == null) throw new IOException("管理服务无响应");
        if (!result.isSuccess()) throw new WebSupport.RequestException(409, result.getMessage());
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("message", result.getMessage());
        if (result.getTemporaryPassword() != null) response.put("temporaryPassword", result.getTemporaryPassword());
        WebSupport.success(exchange, 200, response);
    }

    private AdminService.Dashboard status() throws Exception {
        return WebSupport.await(plugin.getAdminService().dashboard());
    }

    private void routeLegacy(HttpExchange exchange, String path, String requestId) throws Exception {
        require(exchange.getRequestMethod(), "GET");
        if ("/api/status".equals(path)) {
            AdminService.Dashboard dashboard = status();
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("plugin", "PluxLogin"); result.put("version", dashboard.version);
            result.put("online", dashboard.online); result.put("maxPlayers", dashboard.maxPlayers);
            result.put("registered", dashboard.registered); result.put("database", dashboard.databaseType.toLowerCase());
            result.put("uptime", (System.currentTimeMillis() - startTime) / 1000L);
            WebSupport.send(exchange, 200, "application/json; charset=utf-8", WebSupport.GSON.toJson(result));
            return;
        }
        if ("/api/players".equals(path)) {
            List<Map<String, Object>> result = new ArrayList<>();
            for (PluxLogin.PlayerSession session : plugin.getPlayerSessions().values()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("name", session.getPlayerName()); row.put("uuid", session.getUuid().toString());
                row.put("loggedIn", session.isLoggedIn()); result.add(row);
            }
            WebSupport.send(exchange, 200, "application/json; charset=utf-8", WebSupport.GSON.toJson(result));
            return;
        }
        if ("/api/player".equals(path)) {
            Map<String, List<String>> query = WebSupport.query(exchange.getRequestURI().getRawQuery());
            String name = WebSupport.parameter(query, "name", "");
            if (name.isEmpty() || name.length() > 16) throw new WebSupport.RequestException(400, "name 必填且最长 16 字符");
            PlayerData data = WebSupport.await(plugin.getAsyncExecutor().database(
                    () -> plugin.getDatabaseManager().findPlayerByName(name)));
            if (data == null) throw new WebSupport.RequestException(404, "账号不存在");
            Map<String, Object> result = new LinkedHashMap<>(WebSupport.player(data, true));
            result.put("registered", true); result.put("2FAEnabled", data.is2FAEnabled());
            WebSupport.send(exchange, 200, "application/json; charset=utf-8", WebSupport.GSON.toJson(result));
            return;
        }
        WebSupport.error(exchange, 404, "接口不存在", requestId);
    }

    private boolean applyCors(HttpExchange exchange, String requestId) {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin == null) return true;
        exchange.getResponseHeaders().add("Vary", "Origin");
        if (!allowedOrigins.contains(origin)) {
            WebSupport.error(exchange, 403, "Origin 不在白名单", requestId);
            return false;
        }
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", origin);
        exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, DELETE, OPTIONS");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Authorization, Content-Type");
        exchange.getResponseHeaders().set("Access-Control-Max-Age", "600");
        return true;
    }

    private void checkRevision(PlayerData data, JsonObject body) {
        long revision = WebSupport.longValue(body, "revision", -1L);
        if (revision < 0) throw new WebSupport.RequestException(400, "写操作必须提供 revision");
        if (revision != data.getRevision()) throw new WebSupport.RequestException(409, "账号数据已变化，请重新读取");
    }

    private static Map<String, Object> message(String text) {
        Map<String, Object> value = new LinkedHashMap<>(); value.put("message", text); return value;
    }

    private static void require(String actual, String expected) {
        if (!expected.equalsIgnoreCase(actual)) throw new WebSupport.RequestException(405, "仅允许 " + expected + " 请求");
    }

    private static String normalize(String path) {
        if (path == null || path.isEmpty()) return "/";
        while (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
        return path;
    }

    private static String trim(String value) { return value == null ? "" : value.trim(); }

    private static final class HttpThreadFactory implements ThreadFactory {
        private final AtomicInteger sequence = new AtomicInteger();
        @Override public Thread newThread(Runnable task) {
            Thread thread = new Thread(task, "PluxLogin-API-" + sequence.incrementAndGet());
            thread.setDaemon(true); return thread;
        }
    }
}
