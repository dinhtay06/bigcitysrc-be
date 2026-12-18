package vn.bigcity.http;

import com.sun.net.httpserver.HttpExchange;
import vn.bigcity.RequestError;
import vn.bigcity.json.Json;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Lớp bọc {@link HttpExchange} với các thao tác hay dùng: đọc form, cookie, trả JSON. */
public final class Exchange {
    public static final String JSON = "application/json; charset=utf-8";
    static final String COOKIE = "bigcity_session";
    private final HttpExchange raw;
    private final boolean trustProxy;
    private Map<String, String> query;

    Exchange(HttpExchange raw, boolean trustProxy) {
        this.raw = raw;
        this.trustProxy = trustProxy;
    }

    public HttpExchange raw() { return raw; }

    public String method() { return raw.getRequestMethod(); }

    public String path() { return raw.getRequestURI().getPath(); }

    public String header(String name) { return raw.getRequestHeaders().getFirst(name); }

    public String query(String name) {
        if (query == null) query = parse(raw.getRequestURI().getRawQuery());
        return query.getOrDefault(name, "");
    }

    public String ip() {
        String forwarded = trustProxy ? header("X-Forwarded-For") : null;
        if (forwarded != null && !forwarded.isBlank()) return forwarded.split(",", 2)[0].strip();
        return raw.getRemoteAddress().getAddress().getHostAddress();
    }

    /** Kết nối trực tiếp từ chính máy chủ, không qua reverse proxy. */
    public boolean isLoopback() {
        return !trustProxy && header("X-Forwarded-For") == null && header("X-Real-IP") == null
                && raw.getRemoteAddress().getAddress().isLoopbackAddress();
    }

    public byte[] body(int limit) throws IOException {
        byte[] bytes = raw.getRequestBody().readNBytes(limit + 1);
        if (bytes.length > limit) throw new RequestError(413, "Dữ liệu quá dài.");
        return bytes;
    }

    public Map<String, String> form(int limit) throws IOException {
        String type = header("Content-Type");
        if (type == null || !type.split(";", 2)[0].strip().equalsIgnoreCase("application/x-www-form-urlencoded")) {
            throw new RequestError(415, "Định dạng dữ liệu không hợp lệ.");
        }
        return parse(new String(body(limit), StandardCharsets.UTF_8));
    }

    public String sessionToken() {
        return cookie(COOKIE);
    }

    public String cookie(String name) {
        for (String header : raw.getRequestHeaders().getOrDefault("Cookie", List.of())) {
            for (String field : header.split(";")) {
                String cookie = field.trim();
                if (cookie.startsWith(name + "=")) return cookie.substring(name.length() + 1);
            }
        }
        return "";
    }

    public void setSessionCookie(String token, long maxAge, boolean secure) {
        raw.getResponseHeaders().add("Set-Cookie", COOKIE + "=" + token
                + "; Path=/; HttpOnly; SameSite=Lax; Max-Age=" + maxAge + (secure ? "; Secure" : ""));
    }

    public void setCookie(String name, String value, String path, long maxAge, boolean secure) {
        raw.getResponseHeaders().add("Set-Cookie", name + "=" + value + "; Path=" + path
                + "; HttpOnly; SameSite=Lax; Max-Age=" + maxAge + (secure ? "; Secure" : ""));
    }

    /** Chuyển hướng 302 tới một đường dẫn trong site (bắt đầu bằng /) hoặc URL đầy đủ. */
    public void redirect(String location) throws IOException {
        raw.getResponseHeaders().set("Location", location);
        raw.getResponseHeaders().set("Cache-Control", "no-store");
        raw.sendResponseHeaders(302, -1);
    }

    public void json(int status, Object body) throws IOException {
        send(status, JSON, Json.write(body).getBytes(StandardCharsets.UTF_8));
    }

    public void error(int status, String message) throws IOException {
        json(status, Map.of("error", message));
    }

    public void send(int status, String type, byte[] body) throws IOException {
        raw.getResponseHeaders().set("Content-Type", type);
        raw.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) raw.getResponseBody().write(body);
    }

    private static Map<String, String> parse(String encoded) {
        Map<String, String> values = new HashMap<>();
        if (encoded == null || encoded.isEmpty()) return values;
        for (String field : encoded.split("&")) {
            String[] pair = field.split("=", 2);
            if (pair.length == 2) values.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8),
                    URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
        }
        return values;
    }
}
