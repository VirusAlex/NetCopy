package dev.netcopy.metrics;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Bounded ring-buffered duration accumulator. Each {@link #record(long)} appends a sample
 * (in nanoseconds) into a fixed-size array; {@link #snapshot()} returns mean / p50 / p95 / max
 * over whatever's currently in the buffer (up to {@link #CAPACITY} most-recent samples).
 *
 * <p>This is intentionally simple — no exponentially-decaying reservoir, no HDR histogram, no
 * extra dependency. Chunks complete on the order of seconds and there are at most ~hundreds of
 * them per active transfer, so a 256-slot ring covers more than the entire transfer for our
 * use cases. When the buffer wraps, percentiles describe the recent past, which is what we
 * want for "where is the bottleneck right now" diagnostics.
 *
 * <p>Thread-safe via a single intrinsic lock — concurrent {@code record()} calls are
 * serialised, but each recording is just an array store + counter increment so the lock is
 * uncontended in practice (chunk completions are seconds apart).
 */
public final class DurationStats {

    /** Maximum number of recent samples kept in the ring. */
    public static final int CAPACITY = 256;

    private final long[] samples = new long[CAPACITY];
    private int next;        // insertion point modulo CAPACITY
    private int filled;      // number of valid entries (clamped at CAPACITY)
    private long sumNanos;
    private long maxNanos;
    private long count;

    /** Records one sample. Negative values are clamped to 0 (defensive — clock skew etc.). */
    public synchronized void record(long nanos) {
        if (nanos < 0) nanos = 0;
        // When we overwrite a slot in the ring, subtract its old value from the running sum so
        // the mean reflects only what's still in the window.
        if (filled == CAPACITY) {
            sumNanos -= samples[next];
        } else {
            filled++;
        }
        samples[next] = nanos;
        next = (next + 1) % CAPACITY;
        sumNanos += nanos;
        if (nanos > maxNanos) maxNanos = nanos;
        count++;
    }

    /** Total number of {@link #record(long)} calls since construction (NOT bounded by CAPACITY). */
    public synchronized long totalCount() {
        return count;
    }

    /**
     * Snapshot as a JSON-friendly {@link Map}: {@code count, meanMs, p50Ms, p95Ms, maxMs}. All
     * times are in milliseconds (rounded). Returns zeros for an empty stats object so the UI
     * doesn't have to special-case it.
     */
    public synchronized Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", count);
        if (filled == 0) {
            out.put("meanMs", 0L);
            out.put("p50Ms",  0L);
            out.put("p95Ms",  0L);
            out.put("maxMs",  0L);
            return out;
        }
        long[] copy = new long[filled];
        System.arraycopy(samples, 0, copy, 0, filled);
        Arrays.sort(copy);
        long mean = sumNanos / filled;
        long p50 = copy[(int) ((filled * 50L - 1) / 100L)];
        long p95 = copy[(int) ((filled * 95L - 1) / 100L)];
        out.put("meanMs", nanosToMs(mean));
        out.put("p50Ms",  nanosToMs(p50));
        out.put("p95Ms",  nanosToMs(p95));
        out.put("maxMs",  nanosToMs(maxNanos));
        return out;
    }

    private static long nanosToMs(long n) {
        return Math.round(n / 1_000_000.0);
    }
}
