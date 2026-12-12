package vn.bigcity.game;

import com.fasterxml.jackson.databind.JsonNode;
import vn.bigcity.content.ContentStore;
import vn.bigcity.json.Json;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Trạng thái máy chủ FiveM, đọc từ http://&lt;serverAddress&gt;/info.json và /players.json.
 * Kết quả được giữ 15 giây để nhiều người mở trang cùng lúc không dồn yêu cầu vào server game.
 * Không trả danh sách tên hay mã định danh người chơi, chỉ trả số lượng.
 */
public final class ServerStatus {
    private static final long CACHE_MILLIS = 15_000;
    private final ContentStore content;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private Map<String, Object> cached;
    private long cachedAt;
    private String cachedFor = "";

    public ServerStatus(ContentStore content) {
        this.content = content;
    }

    public synchronized Map<String, Object> status() throws java.io.IOException {
        Map<String, Object> site = content.site();
        String address = String.valueOf(site.getOrDefault("serverAddress", "")).strip();
        String join = String.valueOf(site.getOrDefault("joinUrl", "")).strip();
        long now = System.currentTimeMillis();
        if (cached != null && address.equals(cachedFor) && now - cachedAt < CACHE_MILLIS) return withLinks(cached, address, join);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("checkedAt", Instant.now().toString());
        String host = queryHost(address);
        if (host == null) {
            result.put("state", "unknown");
        } else {
            try {
                JsonNode info = fetch("http://" + host + "/info.json");
                JsonNode players = fetch("http://" + host + "/players.json");
                JsonNode vars = info.path("vars");
                result.put("state", "online");
                result.put("players", players.isArray() ? players.size() : 0);
                result.put("maxPlayers", vars.path("sv_maxClients").asInt(info.path("vars").path("sv_maxclients").asInt(0)));
                result.put("projectName", stripColors(vars.path("sv_projectName").asText("")));
                result.put("gameBuild", vars.path("sv_enforceGameBuild").asText(""));
            } catch (Exception failure) {
                result.put("state", "offline");
            }
        }
        cached = result;
        cachedAt = now;
        cachedFor = address;
        return withLinks(result, address, join);
    }

    private static Map<String, Object> withLinks(Map<String, Object> status, String address, String join) {
        Map<String, Object> result = new LinkedHashMap<>(status);
        result.put("serverAddress", address);
        result.put("joinUrl", join);
        return result;
    }

    /** Chỉ hỏi được khi serverAddress là IP/tên miền (cfx.re/join không có info.json). Mặc định cổng 30120. */
    private static String queryHost(String address) {
        if (address.isEmpty() || address.startsWith("cfx.re")) return null;
        if (!address.matches("[A-Za-z0-9.-]+(:[0-9]{2,5})?")) return null;
        return address.contains(":") ? address : address + ":30120";
    }

    private JsonNode fetch(String url) throws Exception {
        HttpResponse<byte[]> response = client.send(HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(4)).header("User-Agent", "BigCityWeb/1.0").GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200 || response.body().length > 2_000_000) throw new IllegalStateException("HTTP " + response.statusCode());
        return Json.MAPPER.readTree(response.body());
    }

    /** Bỏ mã màu FiveM ^0–^9 trong tên server. */
    private static String stripColors(String value) {
        return value.replaceAll("\\^[0-9]", "").strip();
    }
}
