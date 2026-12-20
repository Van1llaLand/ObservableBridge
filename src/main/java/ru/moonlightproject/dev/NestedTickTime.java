package ru.moonlightproject.dev;

import java.util.Arrays;

/** Per-tick-thread accounting of measured children, with no allocation at ordinary nesting depths. */
final class NestedTickTime {
    private long[] childNanos = new long[4];
    private int depth;

    void begin() {
        if (depth == childNanos.length) childNanos = Arrays.copyOf(childNanos, depth * 2);
        childNanos[depth++] = 0L;
    }

    long end(long inclusiveNanos) {
        long elapsed = Math.max(0L, inclusiveNanos);
        if (depth == 0) return elapsed;
        long children = childNanos[--depth];
        if (depth > 0) {
            long previous = childNanos[depth - 1];
            childNanos[depth - 1] = Math.min(Long.MAX_VALUE - elapsed, previous) + elapsed;
        }
        return Math.max(0L, elapsed - children);
    }
}
