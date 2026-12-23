package dev.feddi.federation.app;

import java.util.concurrent.TimeUnit;

/** Experimental delay-based concurrency control for one destination on one event loop. */
final class AdaptiveLimit {
    private static final long WINDOW = TimeUnit.MILLISECONDS.toNanos(500);
    private final int ceiling;
    private int limit;
    private long start;
    private long fastest = Long.MAX_VALUE;
    private long total;
    private int samples;
    private int queued;
    private int rejected;

    AdaptiveLimit(int ceiling, long now) {
        this.ceiling = ceiling;
        limit = Math.min(8, ceiling);
        start = now;
    }

    int limit() {
        return limit;
    }

    /** Only include admitted service time. Counting our own queue would cause positive feedback. */
    boolean record(long now, long elapsed, boolean waited, boolean overloaded) {
        samples++;
        total += elapsed;
        fastest = Math.min(fastest, elapsed);
        if (waited) {
            queued++;
        }
        if (overloaded) {
            rejected++;
        }
        long window = now - start;
        if (window < WINDOW) {
            return false;
        }
        // Little's law: estimate average concurrent calls beyond those needed at the best observed latency.
        double excess = (total - fastest * samples) / (double) window;
        if (rejected > 0) {
            limit = Math.max(1, limit / 2);
        } else if (samples >= 32) {
            if (excess > 1.5 && limit > 2) {
                limit--;
            } else if (excess < 0.75 && queued > 0 && limit < ceiling) {
                limit++;
            }
        }
        start = now;
        fastest = Long.MAX_VALUE;
        total = 0;
        samples = 0;
        queued = 0;
        rejected = 0;
        return true;
    }
}
