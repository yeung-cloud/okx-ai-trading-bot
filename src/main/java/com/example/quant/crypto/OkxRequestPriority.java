package com.example.quant.crypto;

/** Scheduling hint only. It confers no credentials, order permission, or rate-limit exemption. */
public final class OkxRequestPriority implements AutoCloseable {
    private static final ThreadLocal<Boolean> PROTECTING = new ThreadLocal<>();
    private final boolean installed;

    private OkxRequestPriority(boolean protecting) {
        installed = protecting && !Boolean.TRUE.equals(PROTECTING.get());
        if (installed) PROTECTING.set(true);
    }

    public static OkxRequestPriority protection(boolean enabled) { return new OkxRequestPriority(enabled); }

    public static boolean protecting() { return Boolean.TRUE.equals(PROTECTING.get()); }

    static boolean urgent(String path,boolean post) {
        if (protecting()) return true;
        if (!post || path == null) return false;
        return switch (path) {
            case "/api/v5/trade/close-position", "/api/v5/trade/cancel-order", "/api/v5/trade/cancel-batch-orders",
                 "/api/v5/trade/cancel-algos", "/api/v5/trade/amend-algos", "/api/v5/trade/order-algo" -> true;
            default -> false;
        };
    }

    @Override public void close() {
        if (installed) PROTECTING.remove();
    }
}
