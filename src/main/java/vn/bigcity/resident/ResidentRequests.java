package vn.bigcity.resident;

import vn.bigcity.RequestError;
import vn.bigcity.storage.PropertiesStore;
import vn.bigcity.validation.Forms;

import java.io.IOException;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

/**
 * Hồ sơ nhập vai, ticket hỗ trợ và giao dịch nạp tiền. Mỗi bản ghi là một tệp
 * {@code requests/<id>.properties}. Dữ liệu cũ (ticket một phản hồi, đơn chuyển khoản thủ công)
 * vẫn được đọc và hiển thị đúng.
 */
public final class ResidentRequests {
    public static final long MIN_DEPOSIT = 10_000;
    public static final long MAX_DEPOSIT = 10_000_000;
    public static final int MAX_OPEN_TICKETS = 3;
    public static final List<String> TICKET_CATEGORIES = List.of("account", "payment", "application", "report", "bug", "other");
    private final PropertiesStore store;
    private final SecureRandom random = new SecureRandom();

    public ResidentRequests(Path runtime) throws IOException {
        this.store = new PropertiesStore(runtime.resolve("requests"));
    }

    // ---------- Hồ sơ nhập vai ----------

    public synchronized Properties submitApplication(Map<String, String> form, String username) throws IOException {
        String title = Forms.text(form, "title", "Tên nhân vật", 3, 80);
        String body = Forms.text(form, "body", "Tiểu sử nhân vật", 40, 1500);
        String age = form.getOrDefault("characterAge", "").strip();
        if (!age.isEmpty()) Forms.integer(form, "characterAge", "Tuổi nhân vật", 16, 90);
        String occupation = Forms.optional(form, "occupation", "Nghề nghiệp dự định", 80);
        if (!"yes".equals(form.get("rules"))) throw new RequestError(400, "Hãy xác nhận đã đọc luật nhập vai.");
        String id = "rp-" + username;
        Properties previous = store.read(id);
        if (previous != null && !"rejected".equals(previous.getProperty("status"))) {
            throw new RequestError(409, "Tài khoản đã có hồ sơ đang chờ hoặc đã được duyệt.");
        }
        Properties record = newRequest(id, "application", username);
        if (previous != null) {
            int count = Integer.parseInt(previous.getProperty("historyCount", "0"));
            for (String key : previous.stringPropertyNames()) {
                if (key.startsWith("history.")) record.setProperty(key, previous.getProperty(key));
            }
            String prefix = "history." + count + ".";
            record.setProperty(prefix + "title", previous.getProperty("title", ""));
            record.setProperty(prefix + "status", previous.getProperty("status", ""));
            record.setProperty(prefix + "reply", previous.getProperty("reply", ""));
            record.setProperty(prefix + "reviewer", previous.getProperty("reviewer", ""));
            record.setProperty(prefix + "at", previous.getProperty("reviewedAt", previous.getProperty("createdAt", "")));
            record.setProperty("historyCount", Integer.toString(count + 1));
        }
        record.setProperty("title", title);
        record.setProperty("body", body);
        record.setProperty("characterAge", age);
        record.setProperty("occupation", occupation);
        store.save(id, record);
        return record;
    }

    public synchronized Properties reviewApplication(Map<String, String> form, String reviewer) throws IOException {
        Properties record = requireRecord(form.getOrDefault("id", ""), "application");
        checkRevision(record, form);
        if (!"pending".equals(record.getProperty("status"))) throw new RequestError(409, "Hồ sơ đã được xử lý.");
        String status = Forms.choice(form, "status", "Kết quả", List.of("approved", "rejected"));
        String reply = Forms.text(form, "reply", "Phản hồi", status.equals("approved") ? 0 : 3, 1000);
        record.setProperty("status", status);
        record.setProperty("reply", reply);
        record.setProperty("reviewer", reviewer);
        record.setProperty("reviewedAt", Instant.now().toString());
        touch(record);
        store.save(record.getProperty("id"), record);
        return record;
    }

    public Properties application(String username) throws IOException {
        return store.read("rp-" + username);
    }

    // ---------- Ticket hỗ trợ ----------

