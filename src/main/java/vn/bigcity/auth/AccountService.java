package vn.bigcity.auth;

import vn.bigcity.RequestError;
import vn.bigcity.storage.PropertiesStore;
import vn.bigcity.validation.Forms;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tài khoản, phiên đăng nhập và quyền.
 *
 * <p>Mật khẩu giữ nguyên định dạng cũ {@code accounts/<tên>.txt} = {@code salt:hash} (PBKDF2-SHA256,
 * 600.000 vòng) để tài khoản đã tạo tiếp tục đăng nhập được. Thông tin hồ sơ, quyền và trạng thái khóa
 * nằm riêng trong {@code profiles/<tên>.properties}. Phiên được lưu dạng băm trong {@code sessions.properties}
 * nên không mất khi khởi động lại Java.</p>
 */
public final class AccountService {
    public static final long SESSION_SECONDS = Duration.ofHours(8).toSeconds();
    public static final String USERNAME = "[a-z0-9_]{3,24}";
    private final Path accounts;
    private final PropertiesStore profiles;
    /** google/<sub>.properties → username: tra tài khoản theo mã Google. */
    private final PropertiesStore googleIndex;
    /** avatars/<tên>.img: ảnh đại diện đã kiểm tra định dạng. */
    private final Path avatars;
    public static final int AVATAR_MAX_BYTES = 400 * 1024;
    public record Avatar(byte[] bytes, String type) {}
    private final Path sessionFile;
    private final List<String> superAdmins;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Map<String, Attempts> attempts = new HashMap<>();
    private final Map<String, Attempts> failures = new HashMap<>();

    public record Login(String username, String token) {}
    private record Session(String username, long expiresAt) {}
    private record Attempts(int count, long expiresAt) {}

    /** Thông tin công khai của một tài khoản. */
    public record Account(String username, Role role, boolean superAdmin, boolean locked, String lockReason,
                          String displayName, String email, String discord, String gameId,
                          String createdAt, String passwordChangedAt, boolean mustChangePassword,
                          String notificationsSeenAt, String googleEmail, boolean passwordless, String avatarUrl) {
        public Map<String, Object> toMap() {
            Map<String, Object> map = new java.util.LinkedHashMap<>();
            map.put("username", username);
            map.put("role", role.key());
            map.put("admin", role == Role.ADMIN);
            map.put("staff", role.atLeast(Role.SUPPORT));
            // Khu giao diện mặc định: nhân sự vào #/admin, cư dân vào #/portal.
            map.put("home", role.atLeast(Role.SUPPORT) ? "admin" : "portal");
            map.put("superAdmin", superAdmin);
            map.put("locked", locked);
            map.put("lockReason", lockReason);
            map.put("displayName", displayName);
            map.put("email", email);
            map.put("discord", discord);
            map.put("gameId", gameId);
            map.put("createdAt", createdAt);
            map.put("passwordChangedAt", passwordChangedAt);
            map.put("mustChangePassword", mustChangePassword);
            map.put("notificationsSeenAt", notificationsSeenAt);
            map.put("googleEmail", googleEmail);
            map.put("passwordless", passwordless);
            map.put("avatarUrl", avatarUrl);
            return map;
        }
    }

    public AccountService(Path runtime, List<String> superAdmins) throws IOException {
        this.accounts = Files.createDirectories(runtime.resolve("accounts"));
        this.profiles = new PropertiesStore(runtime.resolve("profiles"));
        this.googleIndex = new PropertiesStore(runtime.resolve("google"));
        this.avatars = Files.createDirectories(runtime.resolve("avatars"));
        this.sessionFile = runtime.resolve("sessions.properties");
        this.superAdmins = List.copyOf(superAdmins);
        loadSessions();
    }

    // ---------- Đăng ký / đăng nhập ----------

