package com.plux.login.web;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.plux.login.storage.AsyncDatabaseExecutor;
import com.sun.net.httpserver.HttpExchange;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Shared HTTP parsing, response and rate-limiting primitives. */
public final class WebSupport {
    public static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final int MAX_BODY_BYTES = 16 * 1024;

    private WebSupport() { }

    public static Map<String, Object> player(com.plux.login.PlayerData data, boolean mask) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("uuid", data.getUuid().toString());
        value.put("username", data.getUsername());
        String email = data.getEmail();
        String qq = data.getQq();
        value.put("email", mask ? com.plux.login.auth.AdminService.maskEmail(email) : email);
        value.put("qq", mask ? com.plux.login.auth.AdminService.maskQQ(qq) : qq);
        value.put("emailBound", email != null && !email.isEmpty());
        value.put("qqBound", qq != null && !qq.isEmpty());
        value.put("totpEnabled", data.is2FAEnabled());
        value.put("lastLogin", data.getLastLogin());
        value.put("registerTime", data.getRegisterTime());
        value.put("revision", data.getRevision());
        value.put("credentialVersion", data.getCredentialVersion());
        return value;
    }

    public static Map<String, List<String>> query(String raw) throws IOException {
        if (raw == null || raw.isEmpty()) return Collections.emptyMap();
        Map<String, List<String>> values = new LinkedHashMap<>();
        for (String pair : raw.split("&")) {
            if (pair.isEmpty()) continue;
            int separator = pair.indexOf('=');
            String key = decode(separator < 0 ? pair : pair.substring(0, separator));
            String value = decode(separator < 0 ? "" : pair.substring(separator + 1));
            List<String> list = values.get(key);
            if (list == null) { list = new ArrayList<>(); values.put(key, list); }
            if (list.size() < 8) list.add(value);
        }
        return values;
    }

    public static String parameter(Map<String, List<String>> query, String name, String fallback) {
        List<String> values = query.get(name);
        return values == null || values.isEmpty() ? fallback : values.get(0);
    }

    public static int intParameter(Map<String, List<String>> query, String name, int fallback,
                                   int minimum, int maximum) {
        String raw = parameter(query, name, null);
        if (raw == null || raw.isEmpty()) return fallback;
        try {
            long parsed = Long.parseLong(raw);
            if (parsed < minimum || parsed > maximum) throw new IllegalArgumentException(name + " 超出范围");
            return (int) parsed;
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException(name + " 必须是整数");
        }
    }

    public static JsonObject body(HttpExchange exchange) throws IOException {
        String length = exchange.getRequestHeaders().getFirst("Content-Length");
        if (length != null) {
            try {
                if (Long.parseLong(length) > MAX_BODY_BYTES) throw new RequestException(413, "请求体过大");
            } catch (NumberFormatException error) {
                throw new RequestException(400, "无效 Content-Length");
            }
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (InputStream input = exchange.getRequestBody()) {
            byte[] buffer = new byte[2048];
            int read;
            while ((read = input.read(buffer)) != -1) {
                if (bytes.size() + read > MAX_BODY_BYTES) throw new RequestException(413, "请求体过大");
                bytes.write(buffer, 0, read);
            }
        }
        if (bytes.size() == 0) return new JsonObject();
        try {
            com.google.gson.JsonElement parsed = new JsonParser().parse(
                    new String(bytes.toByteArray(), StandardCharsets.UTF_8));
            if (!parsed.isJsonObject()) throw new RequestException(400, "JSON 顶层必须是对象");
            return parsed.getAsJsonObject();
        } catch (com.google.gson.JsonSyntaxException error) {
            throw new RequestException(400, "无效 JSON");
        }
    }

    public static String text(JsonObject object, String name, String fallback) {
        if (!object.has(name) || object.get(name).isJsonNull()) return fallback;
        if (!object.get(name).isJsonPrimitive()) throw new RequestException(400, name + " 必须是字符串");
        return object.get(name).getAsString();
    }

    public static boolean bool(JsonObject object, String name, boolean fallback) {
        if (!object.has(name) || object.get(name).isJsonNull()) return fallback;
        if (!object.get(name).isJsonPrimitive()) throw new RequestException(400, name + " 必须是布尔值");
        try { return object.get(name).getAsBoolean(); }
        catch (RuntimeException error) { throw new RequestException(400, name + " 必须是布尔值"); }
    }

    public static long longValue(JsonObject object, String name, long fallback) {
        if (!object.has(name) || object.get(name).isJsonNull()) return fallback;
        try {
            if (!object.get(name).isJsonPrimitive()) throw new NumberFormatException();
            return object.get(name).getAsLong();
        } catch (RuntimeException error) {
            throw new RequestException(400, name + " 必须是整数");
        }
    }

    public static com.plux.login.importer.authme.SourceConfig authMeSource(JsonObject object) {
        String type = text(object, "type", "").trim().toLowerCase(java.util.Locale.ROOT);
        String table = text(object, "table", "authme").trim();
        if ("sqlite".equals(type)) {
            // 同时兼容 path 与旧文档中的 sqlitePath 字段。
            String path = text(object, "path", text(object, "sqlitePath", "")).trim();
            if (path.isEmpty() || path.length() > 4096) throw new RequestException(400, "SQLite path 必填且最长 4096 字符");
            return com.plux.login.importer.authme.SourceConfig.sqlite(path, table);
        }
        if ("mysql".equals(type)) {
            String host = text(object, "host", "").trim();
            String database = text(object, "database", "").trim();
            String username = text(object, "username", "");
            String password = text(object, "password", "");
            long port = longValue(object, "port", 3306L);
            if (host.isEmpty() || host.length() > 255 || database.isEmpty() || database.length() > 128
                    || username.length() > 128 || password.length() > 512)
                throw new RequestException(400, "MySQL 来源参数缺失或过长");
            if (port < 1 || port > 65535) throw new RequestException(400, "MySQL port 超出范围");
            return com.plux.login.importer.authme.SourceConfig.mysql(host, (int) port,
                    database, username, password, table);
        }
        throw new RequestException(400, "type 仅支持 sqlite 或 mysql");
    }

    public static void success(HttpExchange exchange, int status, Object data) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("success", true);
        envelope.put("data", data);
        send(exchange, status, "application/json; charset=utf-8", GSON.toJson(envelope));
    }

    public static void error(HttpExchange exchange, int status, String message, String requestId) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("message", message == null || message.isEmpty() ? "请求失败" : message);
        if (requestId != null) detail.put("requestId", requestId);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("success", false);
        envelope.put("error", detail);
        send(exchange, status, "application/json; charset=utf-8", GSON.toJson(envelope));
    }

    public static void send(HttpExchange exchange, int status, String contentType, String body) {
        if (exchange == null) return;
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        try {
            securityHeaders(exchange);
            if (contentType != null) exchange.getResponseHeaders().set("Content-Type", contentType);
            exchange.sendResponseHeaders(status, status == 204 || status == 304 ? -1 : bytes.length);
            if (status == 204 || status == 304) return;
            try (OutputStream output = exchange.getResponseBody()) { output.write(bytes); }
        } catch (IOException ignored) {
        } finally { exchange.close(); }
    }

    public static void securityHeaders(HttpExchange exchange) {
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("X-Frame-Options", "DENY");
        exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("Content-Security-Policy",
                "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; "
                        + "connect-src 'self'; font-src 'self'; object-src 'none'; base-uri 'none'; "
                        + "form-action 'self'; frame-ancestors 'none'");
    }

    public static String requestId() { return UUID.randomUUID().toString(); }

    public static String client(HttpExchange exchange) {
        InetSocketAddress remote = exchange.getRemoteAddress();
        return remote == null || remote.getAddress() == null ? "unknown" : remote.getAddress().getHostAddress();
    }

    public static boolean constantTimeEquals(String expected, String actual) {
        return expected != null && actual != null && MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
    }

    public static String randomToken(int bytes) {
        byte[] value = new byte[Math.max(16, bytes)];
        com.plux.login.Utils.getSecureRandom().nextBytes(value);
        StringBuilder result = new StringBuilder(value.length * 2);
        for (byte item : value) result.append(String.format("%02x", item & 0xff));
        return result.toString();
    }

    public static <T> T await(CompletableFuture<T> future) throws Exception {
        try { return future.get(15, TimeUnit.SECONDS); }
        catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof AsyncDatabaseExecutor.BusyException)
                throw new RequestException(503, "服务繁忙，请稍后重试");
            if (cause instanceof IllegalArgumentException)
                throw new RequestException(400, cause.getMessage());
            if (cause instanceof Exception) throw (Exception) cause;
            throw error;
        } catch (TimeoutException error) {
            future.cancel(true);
            throw new RequestException(504, "后端操作超时");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new RequestException(503, "请求已中断");
        } catch (java.util.concurrent.CancellationException error) {
            throw new RequestException(503, "请求已取消");
        } catch (CompletionException error) {
            throw new RequestException(503, "异步服务不可用");
        }
    }

    public static void failure(HttpExchange exchange, Throwable error, String requestId) {
        Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
        if (cause instanceof RequestException) {
            RequestException request = (RequestException) cause;
            error(exchange, request.status, request.getMessage(), requestId);
        } else if (cause instanceof IllegalArgumentException) {
            // 参数/令牌/预检状态等业务校验失败返回 400，而不是笼统的 500。
            error(exchange, 400, cause.getMessage() == null ? "请求参数无效" : cause.getMessage(), requestId);
        } else if (cause instanceof IllegalStateException) {
            // 例如已有导入任务运行中的状态冲突。
            error(exchange, 409, cause.getMessage() == null ? "当前状态不允许该操作" : cause.getMessage(), requestId);
        } else if (cause instanceof AsyncDatabaseExecutor.BusyException) {
            error(exchange, 503, "服务繁忙，请稍后重试", requestId);
        } else {
            error(exchange, 500, "服务器内部错误", requestId);
        }
    }

    private static String decode(String value) throws IOException {
        try { return URLDecoder.decode(value, "UTF-8"); }
        catch (IllegalArgumentException error) { throw new RequestException(400, "无效 URL 编码"); }
    }

    public static final class RequestException extends RuntimeException {
        private final int status;
        public RequestException(int status, String message) { super(message); this.status = status; }
        public int getStatus() { return status; }
    }

    /** Fixed-window limiter with bounded key retention. */
    public static final class RateLimiter {
        private final int limit;
        private final long windowMillis;
        private final Map<String, Window> windows = new LinkedHashMap<>();
        private long lastCleanup;

        public RateLimiter(int limit, long windowMillis) {
            this.limit = Math.max(1, limit);
            this.windowMillis = Math.max(1000L, windowMillis);
        }

        public synchronized boolean allow(String key) {
            long now = System.currentTimeMillis();
            if (now - lastCleanup > windowMillis || windows.size() > 4096) cleanup(now);
            Window window = windows.get(key);
            if (window == null || now - window.started >= windowMillis) {
                window = new Window(now);
                windows.put(key, window);
            }
            window.count++;
            return window.count <= limit;
        }

        private void cleanup(long now) {
            java.util.Iterator<Map.Entry<String, Window>> iterator = windows.entrySet().iterator();
            while (iterator.hasNext()) {
                if (now - iterator.next().getValue().started >= windowMillis) iterator.remove();
            }
            while (windows.size() > 4096) {
                java.util.Iterator<Map.Entry<String, Window>> oldest = windows.entrySet().iterator();
                if (!oldest.hasNext()) break;
                oldest.next();
                oldest.remove();
            }
            lastCleanup = now;
        }

        private static final class Window {
            private final long started; private int count;
            private Window(long started) { this.started = started; }
        }
    }
}
