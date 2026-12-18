package vn.bigcity.http;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import vn.bigcity.RequestError;
import vn.bigcity.auth.Role;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Map;

/** Điểm vào HTTP: định tuyến API, phục vụ tệp tĩnh và chuyển lỗi thành JSON. */
public final class BigCityHttpHandler implements HttpHandler {
    private static final Map<String, String> TYPES = Map.ofEntries(
            Map.entry("html", "text/html; charset=utf-8"), Map.entry("css", "text/css; charset=utf-8"),
            Map.entry("js", "text/javascript; charset=utf-8"), Map.entry("json", Exchange.JSON),
            Map.entry("png", "image/png"), Map.entry("jpg", "image/jpeg"), Map.entry("jpeg", "image/jpeg"),
            Map.entry("webp", "image/webp"), Map.entry("svg", "image/svg+xml"), Map.entry("ico", "image/x-icon"),
            Map.entry("woff2", "font/woff2"), Map.entry("txt", "text/plain; charset=utf-8"));
    private static final String CSP = "default-src 'self'; img-src 'self' https: data:; "
            + "style-src 'self' https://fonts.googleapis.com; font-src 'self' https://fonts.gstatic.com; "
            + "script-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'self'; form-action 'self' https://pay.payos.vn";
    private final Path frontend;
    private final ApiSupport api;
    private final Router router = new Router();

    public BigCityHttpHandler(Path frontend, ApiSupport api) {
        this.frontend = frontend.toAbsolutePath().normalize();
        this.api = api;
        PublicRoutes.register(router, api);
        AccountRoutes.register(router, api);
        GoogleRoutes.register(router, api, api.google);
        ResidentRoutes.register(router, api);
        AdminRoutes.register(router, api);
    }

    @Override
    public void handle(HttpExchange raw) throws IOException {
        try (raw) {
            Exchange exchange = new Exchange(raw, api.config.trustProxy);
            var headers = raw.getResponseHeaders();
            headers.set("X-Content-Type-Options", "nosniff");
            headers.set("Referrer-Policy", "same-origin");
            headers.set("X-Frame-Options", "DENY");
            try {
                String path = exchange.path();
                if (path.startsWith("/api/")) {
                    headers.set("Cache-Control", "no-store");
                    Router.Route route = router.find(exchange);
                    if (route == null) {
                        exchange.error(404, "Không tìm thấy API.");
                    } else {
                        // Lớp bảo vệ chung: mọi API quản trị cần ít nhất quyền Hỗ trợ viên.
                        // Từng route vẫn tự kiểm tra quyền cụ thể (ví dụ chỉ Quản trị viên).
                        if (path.startsWith("/api/admin/") || path.startsWith("/api/staff/")) {
                            api.withRole(exchange, Role.SUPPORT);
                        }
                        route.handle(exchange);
                    }
                } else {
                    staticFile(exchange, path);
                }
            } catch (RequestError ex) {
                exchange.error(ex.status(), ex.getMessage());
            } catch (IllegalArgumentException ex) {
                exchange.error(400, "Yêu cầu không hợp lệ.");
            } catch (IOException | GeneralSecurityException | RuntimeException ex) {
                System.err.println("[error] " + raw.getRequestMethod() + " " + raw.getRequestURI().getPath() + ": "
                        + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                try {
                    exchange.error(500, "Máy chủ đang gặp sự cố. Vui lòng thử lại sau.");
                } catch (IOException | RuntimeException ignored) {
                    // Phản hồi đã được gửi một phần.
                }
            }
        }
    }

    private void staticFile(Exchange exchange, String path) throws IOException {
        if (!exchange.method().equals("GET") && !exchange.method().equals("HEAD")) {
            exchange.raw().getResponseHeaders().set("Allow", "GET, HEAD");
            exchange.error(405, "Phương thức không được hỗ trợ.");
            return;
        }
        // /play là trang vào server, dễ chia sẻ hơn /play.html.
        String name0 = path.equals("/") ? "index.html" : path.equals("/play") ? "play.html" : path.substring(1);
        Path file = frontend.resolve(name0).normalize();
        if (!file.startsWith(frontend) || !Files.isRegularFile(file)) {
            exchange.error(404, "Không tìm thấy trang.");
            return;
        }
        String name = file.getFileName().toString();
        String extension = name.substring(name.lastIndexOf('.') + 1).toLowerCase(java.util.Locale.ROOT);
        var headers = exchange.raw().getResponseHeaders();
        if (extension.equals("html")) {
            headers.set("Content-Security-Policy", CSP);
            headers.set("Cache-Control", "no-cache");
        } else {
            headers.set("Cache-Control", "public, max-age=300");
        }
        byte[] body = exchange.method().equals("HEAD") ? new byte[0] : Files.readAllBytes(file);
        exchange.send(200, TYPES.getOrDefault(extension, "application/octet-stream"), body);
    }
}