    public synchronized Properties openTicket(Map<String, String> form, String username) throws IOException {
        String title = Forms.text(form, "title", "Tiêu đề", 3, 80);
        String body = Forms.text(form, "body", "Nội dung", 10, 1500);
        String category = form.getOrDefault("category", "other");
        if (!TICKET_CATEGORIES.contains(category)) category = "other";
        long open = listRequests(username, "support").stream().filter(ResidentRequests::ticketOpen).count();
        if (open >= MAX_OPEN_TICKETS) {
            throw new RequestError(409, "Bạn đang có " + MAX_OPEN_TICKETS + " ticket chưa đóng. Hãy đóng bớt trước khi mở mới.");
        }
        Properties record = newRequest("ticket-" + UUID.randomUUID(), "support", username);
        record.setProperty("title", title);
        record.setProperty("body", body);
        record.setProperty("category", category);
        record.setProperty("messageCount", "0");
        appendMessage(record, username, "player", body);
        store.save(record.getProperty("id"), record);
        return record;
    }

    /** Người chơi hoặc quản trị gửi tin nhắn. action=close để đóng ticket. */
    public synchronized Properties replyTicket(Map<String, String> form, String author, boolean staff) throws IOException {
        Properties record = requireRecord(form.getOrDefault("id", ""), "support");
        if (!staff && !author.equals(record.getProperty("username"))) throw new RequestError(404, "Không tìm thấy ticket.");
        if (staff) checkRevision(record, form);
        if (!ticketOpen(record)) throw new RequestError(409, "Ticket đã đóng. Hãy mở ticket mới nếu cần hỗ trợ thêm.");
        migrateTicket(record);
        String action = form.getOrDefault("action", "reply");
        String message = Forms.text(form, "message", "Tin nhắn", action.equals("close") ? 0 : 2, 1500);
        if (!message.isEmpty()) appendMessage(record, author, staff ? "staff" : "player", message);
        if (action.equals("close")) {
            record.setProperty("status", "closed");
            record.setProperty("closedBy", author);
        } else {
            record.setProperty("status", staff ? "answered" : "pending");
        }
        if (staff) {
            record.setProperty("reviewer", author);
            record.setProperty("reviewedAt", Instant.now().toString());
            if (!message.isEmpty()) record.setProperty("reply", message);
        }
        touch(record);
        store.save(record.getProperty("id"), record);
        return record;
    }

    private static boolean ticketOpen(Properties record) {
        String status = record.getProperty("status");
        // Ticket cũ ở trạng thái "answered" đã được đóng theo luồng trước đây.
        if ("answered".equals(status) && !record.containsKey("messageCount")) return false;
        return "pending".equals(status) || "answered".equals(status);
    }

    private static void appendMessage(Properties record, String author, String role, String body) {
        int count = Integer.parseInt(record.getProperty("messageCount", "0"));
        String prefix = "message." + count + ".";
        record.setProperty(prefix + "author", author);
        record.setProperty(prefix + "role", role);
        record.setProperty(prefix + "body", body);
        record.setProperty(prefix + "at", Instant.now().toString());
        record.setProperty("messageCount", Integer.toString(count + 1));
    }

    /** Chuyển ticket cũ (body + reply) sang dạng hội thoại. */
    private static void migrateTicket(Properties record) {
        if (record.containsKey("messageCount")) return;
        record.setProperty("messageCount", "0");
        int count = 0;
        record.setProperty("message.0.author", record.getProperty("username"));
        record.setProperty("message.0.role", "player");
        record.setProperty("message.0.body", record.getProperty("body", ""));
        record.setProperty("message.0.at", record.getProperty("createdAt", ""));
        count++;
        if (!record.getProperty("reply", "").isEmpty()) {
            record.setProperty("message.1.author", record.getProperty("reviewer", "BIG CITY"));
            record.setProperty("message.1.role", "staff");
            record.setProperty("message.1.body", record.getProperty("reply"));
            record.setProperty("message.1.at", record.getProperty("reviewedAt", ""));
            count++;
        }
        record.setProperty("messageCount", Integer.toString(count));
    }

    // ---------- Nạp tiền ----------