    /**
     * @param localRequest yêu cầu đến từ chính máy chủ (127.0.0.1). Chỉ khi đó mới tạo được tài khoản
     *                     có tên nằm trong BIGCITY_ADMINS, để người khác không chiếm trước tên quản trị.
     */
    public Login authenticate(Map<String, String> form, boolean register, String previousToken, boolean localRequest)
            throws IOException, GeneralSecurityException {
        String username = form.getOrDefault("username", "").strip().toLowerCase(Locale.ROOT);
        String password = form.getOrDefault("password", "");
        if (!username.matches(USERNAME)) {
            throw new RequestError(400, "Tên tài khoản gồm 3–24 ký tự: chữ không dấu, số hoặc dấu gạch dưới.");
        }
        Path account = passwordFile(username);
        if (register) {
            validatePassword(username, password);
            String email = Forms.email(form, "email");
            if ((superAdmins.contains(username) && !localRequest) || !savePassword(account, password, false)) {
                throw new RequestError(409, "Tên tài khoản đã được sử dụng hoặc đã được dành riêng.");
            }
            Properties profile = new Properties();
            profile.setProperty("createdAt", Instant.now().toString());
            profile.setProperty("displayName", username);
            profile.setProperty("email", email);
            profiles.save(username, profile);
        } else {
            if (!permitFailure(username)) {
                throw new RequestError(429, "Tài khoản tạm khóa đăng nhập 15 phút vì nhập sai nhiều lần.");
            }
            if (password.isEmpty() || password.length() > 128 || !verifyPassword(account, password)) {
                recordFailure(username);
                throw new RequestError(401, "Tên tài khoản hoặc mật khẩu không đúng.");
            }
            clearFailures(username);
            Account details = account(username);
            if (details.locked()) {
                throw new RequestError(403, "Tài khoản đã bị khóa" + (details.lockReason().isEmpty() ? "." : ": " + details.lockReason()));
            }
        }
        return createSession(username, previousToken);
    }

