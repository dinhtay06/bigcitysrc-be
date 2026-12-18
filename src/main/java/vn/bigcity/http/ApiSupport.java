package vn.bigcity.http;

import vn.bigcity.RequestError;
import vn.bigcity.auth.AccountService;
import vn.bigcity.auth.Role;
import vn.bigcity.config.AppConfig;
import vn.bigcity.content.ContentStore;
import vn.bigcity.payment.PayOSPayments;
import vn.bigcity.resident.ResidentRequests;

import java.io.IOException;
import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Dịch vụ dùng chung và các bước kiểm tra quyền cho mọi nhóm API. */
public final class ApiSupport {
    public final AppConfig config;
    public final AccountService accounts;
    public final ResidentRequests requests;
    public final PayOSPayments payments;
    public final ContentStore content;
    public final vn.bigcity.game.ServerStatus serverStatus;
    public final vn.bigcity.auth.GoogleAuth google;
    private final Set<String> origins = new HashSet<>();

    /** Đường dẫn vẫn dùng được khi tài khoản đang phải đổi mật khẩu tạm. */
    private static final List<String> PASSWORD_CHANGE_PATHS = List.of("/api/account", "/api/account/password");

    public ApiSupport(AppConfig config, AccountService accounts, ResidentRequests requests,
                      PayOSPayments payments, ContentStore content) {
        this.config = config;
        this.accounts = accounts;
        this.requests = requests;
        this.payments = payments;
        this.content = content;
        this.serverStatus = new vn.bigcity.game.ServerStatus(content);
        this.google = new vn.bigcity.auth.GoogleAuth(config);
        origins.add(config.origin);
        // Khi chạy trên máy, chấp nhận cả localhost và 127.0.0.1 để không bị chặn chỉ vì gõ khác địa chỉ.
        URI uri = URI.create(config.origin);
        String host = uri.getHost();
        if ("127.0.0.1".equals(host) || "localhost".equals(host)) {
            String port = uri.getPort() == -1 ? "" : ":" + uri.getPort();
            origins.add(uri.getScheme() + "://127.0.0.1" + port);
            origins.add(uri.getScheme() + "://localhost" + port);
        }
    }

    /** Máy chủ đang chạy ở chế độ cục bộ (BIGCITY_ORIGIN trỏ về 127.0.0.1 hoặc localhost). */
    public boolean localOrigin() {
        String host = URI.create(config.origin).getHost();
        return "127.0.0.1".equals(host) || "localhost".equals(host);
    }

    public boolean secureCookies() {
        return config.origin.startsWith("https://");
    }

    /** Chặn yêu cầu ghi dữ liệu từ trang khác (CSRF). */
    public void requireOrigin(Exchange exchange) {
        String origin = exchange.header("Origin");
        if (origin == null || !origins.contains(origin)) {
            throw new RequestError(403, "Yêu cầu phải đến từ trang BIG CITY (" + config.origin + ").");
        }
    }

    public String user(Exchange exchange) throws IOException {
        String username = accounts.activeUsername(exchange.sessionToken());
        if (username == null || !accounts.exists(username)) throw new RequestError(401, "Vui lòng đăng nhập vào cổng cư dân.");
        AccountService.Account account = accounts.account(username);
        if (account.locked()) {
            accounts.logout(exchange.sessionToken());
            throw new RequestError(403, "Tài khoản đã bị khóa.");
        }
        if (account.mustChangePassword() && !PASSWORD_CHANGE_PATHS.contains(exchange.path())) {
            throw new RequestError(403, "Hãy đổi mật khẩu tạm trước khi tiếp tục.");
        }
        return username;
    }

    public String withRole(Exchange exchange, Role role) throws IOException {
        String username = user(exchange);
        if (!accounts.role(username).atLeast(role)) {
            throw new RequestError(403, role == Role.ADMIN ? "Chỉ quản trị viên mới thực hiện được thao tác này."
                    : "Bạn không có quyền quản trị.");
        }
        return username;
    }
}