    public synchronized Properties createDeposit(Map<String, String> form, String username, boolean paymentsEnabled) throws IOException {
        if (!paymentsEnabled) throw new RequestError(503, "BIG CITY chưa mở thanh toán qua payOS.");
        String amount = form.getOrDefault("amount", "").strip().replace(".", "").replace(",", "");
        if (!amount.matches("[1-9][0-9]{0,7}") || Long.parseLong(amount) < MIN_DEPOSIT || Long.parseLong(amount) > MAX_DEPOSIT) {
            throw new RequestError(400, "Số tiền nạp phải từ 10.000 đến 10.000.000 đồng.");
        }
        if (listRequests(username, "deposit").stream().anyMatch(record -> "pending".equals(record.getProperty("status")))) {
            throw new RequestError(409, "Bạn đã có một yêu cầu nạp đang chờ. Hãy thanh toán hoặc hủy yêu cầu đó trước.");
        }
        String orderCode;
        do {
            orderCode = Long.toString(random.nextLong(1_000_000_000_000L, 10_000_000_000_000L));
        } while (store.read("payos-" + orderCode) != null);
        Properties record = newRequest("payos-" + orderCode, "deposit", username);
        record.setProperty("title", "Nạp tiền qua payOS");
        record.setProperty("provider", "payos");
        record.setProperty("amount", amount);
        record.setProperty("reference", orderCode);
        record.setProperty("expiresAt", Long.toString(now() + Duration.ofMinutes(30).toSeconds()));
        store.save(record.getProperty("id"), record);
        return record;
    }

    public synchronized Properties requestDepositCancellation(Map<String, String> form, String username, boolean paymentsEnabled) throws IOException {
        String id = form.getOrDefault("id", "");
        if (!id.matches("payos-[0-9]{13}")) throw new RequestError(404, "Không tìm thấy yêu cầu nạp.");
        Properties record = store.read(id);
        if (record == null || !username.equals(record.getProperty("username"))) {
            throw new RequestError(404, "Không tìm thấy yêu cầu nạp.");
        }
        if (!"pending".equals(record.getProperty("status")) || !"0".equals(record.getProperty("amountPaid", "0"))) {
            throw new RequestError(409, "Yêu cầu nạp này hiện không thể hủy.");
        }
        if (!paymentsEnabled) {
            // payOS đã tắt: chưa có link thì hủy ngay, có link thì phải đối soát thủ công.
            if (record.containsKey("linkId")) throw new RequestError(409, "payOS đang tắt. Liên hệ hỗ trợ để hủy đơn này.");
            record.setProperty("status", "cancelled");
            record.setProperty("reviewedAt", Instant.now().toString());
        } else {
            record.setProperty("cancelRequested", "true");
        }
        touch(record);
        store.save(id, record);
        return record;
    }

    /** Quản trị duyệt đơn chuyển khoản thủ công cũ. */
    public synchronized Properties reviewManualDeposit(Map<String, String> form, String reviewer) throws IOException {
        Properties record = requireRecord(form.getOrDefault("id", ""), "deposit");
        if ("payos".equals(record.getProperty("provider"))) {
            throw new RequestError(409, "Giao dịch payOS do cổng thanh toán xác nhận.");
        }
        checkRevision(record, form);
        if (!"pending".equals(record.getProperty("status"))) throw new RequestError(409, "Yêu cầu đã được xử lý.");
        String status = Forms.choice(form, "status", "Kết quả", List.of("approved", "rejected"));
        String reply = Forms.text(form, "reply", "Phản hồi", status.equals("approved") ? 0 : 3, 1000);
        if (status.equals("approved")) {
            if (!record.getProperty("amount").equals(form.get("receivedAmount"))) {
                throw new RequestError(400, "Số tiền thực nhận phải khớp với yêu cầu nạp.");
            }
            String transaction = uniqueTransaction(form);
            record.setProperty("transaction", transaction);
        }
        record.setProperty("status", status);
        record.setProperty("reply", reply);
        record.setProperty("reviewer", reviewer);
        record.setProperty("reviewedAt", Instant.now().toString());
        touch(record);
        store.save(record.getProperty("id"), record);
        return record;
    }

