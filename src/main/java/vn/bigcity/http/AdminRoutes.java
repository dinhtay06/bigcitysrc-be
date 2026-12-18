package vn.bigcity.http;

import vn.bigcity.RequestError;
import vn.bigcity.auth.AccountService;
import vn.bigcity.auth.Role;
import vn.bigcity.resident.ResidentRequests;
import vn.bigcity.validation.Forms;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * Trang quản trị. SUPPORT: xem tài khoản, duyệt hồ sơ, trả lời ticket, xem giao dịch.
 * ADMIN: thêm quyền, khóa tài khoản, đặt lại mật khẩu, đối soát giao dịch và sửa bản tin.
 */
final class AdminRoutes {
    private AdminRoutes() {}

    static void register(Router router, ApiSupport api) {
        router.get("/api/admin/stats", ex -> {
            api.withRole(ex, Role.SUPPORT);
            List<Properties> all = api.requests.listRequests(null, null);
            long players = 0;
            long staff = 0;
            for (String username : api.accounts.usernames()) {
                if (api.accounts.role(username).atLeast(Role.SUPPORT)) staff++;
                else players++;
            }
            List<Properties> deposits = all.stream().filter(r -> "deposit".equals(r.getProperty("kind"))).toList();
            Map<String, Object> stats = new LinkedHashMap<>();
            stats.put("accounts", players + staff);
            stats.put("players", players);
            stats.put("staff", staff);
            stats.put("pendingApplications", count(all, "application", "pending"));
            stats.put("pendingTickets", count(all, "support", "pending"));
            stats.put("openTickets", count(all, "support", "pending"));
            stats.put("deposits", deposits.size());
            stats.put("approvedDeposits", deposits.stream().filter(r -> "approved".equals(r.getProperty("status"))).count());
            stats.put("pendingDeposits", count(all, "deposit", "pending"));
            stats.put("paymentReview", count(all, "deposit", "payment_review"));
            stats.put("depositTotal", deposits.stream().mapToLong(ResidentRequests::credited).sum());
            stats.put("paymentsEnabled", api.payments.enabled());
            // Năm việc mới nhất đang chờ nhân sự xử lý.
            stats.put("latestApplications", latest(all, "application", "pending"));
            stats.put("latestTickets", latest(all, "support", "pending"));
            ex.json(200, stats);
        });

        // Cấu hình: trạng thái máy chủ (chỉ đọc, đặt bằng biến môi trường) và nội dung site.json.
        router.get("/api/admin/config", ex -> {
            api.withRole(ex, Role.ADMIN);
            Map<String, Object> server = new LinkedHashMap<>();
            server.put("origin", api.config.origin);
            server.put("superAdmins", api.config.superAdmins);
            server.put("trustProxy", api.config.trustProxy);
            server.put("paymentsEnabled", api.payments.enabled());
            server.put("gameApiEnabled", !api.config.gameToken.isEmpty());
            server.put("secureCookies", api.secureCookies());
            ex.json(200, Map.of("server", server, "site", api.content.site()));
        });
        router.post("/api/admin/config", ex -> {
            api.requireOrigin(ex);
            String actor = api.withRole(ex, Role.ADMIN);
            Map<String, Object> site = api.content.saveSite(ex.form(16_384));
            System.out.println("[admin] " + actor + " site config");
            ex.json(200, site);
        });

        // Danh sách yêu cầu có lọc: kind, status, q (tên tài khoản / tiêu đề / mã đơn).
        router.get("/api/staff/requests", ex -> {
            api.withRole(ex, Role.SUPPORT);
            String kind = ex.query("kind");
            String status = ex.query("status");
            String q = ex.query("q").strip().toLowerCase(Locale.ROOT);
            List<Map<String, Object>> items = new ArrayList<>();
            for (Properties record : api.requests.listRequests(null, kind.isEmpty() ? null : kind)) {
                Map<String, Object> view = ResidentRequests.view(record, true);
                if (!status.isEmpty() && !status.equals(view.get("status"))) continue;
                if (!q.isEmpty() && !(record.getProperty("username", "") + " " + record.getProperty("title", "") + " "
                        + record.getProperty("reference", "")).toLowerCase(Locale.ROOT).contains(q)) continue;
                items.add(view);
                if (items.size() >= 200) break;
            }
            ex.json(200, items);
        });
        router.post("/api/staff/requests", ex -> {
            api.requireOrigin(ex);
            String reviewer = api.withRole(ex, Role.SUPPORT);
            Map<String, String> form = ex.form(24_576);
            Properties record = api.requests.read(form.getOrDefault("id", ""));
            if (record == null) throw new RequestError(404, "Không tìm thấy yêu cầu.");
            Properties saved = switch (record.getProperty("kind", "")) {
                case "application" -> api.requests.reviewApplication(form, reviewer);
                case "support" -> {
                    // Tương thích biểu mẫu cũ: status=answered + reply.
                    if (!form.containsKey("message")) form.put("message", form.getOrDefault("reply", ""));
                    yield api.requests.replyTicket(form, reviewer, true);
                }
                case "deposit" -> {
                    api.withRole(ex, Role.ADMIN);
                    yield "payment_review".equals(record.getProperty("status"))
                            ? api.requests.resolvePaymentReview(form, reviewer)
                            : api.requests.reviewManualDeposit(form, reviewer);
                }
                default -> throw new RequestError(400, "Loại yêu cầu không hợp lệ.");
            };
            ex.json(200, ResidentRequests.view(saved, true));
        });
        router.post("/api/staff/sync", ex -> {
            api.requireOrigin(ex);
            api.withRole(ex, Role.ADMIN);
            String id = ex.form(512).getOrDefault("id", "");
            if (!id.matches("payos-[0-9]{13}")) throw new RequestError(400, "Mã đơn không hợp lệ.");
            api.payments.syncOne(id);
            Properties record = api.requests.read(id);
            if (record == null) throw new RequestError(404, "Không tìm thấy giao dịch.");
            ex.json(200, ResidentRequests.view(record, true));
        });

        router.get("/api/admin/accounts", ex -> {
            api.withRole(ex, Role.SUPPORT);
            String q = ex.query("q").strip().toLowerCase(Locale.ROOT);
            String role = ex.query("role");
            List<Properties> all = api.requests.listRequests(null, null);
            List<Map<String, Object>> items = new ArrayList<>();
            for (String username : api.accounts.usernames()) {
                AccountService.Account account = api.accounts.account(username);
                if (!role.isEmpty() && !role.equals(account.role().key()) && !(role.equals("locked") && account.locked())) continue;
                if (!q.isEmpty() && !(username + " " + account.displayName() + " " + account.email() + " "
                        + account.discord() + " " + account.gameId()).toLowerCase(Locale.ROOT).contains(q)) continue;
                Map<String, Object> item = new LinkedHashMap<>(account.toMap());
                long balance = 0;
                String application = "";
                for (Properties record : all) {
                    if (!username.equals(record.getProperty("username"))) continue;
                    if ("deposit".equals(record.getProperty("kind"))) balance += ResidentRequests.credited(record);
                    if ("application".equals(record.getProperty("kind"))) application = record.getProperty("status");
                }
                item.put("balance", balance);
                item.put("applicationStatus", application);
                items.add(item);
                if (items.size() >= 300) break;
            }
            ex.json(200, items);
        });
        router.post("/api/admin/accounts", ex -> {
            api.requireOrigin(ex);
            String actor = api.withRole(ex, Role.ADMIN);
            Map<String, String> form = ex.form(4096);
            String username = form.getOrDefault("username", "");
            String action = Forms.choice(form, "action", "Thao tác", List.of("role", "lock", "unlock", "reset", "remove_avatar"));
            Map<String, Object> result = new LinkedHashMap<>();
            switch (action) {
                case "role" -> result.putAll(api.accounts.setRole(actor, username, form.getOrDefault("role", "")).toMap());
                case "lock" -> result.putAll(api.accounts.setLocked(actor, username, true,
                        Forms.text(form, "reason", "Lý do khóa", 3, 200)).toMap());
                case "unlock" -> result.putAll(api.accounts.setLocked(actor, username, false, "").toMap());
                case "remove_avatar" -> result.putAll(api.accounts.removeAvatar(username).toMap());
                default -> {
                    String temporary = api.accounts.resetPassword(actor, username);
                    result.putAll(api.accounts.account(username).toMap());
                    result.put("temporaryPassword", temporary);
                }
            }
            System.out.println("[admin] " + actor + " " + action + " " + username);
            ex.json(200, result);
        });

        router.post("/api/admin/news", ex -> {
            api.requireOrigin(ex);
            String actor = api.withRole(ex, Role.ADMIN);
            Map<String, String> form = ex.form(32_768);
            String action = Forms.choice(form, "action", "Thao tác", List.of("save", "delete"));
            List<Map<String, String>> news = action.equals("save") ? api.content.saveArticle(form) : api.content.deleteArticle(form);
            System.out.println("[admin] " + actor + " news " + action);
            ex.json(200, news);
        });
    }

    private static List<Map<String, Object>> latest(List<Properties> records, String kind, String status) {
        return records.stream().filter(r -> kind.equals(r.getProperty("kind")))
                .map(r -> ResidentRequests.view(r, true)).filter(view -> status.equals(view.get("status")))
                .limit(5).map(view -> {
                    Map<String, Object> item = new LinkedHashMap<>();
                    for (String key : List.of("id", "kind", "username", "title", "status", "createdAt", "updatedAt")) {
                        item.put(key, view.get(key));
                    }
                    return item;
                }).toList();
    }

    private static long count(List<Properties> records, String kind, String status) throws IOException {
        return records.stream().filter(r -> kind.equals(r.getProperty("kind")))
                .map(r -> ResidentRequests.view(r, true).get("status")).filter(status::equals).count();
    }
}
