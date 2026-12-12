package vn.bigcity.http;

import vn.bigcity.resident.ResidentRequests;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/** Nghiệp vụ của người chơi: hồ sơ nhập vai, ticket hỗ trợ, nạp tiền. */
final class ResidentRoutes {
    private ResidentRoutes() {}

    static void register(Router router, ApiSupport api) {
        router.get("/api/resident/dashboard", ex -> ex.json(200, dashboard(api, api.user(ex))));
        router.post("/api/resident/notifications/seen", ex -> {
            api.requireOrigin(ex);
            api.accounts.markNotificationsSeen(api.user(ex));
            ex.json(200, Map.of("ok", true));
        });

        router.get("/api/resident/application", ex -> {
            String username = api.user(ex);
            ex.json(200, views(api.requests.listRequests(username, "application"), false));
        });
        router.post("/api/resident/application", ex -> {
            api.requireOrigin(ex);
            String username = api.user(ex);
            ex.json(201, ResidentRequests.view(api.requests.submitApplication(ex.form(24_576), username), false));
        });

        router.get("/api/resident/support", ex -> {
            String username = api.user(ex);
            ex.json(200, views(api.requests.listRequests(username, "support"), false));
        });
        router.post("/api/resident/support", ex -> {
            api.requireOrigin(ex);
            String username = api.user(ex);
            ex.json(201, ResidentRequests.view(api.requests.openTicket(ex.form(24_576), username), false));
        });
        router.post("/api/resident/support/reply", ex -> {
            api.requireOrigin(ex);
            String username = api.user(ex);
            ex.json(200, ResidentRequests.view(api.requests.replyTicket(ex.form(24_576), username, false), false));
        });

        router.get("/api/resident/deposits", ex -> {
            String username = api.user(ex);
            String sync = ex.query("sync");
            if (sync.matches("payos-[0-9]{13}")) {
                Properties deposit = api.requests.read(sync);
                if (deposit != null && username.equals(deposit.getProperty("username"))) api.payments.syncOne(sync);
            }
            List<Properties> records = api.requests.listRequests(username, "deposit");
            Map<String, Object> wallet = new LinkedHashMap<>();
            wallet.put("enabled", api.payments.enabled());
            wallet.put("balance", records.stream().mapToLong(ResidentRequests::credited).sum());
            wallet.put("min", ResidentRequests.MIN_DEPOSIT);
            wallet.put("max", ResidentRequests.MAX_DEPOSIT);
            wallet.put("items", views(records, false));
            ex.json(200, wallet);
        });
        router.post("/api/resident/deposits", ex -> {
            api.requireOrigin(ex);
            String username = api.user(ex);
            Properties deposit = api.requests.createDeposit(ex.form(1024), username, api.payments.enabled());
            api.payments.syncOne(deposit.getProperty("id"));
            ex.json(201, ResidentRequests.view(api.requests.read(deposit.getProperty("id")), false));
        });
        router.post("/api/resident/deposits/cancel", ex -> {
            api.requireOrigin(ex);
            String username = api.user(ex);
            Properties deposit = api.requests.requestDepositCancellation(ex.form(1024), username, api.payments.enabled());
            api.payments.syncOne(deposit.getProperty("id"));
            ex.json(200, ResidentRequests.view(api.requests.read(deposit.getProperty("id")), false));
        });
    }

