package vn.bigcity.http;

import vn.bigcity.RequestError;
import vn.bigcity.auth.AccountService;
import vn.bigcity.resident.ResidentRequests;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/** Đăng ký, đăng nhập, phiên, hồ sơ cá nhân và đổi mật khẩu. */
final class AccountRoutes {
    private AccountRoutes() {}

    static void register(Router router, ApiSupport api) {
        router.get("/api/session", ex -> {
            String username = api.accounts.activeUsername(ex.sessionToken());
            if (username == null || !api.accounts.exists(username)) {
                ex.json(200, Map.of());
                return;
            }
            AccountService.Account account = api.accounts.account(username);
            if (account.locked()) {
                api.accounts.logout(ex.sessionToken());
                ex.json(200, Map.of());
                return;
            }
            ex.json(200, account.toMap());
        });
        router.post("/api/register", ex -> authenticate(ex, api, true));
        router.post("/api/login", ex -> authenticate(ex, api, false));
        router.post("/api/logout", ex -> {
            api.requireOrigin(ex);
            api.accounts.logout(ex.sessionToken());
            ex.setSessionCookie("", 0, api.secureCookies());
            ex.json(200, Map.of());
        });

        // Tổng quan tài khoản cho trang cá nhân.
        router.get("/api/account", ex -> {
            String username = api.user(ex);
            ex.json(200, overview(api, username));
        });
        router.post("/api/account/profile", ex -> {
            api.requireOrigin(ex);
            String username = api.user(ex);
            api.accounts.updateProfile(username, ex.form(4096));
            ex.json(200, overview(api, username));
        });
        // Ảnh đại diện: trình duyệt đã cắt vuông và nén, gửi nguyên byte ảnh trong body.
        router.post("/api/account/avatar", ex -> {
            api.requireOrigin(ex);
            String username = api.user(ex);
            ex.json(200, api.accounts.setAvatar(username, ex.body(AccountService.AVATAR_MAX_BYTES)).toMap());
        });
        router.post("/api/account/avatar/remove", ex -> {
            api.requireOrigin(ex);
            String username = api.user(ex);
            ex.json(200, api.accounts.removeAvatar(username).toMap());
        });
        // Xem ảnh: /api/avatar?u=<tên>&v=<phiên bản>. Phiên bản đổi mỗi lần tải ảnh mới nên cho phép cache lâu.
        router.get("/api/avatar", ex -> {
            AccountService.Avatar avatar = api.accounts.avatar(ex.query("u").toLowerCase(java.util.Locale.ROOT));
            if (avatar == null) throw new vn.bigcity.RequestError(404, "Chưa có ảnh đại diện.");
            ex.raw().getResponseHeaders().set("Cache-Control", "public, max-age=31536000, immutable");
            ex.raw().getResponseHeaders().set("Content-Security-Policy", "default-src 'none'; sandbox");
            ex.send(200, avatar.type(), avatar.bytes());
        });
        router.post("/api/account/password", ex -> {
            api.requireOrigin(ex);
            String username = api.user(ex);
            if (!api.accounts.permitAttempt(ex.ip())) throw new RequestError(429, "Quá nhiều lượt thử. Vui lòng đợi một phút.");
            api.accounts.changePassword(username, ex.form(4096), ex.sessionToken());
            ex.json(200, Map.of("ok", true, "message", "Đã đổi mật khẩu. Các phiên đăng nhập khác đã được đăng xuất."));
        });
    }

    static Map<String, Object> overview(ApiSupport api, String username) throws IOException {
        Map<String, Object> result = new LinkedHashMap<>(api.accounts.account(username).toMap());
        result.put("balance", api.requests.balance(username));
        Properties application = api.requests.application(username);
        result.put("applicationStatus", application == null ? "" : application.getProperty("status"));
        result.put("characterName", application == null ? "" : application.getProperty("title"));
        long openTickets = api.requests.listRequests(username, "support").stream()
                .map(record -> ResidentRequests.view(record, false).get("status"))
                .filter(status -> "pending".equals(status) || "answered".equals(status)).count();
        result.put("openTickets", openTickets);
        result.put("paymentsEnabled", api.payments.enabled());
        return result;
    }

    private static void authenticate(Exchange ex, ApiSupport api, boolean register) throws IOException,
            java.security.GeneralSecurityException {
        api.requireOrigin(ex);
        if (!api.accounts.permitAttempt(ex.ip())) {
            ex.error(429, "Quá nhiều lượt thử. Vui lòng đợi một phút.");
            return;
        }
        AccountService.Login login = api.accounts.authenticate(ex.form(4096), register, ex.sessionToken(), ex.isLoopback() && api.localOrigin());
        ex.setSessionCookie(login.token(), AccountService.SESSION_SECONDS, api.secureCookies());
        ex.json(register ? 201 : 200, api.accounts.account(login.username()).toMap());
    }
}
