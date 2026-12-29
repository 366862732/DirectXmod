package com.xgdt.dx11.glcompat.state;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * GL error queue semantics: errors are recorded in order and
 * {@code glGetError} pops the oldest. The queue is capped so a mod ignoring
 * errors cannot grow memory without bound.
 */
public final class GLError {
    public static final int NO_ERROR = 0;
    public static final int INVALID_ENUM = 0x0500;
    public static final int INVALID_VALUE = 0x0501;
    public static final int INVALID_OPERATION = 0x0502;
    public static final int STACK_OVERFLOW = 0x0503;
    public static final int STACK_UNDERFLOW = 0x0504;
    public static final int OUT_OF_MEMORY = 0x0505;

    private static final int CAP = 64;
    private static final Deque<Integer> errors = new ArrayDeque<>();

    private GLError() {
    }

    public static synchronized void raise(int error) {
        if (errors.size() < CAP) {
            errors.addLast(error);
        }
    }

    public static synchronized int pop() {
        return errors.isEmpty() ? NO_ERROR : errors.pollFirst();
    }

    /** Test hook. */
    public static synchronized void clear() {
        errors.clear();
    }
}
