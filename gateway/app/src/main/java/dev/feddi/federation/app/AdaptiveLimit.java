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
    private double rateBeforeProbe;
    private int cooldown;
    private int saturatedWindows;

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
        adjust(excess, samples / (double) window);
        start = now;
        fastest = Long.MAX_VALUE;
        total = 0;
        samples = 0;
        queued = 0;
        rejected = 0;
        return true;
    }

    private void adjust(double excess, double rate) {
        if (rejected > 0) {
            limit = Math.max(1, limit / 2);
            cooldown = 4;
            rateBeforeProbe = 0;
            saturatedWindows = 0;
            return;
        }
        if (cooldown > 0) {
            cooldown--;
        }
        if (rateBeforeProbe > 0) {
            // A bigger queue of active requests is only useful if it increases completions.
            if (samples < 32 || rate < rateBeforeProbe * 1.05) {
                limit--;
                cooldown = 4;
            }
            rateBeforeProbe = 0;
            saturatedWindows = 0;
            return;
        }
        // A slow but consistent service may need more parallelism. Distinguish that case
        // from a short best time with high inflation under contention.
        boolean inflated = total > 3.0 * fastest * samples;
        boolean saturated = samples >= 32 && queued >= 0.05 * samples && !inflated;
        saturatedWindows = saturated ? saturatedWindows + 1 : 0;
        if (samples < 32) {
            return;
        }
        if (saturated) {
            if (saturatedWindows >= 2 && cooldown == 0 && limit < ceiling) {
                rateBeforeProbe = rate;
                limit++;
            }
        } else if (inflated && excess > 1.5 && limit > 2) {
            limit--;
        } else if (excess < 0.75 && queued > 0 && cooldown == 0 && limit < ceiling) {
            limit++;
        }
    }
}
