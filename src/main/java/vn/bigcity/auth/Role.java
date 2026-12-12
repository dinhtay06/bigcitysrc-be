package vn.bigcity.auth;

import java.util.Locale;

/** Quyền trên cổng web. SUPPORT duyệt hồ sơ và trả lời ticket, ADMIN có toàn quyền. */
public enum Role {
    PLAYER, SUPPORT, ADMIN;

    public String key() {
        return name().toLowerCase(Locale.ROOT);
    }

    public boolean atLeast(Role other) {
        return ordinal() >= other.ordinal();
    }

    public static Role parse(String value) {
        for (Role role : values()) if (role.key().equals(value)) return role;
        return PLAYER;
    }
}