    /** Tạo phiên đăng nhập mới (dùng chung cho mật khẩu và Google). */
    public Login createSession(String username, String previousToken) throws IOException {
        if (previousToken != null && !previousToken.isEmpty()) sessions.remove(hashToken(previousToken));
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(32));
        sessions.put(hashToken(token), new Session(username, now() + SESSION_SECONDS));
        saveSessions();
        return new Login(username, token);
    }

    // ---------- Ảnh đại diện ----------

    /** Nhận diện ảnh theo vài byte đầu, không tin Content-Type trình duyệt gửi. */
    public static String imageType(byte[] data) {
        if (data.length > 3 && (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8 && (data[2] & 0xFF) == 0xFF) return "image/jpeg";
        if (data.length > 8 && (data[0] & 0xFF) == 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G') return "image/png";
        if (data.length > 12 && data[0] == 'R' && data[1] == 'I' && data[2] == 'F' && data[3] == 'F'
                && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P') return "image/webp";
        return null;
    }

    public synchronized Account setAvatar(String username, byte[] data) throws IOException {
        account(username);
        if (data.length == 0) throw new RequestError(400, "Chưa có ảnh.");
        if (data.length > AVATAR_MAX_BYTES) throw new RequestError(413, "Ảnh quá lớn (tối đa 400 KB sau khi nén).");
        String type = imageType(data);
        if (type == null) throw new RequestError(415, "Chỉ nhận ảnh JPG, PNG hoặc WebP.");
        Path pending = Files.createTempFile(avatars, "avatar-", ".tmp");
        try {
            Files.write(pending, data);
            Files.move(pending, avatars.resolve(username + ".img"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
        Properties profile = profileOf(username);
        profile.setProperty("avatarType", type);
        profile.setProperty("avatarVersion", Long.toString(System.currentTimeMillis(), 36));
        profiles.save(username, profile);
        return account(username);
    }

    public synchronized Account removeAvatar(String username) throws IOException {
        account(username);
        Files.deleteIfExists(avatars.resolve(username + ".img"));
        Properties profile = profileOf(username);
        profile.remove("avatarType");
        profile.remove("avatarVersion");
        profiles.save(username, profile);
        return account(username);
    }

    public Avatar avatar(String username) throws IOException {
        if (!exists(username)) return null;
        Properties profile = profiles.read(username);
        Path file = avatars.resolve(username + ".img");
        if (profile == null || !profile.containsKey("avatarType") || !Files.isRegularFile(file)) return null;
        byte[] data = Files.readAllBytes(file);
        String type = imageType(data);
        return type == null ? null : new Avatar(data, type);
    }

    // ---------- Google ----------

    public synchronized String usernameForGoogle(String sub) throws IOException {
        Properties link = googleIndex.read(sub);
        String username = link == null ? null : link.getProperty("username");
        return username != null && exists(username) ? username : null;
    }

    /** Gắn tài khoản Google vào tài khoản đang đăng nhập. */
    public synchronized Account linkGoogle(String username, String sub, String email) throws IOException {
        account(username);
        String owner = usernameForGoogle(sub);
        if (owner != null && !owner.equals(username)) throw new RequestError(409, "taken");
        Properties profile = profileOf(username);
        String previous = profile.getProperty("googleSub");
        if (previous != null && !previous.equals(sub)) googleIndex.delete(previous);
        profile.setProperty("googleSub", sub);
        profile.setProperty("googleEmail", email);
        if (profile.getProperty("email", "").isEmpty()) profile.setProperty("email", email);
        profiles.save(username, profile);
        Properties link = new Properties();
        link.setProperty("username", username);
        googleIndex.save(sub, link);
        return account(username);
    }

    public synchronized Account unlinkGoogle(String username) throws IOException {
        Properties profile = profileOf(username);
        if ("true".equals(profile.getProperty("passwordless"))) {
            throw new RequestError(409, "Hãy đặt mật khẩu trước khi hủy liên kết Google, nếu không sẽ không đăng nhập lại được.");
        }
        String sub = profile.getProperty("googleSub");
        if (sub != null) googleIndex.delete(sub);
        profile.remove("googleSub");
        profile.remove("googleEmail");
        profiles.save(username, profile);
        return account(username);
    }

    /**
     * Tạo tài khoản mới cho người đăng nhập Google lần đầu. Tên tài khoản lấy từ phần trước @ của email,
     * thêm số nếu trùng. Tài khoản chưa có mật khẩu dùng được (passwordless) cho tới khi người chơi tự đặt.
     */
    public synchronized String createGoogleAccount(String sub, String email, String name)
            throws IOException, GeneralSecurityException {
        String base = email.contains("@") ? email.substring(0, email.indexOf('@')) : "cudan";
        base = java.text.Normalizer.normalize(base, java.text.Normalizer.Form.NFD).replaceAll("\\p{M}", "")
                .toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "_").replaceAll("_+", "_").replaceAll("^_|_$", "");
        if (base.length() < 3) base = base.isEmpty() ? "cudan" : "cudan_" + base;
        if (base.length() > 20) base = base.substring(0, 20);
        String username = base;
        for (int i = 2; superAdmins.contains(username) || Files.exists(passwordFile(username)); i++) {
            username = base + "_" + i;
            if (i > 9999) throw new RequestError(409, "failed");
        }
        // Mật khẩu ngẫu nhiên không ai biết: chỉ đăng nhập được bằng Google cho tới khi đặt mật khẩu.
        String unusable = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(32));
        if (!savePassword(passwordFile(username), unusable, false)) throw new RequestError(409, "failed");
        String display = Forms.clean(name);
        if (display.length() < 2 || display.length() > 40) display = username;
        Properties profile = new Properties();
        profile.setProperty("createdAt", Instant.now().toString());
        profile.setProperty("displayName", display);
        profile.setProperty("email", email);
        profile.setProperty("passwordless", "true");
        profiles.save(username, profile);
        linkGoogle(username, sub, email);
        return username;
    }

    public String activeUsername(String token) {
        if (token == null || token.isEmpty()) return null;
        Session session = sessions.get(hashToken(token));
        return session != null && session.expiresAt() > now() ? session.username() : null;
    }

    public void logout(String token) throws IOException {
        if (token != null && !token.isEmpty() && sessions.remove(hashToken(token)) != null) saveSessions();
    }

    // ---------- Hồ sơ cá nhân ----------

    public boolean exists(String username) {
        return username != null && username.matches(USERNAME) && Files.isRegularFile(passwordFile(username));
    }

    public Account account(String username) throws IOException {
        if (!exists(username)) throw new RequestError(404, "Không tìm thấy tài khoản.");
        Properties profile = profiles.read(username);
        if (profile == null) profile = new Properties();
        boolean superAdmin = superAdmins.contains(username);
        String created = profile.getProperty("createdAt");
        if (created == null) {
            // Tài khoản tạo trước khi có hồ sơ: lấy thời điểm tệp mật khẩu một lần rồi lưu cố định,
            // để ngày tham gia không đổi khi mật khẩu được đổi sau này.
            created = persistCreatedAt(username);
        }
        return new Account(username, superAdmin ? Role.ADMIN : Role.parse(profile.getProperty("role")), superAdmin,
                !superAdmin && "true".equals(profile.getProperty("locked")), profile.getProperty("lockReason", ""),
                profile.getProperty("displayName", username), profile.getProperty("email", ""),
                profile.getProperty("discord", ""), profile.getProperty("gameId", ""), created,
                profile.getProperty("passwordChangedAt", ""), "true".equals(profile.getProperty("mustChangePassword")),
                profile.getProperty("notificationsSeenAt", ""), profile.getProperty("googleEmail", ""),
                "true".equals(profile.getProperty("passwordless")),
                profile.containsKey("avatarVersion") ? "api/avatar?u=" + username + "&v=" + profile.getProperty("avatarVersion") : "");
    }

    private synchronized String persistCreatedAt(String username) throws IOException {
        Properties profile = profileOf(username);
        String created = profile.getProperty("createdAt");
        if (created != null) return created;
        created = Files.getLastModifiedTime(passwordFile(username)).toInstant().toString();
        profile.setProperty("createdAt", created);
        profiles.save(username, profile);
        return created;
    }

    /** Đánh dấu đã xem thông báo đến thời điểm hiện tại. */
    public synchronized void markNotificationsSeen(String username) throws IOException {
        account(username);
        Properties profile = profileOf(username);
        profile.setProperty("notificationsSeenAt", Instant.now().toString());
        profiles.save(username, profile);
    }

    public Role role(String username) throws IOException {
        return exists(username) ? account(username).role() : Role.PLAYER;
    }

    public boolean isAdmin(String username) throws IOException {
        return role(username) == Role.ADMIN;
    }

    public synchronized Account updateProfile(String username, Map<String, String> form) throws IOException {
        account(username);
        String displayName = Forms.text(form, "displayName", "Tên hiển thị", 2, 40);
        String email = Forms.email(form, "email");
        String discord = Forms.optional(form, "discord", "Discord", 40);
        if (!discord.isEmpty() && !discord.matches("[A-Za-z0-9_.]{2,32}")) {
            throw new RequestError(400, "Tên Discord gồm 2–32 ký tự: chữ, số, dấu chấm hoặc gạch dưới.");
        }
        String gameId = Forms.optional(form, "gameId", "Mã định danh FiveM", 80);
        if (!gameId.isEmpty() && !gameId.matches("(license|license2|steam|discord|fivem):[A-Za-z0-9]{1,64}")) {
            throw new RequestError(400, "Mã định danh FiveM có dạng license:xxxx, steam:xxxx hoặc discord:xxxx.");
        }
        if (!gameId.isEmpty()) {
            for (String other : usernames()) {
                if (!other.equals(username) && gameId.equals(account(other).gameId())) {
                    throw new RequestError(409, "Mã định danh FiveM đã gắn với tài khoản khác.");
                }
            }
        }
        Properties profile = profileOf(username);
        profile.setProperty("displayName", displayName);
        profile.setProperty("email", email);
        profile.setProperty("discord", discord);
        profile.setProperty("gameId", gameId);
        profiles.save(username, profile);
        return account(username);
    }

    public synchronized void changePassword(String username, Map<String, String> form, String keepToken)
            throws IOException, GeneralSecurityException {
        String current = form.getOrDefault("current", "");
        String next = form.getOrDefault("password", "");
        boolean passwordless = "true".equals(profileOf(username).getProperty("passwordless"));
        if (!passwordless && !verifyPassword(passwordFile(username), current)) {
            throw new RequestError(400, "Mật khẩu hiện tại không đúng.");
        }
        if (current.equals(next)) throw new RequestError(400, "Mật khẩu mới phải khác mật khẩu hiện tại.");
        validatePassword(username, next);
        savePassword(passwordFile(username), next, true);
        Properties profile = profileOf(username);
        profile.setProperty("passwordChangedAt", Instant.now().toString());
        profile.remove("mustChangePassword");
        profile.remove("passwordless");
        profiles.save(username, profile);
        revokeSessions(username, keepToken);
    }

    // ---------- Quản trị ----------

    public List<String> usernames() throws IOException {
        List<String> names = new ArrayList<>();
        try (var files = Files.newDirectoryStream(accounts, "*.txt")) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                name = name.substring(0, name.length() - 4);
                if (name.matches(USERNAME)) names.add(name);
            }
        }
        names.sort(null);
        return names;
    }

    public synchronized Account setRole(String actor, String username, String roleKey) throws IOException {
        Account target = guardTarget(actor, username);
        Role role = Role.parse(roleKey);
        if (!role.key().equals(roleKey)) throw new RequestError(400, "Quyền không hợp lệ.");
        Properties profile = profileOf(target.username());
        profile.setProperty("role", role.key());
        profiles.save(target.username(), profile);
        return account(username);
    }

    public synchronized Account setLocked(String actor, String username, boolean locked, String reason) throws IOException {
        Account target = guardTarget(actor, username);
        Properties profile = profileOf(target.username());
        if (locked) {
            profile.setProperty("locked", "true");
            profile.setProperty("lockReason", reason);
            revokeSessions(username, null);
        } else {
            profile.remove("locked");
            profile.remove("lockReason");
        }
        profiles.save(username, profile);
        return account(username);
    }

    /** Đặt mật khẩu tạm. Người chơi phải đổi mật khẩu sau lần đăng nhập tiếp theo. */
    public synchronized String resetPassword(String actor, String username) throws IOException, GeneralSecurityException {
        Account target = guardTarget(actor, username);
        String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789";
        StringBuilder temporary = new StringBuilder();
        for (int i = 0; i < 14; i++) temporary.append(alphabet.charAt(random.nextInt(alphabet.length())));
        savePassword(passwordFile(target.username()), temporary.toString(), true);
        Properties profile = profileOf(target.username());
        profile.setProperty("mustChangePassword", "true");
        profile.remove("passwordless");
        profile.setProperty("passwordChangedAt", Instant.now().toString());
        profiles.save(target.username(), profile);
        revokeSessions(username, null);
        return temporary.toString();
    }

    private Account guardTarget(String actor, String username) throws IOException {
        Account target = account(username);
        if (target.superAdmin()) throw new RequestError(409, "Quản trị gốc được cấu hình bằng BIGCITY_ADMINS, không sửa trên web.");
        if (target.username().equals(actor)) throw new RequestError(409, "Không thể tự thay đổi quyền hoặc khóa chính mình.");
        return target;
    }

    // ---------- Giới hạn thử ----------

    public synchronized boolean permitAttempt(String ip) {
        long now = now();
        attempts.entrySet().removeIf(entry -> entry.getValue().expiresAt() <= now);
        Attempts window = attempts.getOrDefault(ip, new Attempts(0, now + 60));
        if (window.count() >= 12) return false;
        attempts.put(ip, new Attempts(window.count() + 1, window.expiresAt()));
        return true;
    }

    private synchronized boolean permitFailure(String username) {
        long now = now();
        failures.entrySet().removeIf(entry -> entry.getValue().expiresAt() <= now);
        return failures.getOrDefault(username, new Attempts(0, 0)).count() < 8;
    }

    private synchronized void recordFailure(String username) {
        Attempts window = failures.getOrDefault(username, new Attempts(0, now() + 900));
        failures.put(username, new Attempts(window.count() + 1, window.expiresAt()));
    }

    private synchronized void clearFailures(String username) {
        failures.remove(username);
    }

    // ---------- Lưu trữ ----------

    private static void validatePassword(String username, String password) {
        if (password.length() < 10 || password.length() > 128) {
            throw new RequestError(400, "Mật khẩu cần từ 10 đến 128 ký tự.");
        }
        if (password.toLowerCase(Locale.ROOT).contains(username)) {
            throw new RequestError(400, "Mật khẩu không được chứa tên tài khoản.");
        }
        if (password.chars().distinct().count() < 4) {
            throw new RequestError(400, "Mật khẩu quá đơn giản. Hãy dùng nhiều ký tự khác nhau.");
        }
    }

    private Properties profileOf(String username) throws IOException {
        Properties profile = profiles.read(username);
        return profile == null ? new Properties() : profile;
    }

    private Path passwordFile(String username) {
        return accounts.resolve(username + ".txt");
    }

    private boolean savePassword(Path account, String password, boolean replace) throws IOException, GeneralSecurityException {
        byte[] salt = randomBytes(16);
        Base64.Encoder encoder = Base64.getEncoder();
        String record = encoder.encodeToString(salt) + ":" + encoder.encodeToString(hash(password, salt));
        Path pending = Files.createTempFile(accounts, "account-", ".tmp");
        try {
            Files.writeString(pending, record);
            synchronized (accounts) {
                if (!replace && Files.exists(account)) return false;
                Files.move(pending, account, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return true;
            }
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private boolean verifyPassword(Path account, String password) throws IOException, GeneralSecurityException {
        if (!Files.exists(account)) {
            hash(password, new byte[16]);
            return false;
        }
        String[] record = Files.readString(account).strip().split(":", 2);
        if (record.length != 2) return false;
        Base64.Decoder decoder = Base64.getDecoder();
        return MessageDigest.isEqual(hash(password, decoder.decode(record[0])), decoder.decode(record[1]));
    }

    private static byte[] hash(String password, byte[] salt) throws GeneralSecurityException {
        PBEKeySpec key = new PBEKeySpec(password.toCharArray(), salt, 600_000, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(key).getEncoded();
        } finally {
            key.clearPassword();
        }
    }

    private void revokeSessions(String username, String keepToken) throws IOException {
        String keep = keepToken == null || keepToken.isEmpty() ? "" : hashToken(keepToken);
        sessions.entrySet().removeIf(entry -> entry.getValue().username().equals(username) && !entry.getKey().equals(keep));
        saveSessions();
    }

    private void loadSessions() throws IOException {
        if (!Files.isRegularFile(sessionFile)) return;
        Properties stored = new Properties();
        try (var reader = Files.newBufferedReader(sessionFile, StandardCharsets.UTF_8)) {
            stored.load(reader);
        }
        long now = now();
        for (String key : stored.stringPropertyNames()) {
            String[] value = stored.getProperty(key).split("\\|", 2);
            if (value.length == 2 && value[1].matches("[0-9]+") && Long.parseLong(value[1]) > now) {
                sessions.put(key, new Session(value[0], Long.parseLong(value[1])));
            }
        }
    }

    private synchronized void saveSessions() throws IOException {
        long now = now();
        sessions.entrySet().removeIf(entry -> entry.getValue().expiresAt() <= now);
        Properties stored = new Properties();
        sessions.forEach((key, session) -> stored.setProperty(key, session.username() + "|" + session.expiresAt()));
        Path pending = Files.createTempFile(sessionFile.getParent(), "sessions-", ".tmp");
        try {
            try (var writer = Files.newBufferedWriter(pending, StandardCharsets.UTF_8)) {
                stored.store(writer, null);
            }
            Files.move(pending, sessionFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private static String hashToken(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private byte[] randomBytes(int size) {
        byte[] bytes = new byte[size];
        random.nextBytes(bytes);
        return bytes;
    }

    private static long now() { return System.currentTimeMillis() / 1000; }
}
