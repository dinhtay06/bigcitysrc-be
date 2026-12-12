package vn.bigcity.content;

import com.fasterxml.jackson.core.type.TypeReference;
import vn.bigcity.RequestError;
import vn.bigcity.json.Json;
import vn.bigcity.validation.Forms;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Nội dung JSON trong {@code backend/data}: site, luật và bản tin. Quản trị sửa bản tin qua web. */
public final class ContentStore {
    private static final int MAX_NEWS = 60;
    private final Path data;

    public ContentStore(Path data) {
        this.data = data;
    }

    public byte[] raw(String name) throws IOException {
        if (!List.of("site", "news", "rules").contains(name)) throw new RequestError(404, "Không tìm thấy nội dung.");
        return Files.readAllBytes(data.resolve(name + ".json"));
    }

    public synchronized List<Map<String, String>> news() throws IOException {
        Path file = data.resolve("news.json");
        if (!Files.isRegularFile(file)) return new ArrayList<>();
        return Json.MAPPER.readValue(file.toFile(), new TypeReference<List<Map<String, String>>>() {});
    }

    /** Thêm (index rỗng) hoặc sửa một bản tin. */
    public synchronized List<Map<String, String>> saveArticle(Map<String, String> form) throws IOException {
        List<Map<String, String>> news = news();
        Map<String, String> article = new LinkedHashMap<>();
        article.put("category", Forms.text(form, "category", "Chuyên mục", 2, 60));
        article.put("title", Forms.text(form, "title", "Tiêu đề", 3, 120));
        article.put("image", Forms.httpsUrl(form, "image", "Ảnh bìa"));
        article.put("alt", Forms.optional(form, "alt", "Mô tả ảnh", 160));
        article.put("body", Forms.text(form, "body", "Nội dung", 10, 6000));
        String index = form.getOrDefault("index", "");
        if (index.isEmpty()) {
            if (news.size() >= MAX_NEWS) throw new RequestError(409, "Đã đạt tối đa " + MAX_NEWS + " bản tin. Hãy xóa bớt.");
            article.put("date", LocalDate.now().toString());
            news.add(0, article);
        } else {
            int position = Forms.integer(form, "index", "Vị trí bản tin", 0, news.size() - 1);
            article.put("date", news.get(position).getOrDefault("date", LocalDate.now().toString()));
            news.set(position, article);
        }
        write(news);
        return news;
    }

    public synchronized List<Map<String, String>> deleteArticle(Map<String, String> form) throws IOException {
        List<Map<String, String>> news = news();
        if (news.isEmpty()) throw new RequestError(404, "Không có bản tin để xóa.");
        int position = Forms.integer(form, "index", "Vị trí bản tin", 0, news.size() - 1);
        String expected = form.getOrDefault("title", "");
        if (!news.get(position).getOrDefault("title", "").equals(expected)) {
            throw new RequestError(409, "Danh sách bản tin đã thay đổi. Hãy tải lại.");
        }
        news.remove(position);
        write(news);
        return news;
    }

    public synchronized Map<String, Object> site() throws IOException {
        Path file = data.resolve("site.json");
        if (!Files.isRegularFile(file)) return new LinkedHashMap<>();
        return Json.MAPPER.readValue(file.toFile(), new TypeReference<LinkedHashMap<String, Object>>() {});
    }

    /**
     * Lưu cấu hình trang (site.json). members gửi dạng nhiều dòng "Tên | Vai trò".
     * Giữ nguyên các trường khác có sẵn trong tệp.
     */
    public synchronized Map<String, Object> saveSite(Map<String, String> form) throws IOException {
        Map<String, Object> site = site();
        site.put("status", Forms.text(form, "status", "Trạng thái máy chủ", 2, 40));
        for (String[] link : new String[][]{{"launcherUrl", "Link launcher"}, {"discordUrl", "Link Discord"},
                {"trailerUrl", "Link trailer"}, {"tiktokUrl", "Link TikTok"}, {"youtubeUrl", "Link YouTube"}}) {
            site.put(link[0], Forms.httpsUrl(form, link[0], link[1]));
        }
        String server = Forms.optional(form, "serverAddress", "Địa chỉ máy chủ FiveM", 120);
        if (!server.isEmpty() && !server.matches("(cfx\\.re/join/[a-z0-9]{4,12})|([A-Za-z0-9.-]+(:[0-9]{2,5})?)")) {
            throw new RequestError(400, "Địa chỉ máy chủ có dạng cfx.re/join/abc123 hoặc ten-mien:30120.");
        }
        site.put("serverAddress", server);
        String join = Forms.httpsUrl(form, "joinUrl", "Link vào server");
        if (!join.isEmpty() && !join.matches("https://cfx\\.re/join/[a-z0-9]{4,12}/?")) {
            throw new RequestError(400, "Link vào server có dạng https://cfx.re/join/abc123 (lấy ở nút Copy Server URL).");
        }
        site.put("joinUrl", join);
        List<Map<String, String>> members = new ArrayList<>();
        for (String line : Forms.optional(form, "members", "Danh sách thành viên", 2000).split("\n")) {
            if (line.isBlank()) continue;
            String[] parts = line.split("\\|", 2);
            String name = parts[0].strip();
            String role = parts.length > 1 ? parts[1].strip() : "";
            if (name.length() < 2 || name.length() > 40 || role.length() > 60) {
                throw new RequestError(400, "Mỗi dòng thành viên có dạng \"Tên | Vai trò\" (tên 2–40 ký tự, vai trò tối đa 60).");
            }
            Map<String, String> member = new LinkedHashMap<>();
            member.put("name", name);
            member.put("role", role);
            members.add(member);
        }
        if (members.size() > 12) throw new RequestError(400, "Tối đa 12 thành viên trên trang chủ.");
        site.put("members", members);
        writeJson("site", site);
        return site;
    }

    private void write(List<Map<String, String>> news) throws IOException {
        writeJson("news", news);
    }

    /** Ghi nguyên tử, giữ bản trước ở <tên>.backup.json. */
    private void writeJson(String name, Object value) throws IOException {
        Path file = data.resolve(name + ".json");
        Path backup = data.resolve(name + ".backup.json");
        if (Files.isRegularFile(file)) Files.copy(file, backup, StandardCopyOption.REPLACE_EXISTING);
        Path pending = Files.createTempFile(data, name + "-", ".tmp");
        try {
            Json.MAPPER.writeValue(pending.toFile(), value);
            Files.move(pending, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
    }
}
