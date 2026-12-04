package com.sujistudy.auth;

public final class UserContext {

    private static final ThreadLocal<Long> CURRENT = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> OWN_KEY_REQUIRED = new ThreadLocal<>();

    private UserContext() {
    }

    public static void set(Long userId) {
        set(userId, false);
    }

    public static void set(Long userId, boolean ownKeyRequired) {
        if (userId == null) {
            clear();
        } else {
            CURRENT.set(userId);
            if (ownKeyRequired) {
                OWN_KEY_REQUIRED.set(true);
            } else {
                OWN_KEY_REQUIRED.remove();
            }
        }
    }

    public static Long current() {
        return CURRENT.get();
    }

    public static boolean requiresOwnKey() {
        return Boolean.TRUE.equals(OWN_KEY_REQUIRED.get());
    }

    public static Long require() {
        Long userId = current();
        if (userId == null) {
            throw new IllegalStateException("缺少当前用户");
        }
        return userId;
    }

    public static void clear() {
        CURRENT.remove();
        OWN_KEY_REQUIRED.remove();
    }
}
