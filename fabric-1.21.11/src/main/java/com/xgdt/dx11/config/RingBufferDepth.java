package com.xgdt.dx11.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Slot count for vanilla's {@code MappableRingBuffer}.
 *
 * <p>Vanilla hardcodes three buffers and waits on the fence of the slot it is
 * about to reuse. A frame that fills the ring faster than the GPU retires
 * those fences stalls the render thread; one extra slot gives the command
 * stream room to run ahead without changing any rendering semantics. The
 * value is clamped and can be tuned with {@code -Dgl4dx11.ringBuffers=N}
 * (2..8).</p>
 */
public final class RingBufferDepth {
    private static final Logger LOGGER = LoggerFactory.getLogger("gl4dx11");

    public static final String PROPERTY = "gl4dx11.ringBuffers";
    private static final int DEFAULT = 4;
    private static final int MIN = 2;
    private static final int MAX = 8;

    private static final int DEPTH = resolve();

    private RingBufferDepth() {
    }

    /** The number of slots each mappable ring buffer allocates. */
    public static int depth() {
        return DEPTH;
    }

    private static int resolve() {
        String raw = System.getProperty(PROPERTY, "").trim();
        if (raw.isEmpty()) {
            return DEFAULT;
        }
        try {
            int value = Integer.parseInt(raw);
            if (value < MIN || value > MAX) {
                LOGGER.warn(
                    "[dx11] Ignoring -D{}={} (expected {}..{}); using {}",
                    PROPERTY, raw, MIN, MAX, DEFAULT);
                return DEFAULT;
            }
            LOGGER.info("[dx11] MappableRingBuffer depth set to {}", value);
            return value;
        } catch (NumberFormatException e) {
            LOGGER.warn(
                "[dx11] Ignoring invalid -D{}={} (expected {}..{}); using {}",
                PROPERTY, raw, MIN, MAX, DEFAULT);
            return DEFAULT;
        }
    }
}
