package vn.bigcity.http;

import vn.bigcity.RequestError;
import vn.bigcity.auth.AccountService;
import vn.bigcity.auth.GoogleAuth;

import java.util.Map;

/**
 * Đăng nhập và liên kết tài khoản Google.
 *
 * <ul>
 *   <li>GET /api/auth/providers — cho giao diện biết Google đã bật chưa.</li>
 *   <li>GET /api/auth/google/start?mode=login|link — chuyển sang trang chọn tài khoản Google.</li>
 *   <li>GET /api/auth/google/callback — Google trả về; đăng nhập/tạo tài khoản hoặc liên kết.</li>
 *   <li>POST /api/account/google/unlink — hủy liên kết.</li>
 * </ul>
 * Kết quả trả về giao diện qua tham số ?google=&lt;mã&gt; trên đường dẫn #/portal hoặc #/admin.
 */
final class GoogleRoutes {
    private static final String STATE_COOKIE = "bigcity_oauth";
    private static final String STATE_PATH = "/api/auth/google";

    private GoogleRoutes() {}

    static void register(Router router, ApiSupport api, GoogleAuth google) {
        router.get("/api/auth/providers", ex -> ex.json(200, Map.of("google", google.enabled())));

        router.get("/api/auth/google/start", ex -> {
            if (!google.enabled()) {
                ex.redirect("/#/portal?google=disabled");
                return;
            }
            if (!api.accounts.permitAttempt(ex.ip())) {
                ex.redirect("/#/portal?google=busy");
                return;
            }
            boolean link = "link".equals(ex.query("mode"));
            String linkUser = null;
            if (link) {
                linkUser = api.accounts.activeUsername(ex.sessionToken());
                if (linkUser == null) {
                    ex.redirect("/#/portal?google=login_required");
                    return;
                }
            }
            String[] started = google.start(link ? "link" : "login", linkUser);
            // Gắn state với trình duyệt này để chống tấn công đăng nhập giả mạo (login CSRF).
            ex.setCookie(STATE_COOKIE, started[0], STATE_PATH, 600, api.secureCookies());
            ex.redirect(started[1]);
        });

        router.get("/api/auth/google/callback", ex -> {
            String state = ex.query("state");
            String cookieState = ex.cookie(STATE_COOKIE);
            ex.setCookie(STATE_COOKIE, "", STATE_PATH, 0, api.secureCookies());
            if (!ex.query("error").isEmpty()) {
                ex.redirect("/#/portal?google=cancelled");
                return;
            }
            if (state.isEmpty() || !state.equals(cookieState)) {
                ex.redirect("/#/portal?google=expired");
                return;
            }
            GoogleAuth.Identity identity;
            try {
                identity = google.complete(state, ex.query("code"));
            } catch (RequestError failure) {
                ex.redirect("/#/portal?google=" + failure.getMessage());
                return;
            } catch (Exception failure) {
                System.err.println("[google] " + failure.getClass().getSimpleName() + ": " + failure.getMessage());
                ex.redirect("/#/portal?google=failed");
                return;
            }

            if ("link".equals(identity.mode())) {
                String current = api.accounts.activeUsername(ex.sessionToken());
                if (current == null || !current.equals(identity.linkUser())) {
                    ex.redirect("/#/portal?google=login_required");
                    return;
                }
                String back = api.accounts.account(current).role().atLeast(vn.bigcity.auth.Role.SUPPORT)
                        ? "/#/admin/settings" : "/#/portal/profile";
                try {
                    api.accounts.linkGoogle(current, identity.sub(), identity.email());
                } catch (RequestError failure) {
                    ex.redirect(back + "?google=taken");
                    return;
                }
                ex.redirect(back + "?google=linked");
                return;
            }

            String username = api.accounts.usernameForGoogle(identity.sub());
            boolean created = false;
            if (username == null) {
                username = api.accounts.createGoogleAccount(identity.sub(), identity.email(), identity.name());
                created = true;
                System.out.println("[google] tạo tài khoản " + username);
            }
            AccountService.Account account = api.accounts.account(username);
            if (account.locked()) {
                ex.redirect("/#/portal?google=locked");
                return;
            }
            AccountService.Login login = api.accounts.createSession(username, ex.sessionToken());
            ex.setSessionCookie(login.token(), AccountService.SESSION_SECONDS, api.secureCookies());
            String home = account.role().atLeast(vn.bigcity.auth.Role.SUPPORT) ? "admin" : "portal";
            ex.redirect("/#/" + home + "?google=" + (created ? "created" : "welcome"));
        });

        router.post("/api/account/google/unlink", ex -> {
            api.requireOrigin(ex);
            String username = api.user(ex);
            ex.json(200, api.accounts.unlinkGoogle(username).toMap());
        });
    }
}
