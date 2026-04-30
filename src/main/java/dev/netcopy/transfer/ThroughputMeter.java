package dev.netcopy.transfer;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.function.LongSupplier;

/**
 * Measures byte throughput for a transfer.
 *
 * <p>Provides two views:
 * <ul>
 *     <li>{@link #currentBps()} &mdash; recent throughput over a ~1 second sliding window.
 *         Implemented as a sum of bytes recorded via {@link #onBytes(long)} whose timestamp
 *         falls within the last second; samples older than the window are evicted lazily.</li>
 *     <li>{@link #avgBps()} &mdash; cumulative average since the first {@code onBytes} call
 *         (or the most recent {@link #reset()}).</li>
 * </ul>
 *
 * <p>The class is thread-safe via simple {@code synchronized} methods. The expected update
 * frequency is one call per chunk (chunks are several MB), so the lock is not a bottleneck.
 *
 * <p>This class belongs to the {@code dev.netcopy.transfer} package and is one of the few
 * pieces of the transfer subsystem that has no I/O dependencies &mdash; it is a pure
 * accounting helper used by callers such as the chunk worker / progress publisher.
 */
public final class ThroughputMeter {

    /** Sliding window length used by {@link #currentBps()}, in milliseconds. */
    static final long WINDOW_MS = 1_000L;

    private final LongSupplier clockMs;

    /** Samples within the last {@link #WINDOW_MS}. Ordered oldest-to-newest. */
    private final Deque<Sample> window = new ArrayDeque<>();

    /** Sum of bytes currently held in {@link #window}; mirrors deque to avoid O(n) scans. */
    private long windowBytes;

    /** Total bytes since first {@link #onBytes(long)} or last {@link #reset()}. */
    private long totalBytes;

    /** Timestamp of the very first {@link #onBytes(long)} call, or {@code -1} if none yet. */
    private long startMillis = -1L;

    /** Timestamp of the most recent {@link #onBytes(long)} call, or {@code -1} if none. */
    private long lastMillis = -1L;

    /** Production constructor &mdash; uses {@link System#currentTimeMillis()} as the clock. */
    public ThroughputMeter() {
        this(System::currentTimeMillis);
    }

    /**
     * Test seam: inject a custom clock supplier (e.g. a mutable {@code AtomicLong::get}).
     * Package-private on purpose &mdash; the public API stays as documented in
     * {@code tasks/contracts/interfaces.md}.
     */
    ThroughputMeter(LongSupplier clockMs) {
        this.clockMs = clockMs;
    }

    /**
     * Records that {@code bytes} bytes have been transferred at "now". Negative values are
     * rejected; zero is a no-op (does not start the duration timer).
     */
    public synchronized void onBytes(long bytes) {
        if (bytes < 0L) {
            throw new IllegalArgumentException("bytes must be >= 0, got " + bytes);
        }
        if (bytes == 0L) {
            return;
        }
        long now = clockMs.getAsLong();
        if (startMillis < 0L) {
            startMillis = now;
        }
        lastMillis = now;
        totalBytes += bytes;
        window.addLast(new Sample(now, bytes));
        windowBytes += bytes;
        evictOldUnsafe(now);
    }

    /**
     * Current throughput in bytes/second over the trailing {@link #WINDOW_MS} window.
     * Returns 0 if no samples are present in the window (e.g. before any {@code onBytes}
     * call, or after a long pause).
     */
    public synchronized long currentBps() {
        if (startMillis < 0L) {
            return 0L;
        }
        long now = clockMs.getAsLong();
        evictOldUnsafe(now);
        if (window.isEmpty()) {
            return 0L;
        }
        // Bytes-per-second over a 1-second window equals the sum of bytes in the window
        // (since the window length is exactly 1 second). If WINDOW_MS ever changes, scale
        // accordingly. We multiply explicitly to keep the formula honest.
        return Math.multiplyExact(windowBytes, 1_000L) / WINDOW_MS;
    }

    /**
     * Cumulative average throughput in bytes/second since the first {@code onBytes} (or last
     * {@link #reset()}). Returns 0 if no bytes have been recorded yet, or if the elapsed
     * duration is zero (which can happen when several updates land in the same millisecond).
     */
    public synchronized long avgBps() {
        long ms = durationMsUnsafe();
        if (ms <= 0L || totalBytes == 0L) {
            return 0L;
        }
        return Math.multiplyExact(totalBytes, 1_000L) / ms;
    }

    /**
     * Milliseconds elapsed between the first {@code onBytes} and "now". Returns 0 if
     * no bytes have been recorded.
     */
    public synchronized long durationMs() {
        return durationMsUnsafe();
    }

    /** Resets all state. After this, the meter behaves as a freshly constructed instance. */
    public synchronized void reset() {
        window.clear();
        windowBytes = 0L;
        totalBytes = 0L;
        startMillis = -1L;
        lastMillis = -1L;
    }

    // ---- internals -------------------------------------------------------

    private long durationMsUnsafe() {
        if (startMillis < 0L) {
            return 0L;
        }
        // Use lastMillis (timestamp of most recent onBytes) rather than wall clock now, so
        // avgBps reflects "rate during active byte flow" rather than "rate including idle
        // periods". Without this, the post-pull verify phase (~80–160 s on multi-GiB files
        // where no bytes arrive but the meter keeps ticking) makes avg drop visibly even
        // though we already have the bytes. lastMillis ≥ startMillis once any bytes have
        // been recorded; if none have, the early-return at the top covers us.
        long t = (lastMillis > 0L) ? lastMillis : clockMs.getAsLong();
        long ms = t - startMillis;
        return Math.max(ms, 0L);
    }

    private void evictOldUnsafe(long now) {
        long cutoff = now - WINDOW_MS;
        while (!window.isEmpty() && window.peekFirst().timestampMs() <= cutoff) {
            Sample old = window.pollFirst();
            windowBytes -= old.bytes();
        }
        // Defensive: floating-point would not apply, but keep the invariant tight.
        if (window.isEmpty()) {
            windowBytes = 0L;
        }
    }

    private record Sample(long timestampMs, long bytes) {}
}