    /** Quản trị xử lý đơn payOS ở trạng thái cần đối soát (thanh toán thiếu/thừa). */
    public synchronized Properties resolvePaymentReview(Map<String, String> form, String reviewer) throws IOException {
        Properties record = requireRecord(form.getOrDefault("id", ""), "deposit");
        checkRevision(record, form);
        if (!"payment_review".equals(record.getProperty("status"))) {
            throw new RequestError(409, "Chỉ xử lý được giao dịch đang cần đối soát.");
        }
        String status = Forms.choice(form, "status", "Kết quả", List.of("approved", "rejected"));
        String reply = Forms.text(form, "reply", "Ghi chú đối soát", 3, 1000);
        if (status.equals("approved")) {
            String credited = form.getOrDefault("creditedAmount", "").strip();
            long paid = Long.parseLong(record.getProperty("amountPaid", "0"));
            if (!credited.matches("[1-9][0-9]{0,8}") || Long.parseLong(credited) > Math.max(paid, Long.parseLong(record.getProperty("amount")))) {
                throw new RequestError(400, "Số tiền cộng phải lớn hơn 0 và không vượt quá số tiền đã thanh toán.");
            }
            record.setProperty("creditedAmount", credited);
        }
        record.setProperty("status", status);
        record.setProperty("reply", reply);
        record.setProperty("reviewer", reviewer);
        record.setProperty("reviewedAt", Instant.now().toString());
        touch(record);
        store.save(record.getProperty("id"), record);
        return record;
    }

    private String uniqueTransaction(Map<String, String> form) throws IOException {
        String transaction = form.getOrDefault("transaction", "").strip().toUpperCase(Locale.ROOT);
        if (!transaction.matches("[A-Z0-9._/-]{3,100}")) {
            throw new RequestError(400, "Nhập mã giao dịch từ sao kê ngân hàng.");
        }
        if (listRequests(null, "deposit").stream().anyMatch(item -> transaction.equals(item.getProperty("transaction")))) {
            throw new RequestError(409, "Mã giao dịch này đã được dùng để duyệt một lần nạp.");
        }
        return transaction;
    }

    public static long credited(Properties deposit) {
        if (!"approved".equals(deposit.getProperty("status"))) return 0;
        return Long.parseLong(deposit.getProperty("creditedAmount", deposit.getProperty("amount", "0")));
    }

    public long balance(String username) throws IOException {
        return listRequests(username, "deposit").stream().mapToLong(ResidentRequests::credited).sum();
    }

    public Properties read(String id) throws IOException {
        return id.matches("[a-z0-9_-]{3,60}") ? store.read(id) : null;
    }

    public synchronized void saveCheckout(String id, String linkId, String checkout) throws IOException {
        Properties record = store.read(id);
        record.setProperty("linkId", linkId);
        record.setProperty("checkoutUrl", checkout);
        record.remove("error");
        touch(record);
        store.save(id, record);
    }

    public synchronized void saveDepositState(String id, String status, long paid, String linkId, String checkout) throws IOException {
        Properties record = store.read(id);
        if (!"pending".equals(record.getProperty("status"))) return;
        String amountPaid = Long.toString(paid);
        boolean newLink = !record.containsKey("linkId") && !linkId.isEmpty();
        if (!newLink && status.equals(record.getProperty("status"))
                && amountPaid.equals(record.getProperty("amountPaid", "0"))) return;
        if (newLink) {
            record.setProperty("linkId", linkId);
            record.setProperty("checkoutUrl", checkout);
        }
        record.setProperty("status", status);
        record.setProperty("amountPaid", amountPaid);
        if (paid > 0) record.remove("cancelRequested");
        if (!status.equals("pending")) {
            record.setProperty("reviewedAt", Instant.now().toString());
            record.remove("error");
        }
        touch(record);
        store.save(id, record);
    }

    /** Ghi lỗi tạo link. permanent=true thì kết thúc đơn để người chơi tạo đơn mới. */
    public synchronized void saveDepositError(String id, String message, boolean permanent) throws IOException {
        Properties record = store.read(id);
        if (!"pending".equals(record.getProperty("status"))) return;
        if (message.equals(record.getProperty("error")) && !permanent) return;
        record.setProperty("error", message);
        if (permanent) {
            record.setProperty("status", "failed");
            record.setProperty("reviewedAt", Instant.now().toString());
        }
        touch(record);
        store.save(id, record);
    }

    // ---------- Truy vấn ----------

    public List<Properties> listRequests(String username, String kind) throws IOException {
        if ("application".equals(kind) && username != null) {
            Properties record = store.read("rp-" + username);
            return record == null ? List.of() : List.of(record);
        }
        List<Properties> records = new ArrayList<>();
        for (Properties record : store.readAll()) {
            if ((username == null || username.equals(record.getProperty("username")))
                    && (kind == null || kind.equals(record.getProperty("kind")))) {
                records.add(record);
            }
        }
        records.sort(Comparator.comparing((Properties record) -> record.getProperty("createdAt", "")).reversed());
        return records;
    }

