package vn.bigcity.http;

import vn.bigcity.RequestError;
import vn.bigcity.auth.AccountService;
import vn.bigcity.resident.ResidentRequests;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/** Nội dung công khai, webhook payOS và API cho máy chủ FiveM. */
final class PublicRoutes {
    private PublicRoutes() {}

    static void register(Router router, ApiSupport api) {
        for (String name : new String[]{"site", "news", "rules"}) {
            router.get("/api/" + name, ex -> ex.send(200, Exchange.JSON, api.content.raw(name)));
        }

        // Trạng thái máy chủ FiveM cho trang /play (số người online, đang mở hay không).
        router.get("/api/server/status", ex -> ex.json(200, api.serverStatus.status()));

        // Webhook payOS: không kiểm tra Origin, xác thực bằng chữ ký checksum.
        router.post("/api/payos/webhook", ex -> {
            api.payments.handleWebhook(ex.body(16_384));
            ex.json(200, Map.of("success", true));
        });

        // Máy chủ FiveM tra cứu người chơi bằng mã định danh. Header: Authorization: Bearer <BIGCITY_GAME_TOKEN>.
        router.get("/api/game/player", ex -> {
            String expected = api.config.gameToken;
            String header = ex.header("Authorization");
            if (expected.isEmpty()) throw new RequestError(503, "Chưa cấu hình BIGCITY_GAME_TOKEN.");
            if (header == null || !MessageDigest.isEqual(("Bearer " + expected).getBytes(StandardCharsets.UTF_8),
                    header.strip().getBytes(StandardCharsets.UTF_8))) {
                throw new RequestError(401, "Sai mã truy cập máy chủ game.");
            }
            String identifier = ex.query("identifier");
            String username = ex.query("username").toLowerCase(java.util.Locale.ROOT);
            AccountService.Account found = null;
            for (String name : api.accounts.usernames()) {
                AccountService.Account account = api.accounts.account(name);
                if ((!identifier.isEmpty() && identifier.equals(account.gameId())) || (!username.isEmpty() && username.equals(name))) {
                    found = account;
                    break;
                }
            }
            if (found == null) {
                ex.json(404, Map.of("found", false, "allowed", false));
                return;
            }
            Properties application = api.requests.application(found.username());
            boolean approved = application != null && "approved".equals(application.getProperty("status"));
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("found", true);
            result.put("username", found.username());
            result.put("role", found.role().key());
            result.put("locked", found.locked());
            result.put("whitelisted", approved);
            result.put("allowed", approved && !found.locked());
            result.put("characterName", approved ? application.getProperty("title") : "");
            result.put("balance", api.requests.balance(found.username()));
            ex.json(200, result);
        });
    }
}
