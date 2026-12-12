package vn.bigcity.validation;

import vn.bigcity.RequestError;

import java.net.URI;
import java.util.List;
import java.util.Map;

/** Kiểm tra dữ liệu biểu mẫu. Mọi thông báo lỗi nêu rõ trường cần sửa. */
public final class Forms {
    private Forms() {}

    public static String text(Map<String, String> form, String key, String label, int min, int max) {
        String value = clean(form.getOrDefault(key, ""));
        if (value.length() < min || value.length() > max) {
            throw new RequestError(400, min > 0
                    ? label + " cần từ " + min + " đến " + max + " ký tự."
                    : label + " tối đa " + max + " ký tự.");
        }
        return value;
    }

    public static String optional(Map<String, String> form, String key, String label, int max) {
        return text(form, key, label, 0, max);
    }

    public static String choice(Map<String, String> form, String key, String label, List<String> allowed) {
        String value = form.getOrDefault(key, "");
        if (!allowed.contains(value)) throw new RequestError(400, label + " không hợp lệ.");
        return value;
    }

    public static String email(Map<String, String> form, String key) {
        String value = optional(form, key, "Email", 120).toLowerCase(java.util.Locale.ROOT);
        if (!value.isEmpty() && !value.matches("[a-z0-9._%+-]+@[a-z0-9.-]+\\.[a-z]{2,}")) {
            throw new RequestError(400, "Email không hợp lệ.");
        }
        return value;
    }

    public static String httpsUrl(Map<String, String> form, String key, String label) {
        String value = optional(form, key, label, 500);
        if (value.isEmpty()) return value;
        try {
            URI uri = URI.create(value);
            if ("https".equals(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null) return value;
        } catch (IllegalArgumentException ignored) {
            // Báo lỗi bên dưới.
        }
        throw new RequestError(400, label + " phải là địa chỉ HTTPS hợp lệ.");
    }

    public static int integer(Map<String, String> form, String key, String label, int min, int max) {
        String value = form.getOrDefault(key, "");
        if (!value.matches("-?[0-9]{1,9}")) throw new RequestError(400, label + " phải là số.");
        int number = Integer.parseInt(value);
        if (number < min || number > max) throw new RequestError(400, label + " phải từ " + min + " đến " + max + ".");
        return number;
    }

    /** Bỏ ký tự điều khiển (trừ xuống dòng, tab) và khoảng trắng hai đầu. */
    public static String clean(String value) {
        return value.replace("\r\n", "\n").replaceAll("[\\p{Cc}&&[^\\n\\t]]", "").strip();
    }
}
