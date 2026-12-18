package vn.bigcity;

import com.sun.net.httpserver.HttpServer;
import vn.bigcity.auth.AccountService;
import vn.bigcity.config.AppConfig;
import vn.bigcity.content.ContentStore;
import vn.bigcity.http.ApiSupport;
import vn.bigcity.http.BigCityHttpHandler;
import vn.bigcity.payment.PayOSPayments;
import vn.bigcity.resident.ResidentRequests;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class BigCityServer {
    private BigCityServer() {}

    public static void main(String[] args) throws IOException {
        AppConfig config = new AppConfig(args);
        AccountService accounts = new AccountService(config.runtime, config.superAdmins);
        ResidentRequests requests = new ResidentRequests(config.runtime);
        PayOSPayments payments = PayOSPayments.fromConfig(config, requests);
        ContentStore content = new ContentStore(config.data);
        ApiSupport api = new ApiSupport(config, accounts, requests, payments, content);

        HttpServer server = HttpServer.create(new InetSocketAddress(config.bind, config.port), 0);
        server.createContext("/", new BigCityHttpHandler(config.frontend, api));
        server.setExecutor(Executors.newFixedThreadPool(16));
        server.start();
        if (payments.enabled()) {
            Executors.newSingleThreadScheduledExecutor().scheduleWithFixedDelay(payments::syncDeposits, 0, 10, TimeUnit.SECONDS);
        }

        System.out.println("BIG CITY: " + config.origin + " (lắng nghe " + config.bind + ":" + config.port + ")");
        System.out.println("  Dữ liệu:   " + config.data);
        System.out.println("  Runtime:   " + config.runtime);
        System.out.println("  Giao diện: " + config.frontend
                + (Files.isRegularFile(config.frontend.resolve("index.html")) ? "" : " (CHƯA BUILD - chạy npm run build)"));
        System.out.println("  Quản trị gốc: " + (config.superAdmins.isEmpty() ? "chưa đặt BIGCITY_ADMINS" : String.join(", ", config.superAdmins)));
        System.out.println("  payOS: " + (payments.enabled() ? "đã bật" : "chưa cấu hình PAYOS_CLIENT_ID/API_KEY/CHECKSUM_KEY"));
        System.out.println("  Google: " + (api.google.enabled() ? "đã bật, Redirect URI: " + api.google.redirectUri()
                : "chưa cấu hình GOOGLE_CLIENT_ID/GOOGLE_CLIENT_SECRET"));
        System.out.println("  FiveM API: " + (config.gameToken.isEmpty() ? "tắt (đặt BIGCITY_GAME_TOKEN)" : "bật"));
    }
}