    /** Tổng hợp cho trang Tổng quan của cư dân, lấy từ dữ liệu thật trong runtime và data. */
    static Map<String, Object> dashboard(ApiSupport api, String username) throws java.io.IOException {
        Map<String, Object> result = new LinkedHashMap<>();
        var account = api.accounts.account(username);
        result.put("account", account.toMap());

        Properties application = api.requests.application(username);
        result.put("application", application == null ? null : ResidentRequests.view(application, false));

        List<Properties> deposits = api.requests.listRequests(username, "deposit");
        Map<String, Object> wallet = new LinkedHashMap<>();
        wallet.put("enabled", api.payments.enabled());
        wallet.put("balance", deposits.stream().mapToLong(ResidentRequests::credited).sum());
        wallet.put("count", deposits.size());
        wallet.put("recent", views(deposits.stream().limit(3).toList(), false));
        result.put("wallet", wallet);

        List<Map<String, Object>> tickets = views(api.requests.listRequests(username, "support"), false);
        result.put("tickets", Map.of(
                "open", tickets.stream().filter(t -> "pending".equals(t.get("status")) || "answered".equals(t.get("status"))).count(),
                "total", tickets.size(),
                "recent", tickets.stream().limit(3).map(ResidentRoutes::ticketSummary).toList()));

        result.put("notifications", notifications(application, deposits, tickets, account.notificationsSeenAt()));

        List<Map<String, String>> news = api.content.news();
        result.put("news", news.subList(0, Math.min(3, news.size())));
        Map<String, Object> site = api.content.site();
        Map<String, Object> links = new LinkedHashMap<>();
        for (String key : List.of("status", "launcherUrl", "discordUrl", "serverAddress", "joinUrl")) links.put(key, site.getOrDefault(key, ""));
        result.put("site", links);
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> ticketSummary(Map<String, Object> ticket) {
        Map<String, Object> summary = new LinkedHashMap<>();
        for (String key : List.of("id", "title", "status", "category", "createdAt", "updatedAt")) summary.put(key, ticket.get(key));
        List<Map<String, String>> messages = (List<Map<String, String>>) ticket.get("messages");
        Map<String, String> last = messages.isEmpty() ? Map.of() : messages.get(messages.size() - 1);
        summary.put("lastRole", last.getOrDefault("role", ""));
        String body = last.getOrDefault("body", "");
        summary.put("lastMessage", body.length() > 140 ? body.substring(0, 140) + "…" : body);
        summary.put("lastAt", last.getOrDefault("at", ""));
        return summary;
    }

    /** Thông báo suy ra từ dữ liệu: kết quả duyệt hồ sơ, phản hồi ticket, kết quả nạp tiền. */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> notifications(Properties application, List<Properties> deposits,
                                                           List<Map<String, Object>> tickets, String seenAt) {
        List<Map<String, Object>> items = new java.util.ArrayList<>();
        if (application != null && !application.getProperty("reviewedAt", "").isEmpty()) {
            String status = application.getProperty("status");
            if ("approved".equals(status)) items.add(note("application", "Hồ sơ nhập vai đã được duyệt",
                    "Nhân vật " + application.getProperty("title") + " đã được chấp nhận vào thành phố.", application.getProperty("reviewedAt"), "application", "ok"));
            if ("rejected".equals(status)) items.add(note("application", "Hồ sơ cần bổ sung",
                    application.getProperty("reply", "Xem phản hồi của ban quản trị."), application.getProperty("reviewedAt"), "application", "warn"));
        }
        for (Map<String, Object> ticket : tickets) {
            List<Map<String, String>> messages = (List<Map<String, String>>) ticket.get("messages");
            for (Map<String, String> message : messages) {
                if (!"staff".equals(message.get("role"))) continue;
                items.add(note("support", "Ban quản trị trả lời: " + ticket.get("title"), message.get("body"), message.get("at"), "support", "info"));
            }
        }
        for (Properties deposit : deposits) {
            String status = deposit.getProperty("status");
            String at = deposit.getProperty("reviewedAt", "");
            if (at.isEmpty()) continue;
            String amount = String.format(java.util.Locale.ROOT, "%,d", Long.parseLong(deposit.getProperty("amount", "0"))).replace(',', '.');
            switch (status) {
                case "approved" -> items.add(note("deposit", "Nạp tiền thành công",
                        "Đơn " + deposit.getProperty("reference") + " đã cộng " + String.format(java.util.Locale.ROOT, "%,d", ResidentRequests.credited(deposit)).replace(',', '.') + " đ.", at, "wallet", "ok"));
                case "payment_review" -> items.add(note("deposit", "Giao dịch cần đối soát",
                        "Đơn " + deposit.getProperty("reference") + " (" + amount + " đ) đang được ban quản trị kiểm tra.", at, "wallet", "warn"));
                case "failed", "rejected" -> items.add(note("deposit", "Nạp tiền không thành công",
                        "Đơn " + deposit.getProperty("reference") + " (" + amount + " đ). " + deposit.getProperty("reply", ""), at, "wallet", "bad"));
                default -> { }
            }
        }
        items.sort((a, b) -> String.valueOf(b.get("at")).compareTo(String.valueOf(a.get("at"))));
        for (Map<String, Object> item : items) item.put("unread", seenAt.isEmpty() || String.valueOf(item.get("at")).compareTo(seenAt) > 0);
        return items.subList(0, Math.min(8, items.size()));
    }

    private static Map<String, Object> note(String type, String title, String body, String at, String route, String tone) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", type);
        item.put("title", title);
        item.put("body", body.length() > 180 ? body.substring(0, 180) + "…" : body);
        item.put("at", at);
        item.put("route", route);
        item.put("tone", tone);
        return item;
    }

    static List<Map<String, Object>> views(List<Properties> records, boolean staff) {
        return records.stream().map(record -> ResidentRequests.view(record, staff)).toList();
    }
}
