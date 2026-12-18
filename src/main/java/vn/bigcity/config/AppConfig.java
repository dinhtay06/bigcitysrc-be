package vn.bigcity.config;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/**
 * Cấu hình máy chủ. Biến môi trường luôn được ưu tiên, sau đó đến tệp
 * {@code backend/bigcity.properties} (không đưa lên git), cuối cùng là giá trị mặc định.
 */
public final class AppConfig {
    private final Properties file = new Properties();
    public final int port;
    public final String bind;
    public final String origin;
    public final Path backend;
    public final Path data;
    public final Path runtime;
    public final Path frontend;
    public final List<String> superAdmins;
    public final boolean trustProxy;
    public final String payosClientId;
    public final String payosApiKey;
    public final String payosChecksumKey;
    public final String payosBaseUrl;
    public final String gameToken;
    public final String googleClientId;
    public final String googleClientSecret;
    public final String googleAuthUrl;
    public final String googleTokenUrl;

    public AppConfig(String[] args) throws IOException {
        Path workingDirectory = Path.of("").toAbsolutePath();
        backend = Files.isRegularFile(workingDirectory.resolve("pom.xml"))
                && Files.isDirectory(workingDirectory.resolve("data")) ? workingDirectory : workingDirectory.resolve("backend");
        Path properties = backend.resolve("bigcity.properties");
        if (Files.isRegularFile(properties)) {
            try (Reader reader = Files.newBufferedReader(properties, StandardCharsets.UTF_8)) {
                file.load(reader);
            }
        }
        port = args.length > 0 ? Integer.parseInt(args[0]) : Integer.parseInt(get("BIGCITY_PORT", "8080"));
        bind = get("BIGCITY_BIND", "127.0.0.1");
        origin = stripSlash(get("BIGCITY_ORIGIN", "http://127.0.0.1:" + port));
        data = backend.resolve("data");
        runtime = Path.of(get("BIGCITY_RUNTIME", backend.resolve("runtime").toString()));
        Path project = backend.getParent();
        Path dist = project.resolve("frontend/dist");
        frontend = Files.isRegularFile(dist.resolve("index.html")) ? dist : project.resolve("dist");
        superAdmins = Arrays.stream(get("BIGCITY_ADMINS", "").toLowerCase(Locale.ROOT).split("\\s*,\\s*"))
                .filter(name -> !name.isBlank()).toList();
        trustProxy = Boolean.parseBoolean(get("BIGCITY_TRUST_PROXY", "false"));
        payosClientId = get("PAYOS_CLIENT_ID", "");
        payosApiKey = get("PAYOS_API_KEY", "");
        payosChecksumKey = get("PAYOS_CHECKSUM_KEY", "");
        payosBaseUrl = stripSlash(get("PAYOS_BASE_URL", "https://api-merchant.payos.vn"));
        gameToken = get("BIGCITY_GAME_TOKEN", "");
        googleClientId = get("GOOGLE_CLIENT_ID", "");
        googleClientSecret = get("GOOGLE_CLIENT_SECRET", "");
        // Chỉ đổi hai địa chỉ dưới khi kiểm thử với máy chủ giả lập.
        googleAuthUrl = get("GOOGLE_AUTH_URL", "https://accounts.google.com/o/oauth2/v2/auth");
        googleTokenUrl = get("GOOGLE_TOKEN_URL", "https://oauth2.googleapis.com/token");
    }

    private String get(String key, String fallback) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) value = file.getProperty(key);
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    private static String stripSlash(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }
}
