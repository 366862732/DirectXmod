package com.xgdt.dx11.glcompat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Small logging facade so every shim shares one tag and rate-limits repeats. */
public final class GlCompatLog {
    public static final Logger LOGGER = LoggerFactory.getLogger("gl4dx11-glcompat");

    private static final int MAX_UNIQUE_WARNINGS = 256;
    private static final java.util.Set<String> warned =
        java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

    private GlCompatLog() {
    }

    public static void info(String message, Object... args) {
        LOGGER.info("[glcompat] " + message, args);
    }

    public static void warn(String message, Object... args) {
        LOGGER.warn("[glcompat] " + message, args);
    }

    /**
     * Logs a warning once per unique key. Unsupported-GL-call warnings can
     * otherwise repeat thousands of times per frame for a broken mod.
     */
    public static void warnOnce(String key, String message, Object... args) {
        if (warned.size() < MAX_UNIQUE_WARNINGS && warned.add(key)) {
            LOGGER.warn("[glcompat] " + message, args);
        }
    }

    /** Logs an informational line once per unique key (bounded like warnOnce). */
    public static void infoOnce(String key, String message, Object... args) {
        if (warned.size() < MAX_UNIQUE_WARNINGS && warned.add("info:" + key)) {
            LOGGER.info("[glcompat] " + message, args);
        }
    }

    /** Test hook. */
    public static void resetForTest() {
        warned.clear();
    }
}
