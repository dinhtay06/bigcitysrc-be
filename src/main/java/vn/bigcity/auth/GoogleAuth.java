package vn.bigcity.auth;

import com.fasterxml.jackson.databind.JsonNode;
import vn.bigcity.RequestError;
import vn.bigcity.config.AppConfig;
import vn.bigcity.json.Json;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Đăng nhập bằng Google (OAuth 2.0 Authorization Code + PKCE).
 *
 * <p>Luồng: /api/auth/google/start tạo state + code_verifier, chuyển người dùng sang Google.
 * Google trả về /api/auth/google/callback kèm code; Java đổi code lấy id_token trực tiếp với Google
 * qua HTTPS bằng client secret, rồi kiểm tra iss, aud, exp và email_verified. Vì id_token nhận thẳng
 * từ máy chủ token của Google (không qua trình duyệt), không cần tự kiểm tra chữ ký.</p>
 */
public final class GoogleAuth {
    private static final long STATE_SECONDS = 600;
    private final String clientId;
    private final String clientSecret;
    private final String authUrl;
    private final String tokenUrl;
    private final String redirectUri;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    /** Thông tin Google xác nhận về người dùng. */
    public record Identity(String sub, String email, String name, String mode, String linkUser) {}

    private record Pending(String verifier, String mode, String linkUser, long expiresAt) {}

    public GoogleAuth(AppConfig config) {
        this.clientId = config.googleClientId;
        this.clientSecret = config.googleClientSecret;
        this.authUrl = config.googleAuthUrl;
        this.tokenUrl = config.googleTokenUrl;
        this.redirectUri = config.origin + "/api/auth/google/callback";
    }

    public boolean enabled() {
        return !clientId.isEmpty() && !clientSecret.isEmpty();
    }

    public String redirectUri() {
        return redirectUri;
    }

    /** Tạo phiên đăng nhập Google mới. Trả về [state, URL của Google]. */
    public String[] start(String mode, String linkUser) {
        long now = now();
        pending.entrySet().removeIf(entry -> entry.getValue().expiresAt() <= now);
        if (pending.size() > 5_000) throw new RequestError(429, "Có quá nhiều lượt đăng nhập Google đang chờ. Thử lại sau.");
        String state = token(24);
        String verifier = token(48);
        pending.put(state, new Pending(verifier, mode, linkUser, now + STATE_SECONDS));
        Map<String, String> query = new LinkedHashMap<>();
        query.put("client_id", clientId);
        query.put("redirect_uri", redirectUri);
        query.put("response_type", "code");
        query.put("scope", "openid email profile");
        query.put("state", state);
        query.put("code_challenge", challenge(verifier));
        query.put("code_challenge_method", "S256");
        query.put("prompt", "select_account");
        return new String[]{state, authUrl + "?" + encode(query)};
    }

    /** Hoàn tất: dùng state một lần, đổi code lấy id_token và kiểm tra. */
    public Identity complete(String state, String code) throws Exception {
        Pending request = state == null ? null : pending.remove(state);
        if (request == null || request.expiresAt() <= now()) throw new RequestError(400, "expired");
        if (code == null || code.isBlank() || code.length() > 2048) throw new RequestError(400, "failed");

        Map<String, String> form = new LinkedHashMap<>();
        form.put("code", code);
        form.put("client_id", clientId);
        form.put("client_secret", clientSecret);
        form.put("redirect_uri", redirectUri);
        form.put("grant_type", "authorization_code");
        form.put("code_verifier", request.verifier());
        HttpResponse<byte[]> response = client.send(HttpRequest.newBuilder(URI.create(tokenUrl))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(encode(form))).build(), HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) {
            System.err.println("[google] token HTTP " + response.statusCode());
            throw new RequestError(400, "failed");
        }
        String idToken = Json.MAPPER.readTree(response.body()).path("id_token").asText("");
        String[] parts = idToken.split("\\.");
        if (parts.length != 3) throw new RequestError(400, "failed");
        JsonNode claims = Json.MAPPER.readTree(Base64.getUrlDecoder().decode(parts[1]));

        String iss = claims.path("iss").asText();
        boolean audOk = claims.path("aud").isArray()
                ? java.util.stream.StreamSupport.stream(claims.path("aud").spliterator(), false).anyMatch(a -> clientId.equals(a.asText()))
                : clientId.equals(claims.path("aud").asText());
        if (!("https://accounts.google.com".equals(iss) || "accounts.google.com".equals(iss)) || !audOk
                || claims.path("exp").asLong(0) <= now()) {
            System.err.println("[google] id_token không hợp lệ (iss/aud/exp)");
            throw new RequestError(400, "failed");
        }
        String sub = claims.path("sub").asText("");
        if (!sub.matches("[A-Za-z0-9_-]{1,64}")) throw new RequestError(400, "failed");
        if (!claims.path("email_verified").asBoolean(false)) throw new RequestError(400, "unverified");
        return new Identity(sub, claims.path("email").asText("").toLowerCase(java.util.Locale.ROOT),
                claims.path("name").asText(""), request.mode(), request.linkUser());
    }

    private String token(int bytes) {
        byte[] data = new byte[bytes];
        random.nextBytes(data);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
    }

    private static String challenge(String verifier) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (java.security.GeneralSecurityException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static String encode(Map<String, String> values) {
        return values.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    private static long now() { return System.currentTimeMillis() / 1000; }
}