    /** Dạng JSON trả về cho trình duyệt. Không bao gồm dữ liệu nội bộ như linkId. */
    public static Map<String, Object> view(Properties record, boolean staff) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (String key : List.of("id", "kind", "username", "title", "body", "status", "createdAt", "updatedAt",
                "revision", "reply", "reviewedAt")) {
            map.put(key, record.getProperty(key, ""));
        }
        if (staff) map.put("reviewer", record.getProperty("reviewer", ""));
        String kind = record.getProperty("kind", "");
        switch (kind) {
            case "deposit" -> {
                for (String key : List.of("amount", "reference", "bank", "account", "holder", "provider",
                        "checkoutUrl", "amountPaid", "cancelRequested", "expiresAt", "creditedAmount", "error")) {
                    map.put(key, record.getProperty(key, ""));
                }
                if (staff) map.put("transaction", record.getProperty("transaction", ""));
                map.put("credited", credited(record));
            }
            case "support" -> {
                Properties copy = new Properties();
                copy.putAll(record);
                migrateTicket(copy);
                List<Map<String, String>> messages = new ArrayList<>();
                int count = Integer.parseInt(copy.getProperty("messageCount", "0"));
                for (int i = 0; i < count; i++) {
                    String prefix = "message." + i + ".";
                    messages.add(Map.of("author", copy.getProperty(prefix + "author", ""),
                            "role", copy.getProperty(prefix + "role", ""),
                            "body", copy.getProperty(prefix + "body", ""),
                            "at", copy.getProperty(prefix + "at", "")));
                }
                map.put("messages", messages);
                map.put("category", record.getProperty("category", "other"));
                String status = record.getProperty("status", "");
                if ("answered".equals(status) && !record.containsKey("messageCount")) status = "closed";
                map.put("status", status);
            }
            case "application" -> {
                map.put("characterAge", record.getProperty("characterAge", ""));
                map.put("occupation", record.getProperty("occupation", ""));
                List<Map<String, String>> history = new ArrayList<>();
                int count = Integer.parseInt(record.getProperty("historyCount", "0"));
                for (int i = 0; i < count; i++) {
                    String prefix = "history." + i + ".";
                    history.add(Map.of("title", record.getProperty(prefix + "title", ""),
                            "status", record.getProperty(prefix + "status", ""),
                            "reply", record.getProperty(prefix + "reply", ""),
                            "at", record.getProperty(prefix + "at", "")));
                }
                map.put("history", history);
            }
            default -> { }
        }
        return map;
    }

    // ---------- Tiện ích ----------

    private Properties requireRecord(String id, String kind) throws IOException {
        if (!id.matches("rp-[a-z0-9_]{3,24}|(?:ticket|deposit)-[a-f0-9-]{36}|payos-[0-9]{13}")) {
            throw new RequestError(400, "Mã yêu cầu không hợp lệ.");
        }
        Properties record = store.read(id);
        if (record == null || !kind.equals(record.getProperty("kind"))) throw new RequestError(404, "Không tìm thấy yêu cầu.");
        return record;
    }

    private static void checkRevision(Properties record, Map<String, String> form) {
        if (!record.getProperty("revision", "").equals(form.get("revision"))) {
            throw new RequestError(409, "Yêu cầu vừa được người khác cập nhật. Hãy tải lại danh sách.");
        }
    }

    private static void touch(Properties record) {
        record.setProperty("revision", UUID.randomUUID().toString());
        record.setProperty("updatedAt", Instant.now().toString());
    }

    private static Properties newRequest(String id, String kind, String username) {
        Properties record = new Properties();
        record.setProperty("id", id);
        record.setProperty("kind", kind);
        record.setProperty("username", username);
        record.setProperty("status", "pending");
        record.setProperty("createdAt", Instant.now().toString());
        record.setProperty("updatedAt", record.getProperty("createdAt"));
        record.setProperty("revision", UUID.randomUUID().toString());
        return record;
    }

    private static long now() { return System.currentTimeMillis() / 1000; }
}
