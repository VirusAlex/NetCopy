package dev.netcopy.transfer;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class ThroughputMeterTest {

    /**
     * Builds a meter with an injectable clock via the package-private test constructor.
     * Reflection keeps us honest: even if some future refactor accidentally bumps that
     * constructor's visibility we still rely on the documented frozen API of the class.
     */
    private static ThroughputMeter newMeterWithClock(LongSupplier clockMs) {
        try {
            Constructor<ThroughputMeter> ctor =
                ThroughputMeter.class.getDeclaredConstructor(LongSupplier.class);
            ctor.setAccessible(true);
            return ctor.newInstance(clockMs);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Test seam constructor missing", e);
        }
    }

    @Test
    void publicApiIsFrozen() throws Exception {
        // Sanity: contract surface from interfaces.md must exist exactly as advertised.
        assertNotNull(ThroughputMeter.class.getConstructor());
        assertNotNull(ThroughputMeter.class.getMethod("onBytes", long.class));
        assertNotNull(ThroughputMeter.class.getMethod("currentBps"));
        assertNotNull(ThroughputMeter.class.getMethod("avgBps"));
        assertNotNull(ThroughputMeter.class.getMethod("durationMs"));
        assertNotNull(ThroughputMeter.class.getMethod("reset"));
    }

    @Test
    void freshMeterReturnsZeros() {
        ThroughputMeter m = new ThroughputMeter();
        assertEquals(0L, m.currentBps());
        assertEquals(0L, m.avgBps());
        assertEquals(0L, m.durationMs());
    }

    @Test
    void avgBpsOverTenSecondsAtHundredMBPerSec() {
        // 1 GB total in 10 seconds => 100 MB/s. We feed it in 100 chunks of 10 MB each, one
        // per simulated 100 ms tick, then assert avgBps = ~100 MB/s.
        AtomicLong now = new AtomicLong(1_000_000L);
        ThroughputMeter m = newMeterWithClock(now::get);

        long chunk = 10L * 1024 * 1024; // 10 MB
        for (int i = 0; i < 100; i++) {
            m.onBytes(chunk);
            now.addAndGet(100L); // advance 100 ms per chunk
        }
        // duration = lastMillis - startMillis (since v0.2.4 the meter uses the timestamp of
        // the LAST onBytes call rather than wall-clock now, so avg doesn't decay during
        // the post-pull verify phase). 100 chunks at start, start+100, … start+9900 →
        // duration = 9900 ms, total bytes = 1 GB → avg slightly above 100 MB/s, still
        // within the test's 10 % tolerance.
        long expected = 100L * 1024 * 1024; // 100 MB/s
        long avg = m.avgBps();
        long delta = Math.abs(avg - expected);
        assertTrue(delta * 100 / expected <= 10,
            "avgBps=" + avg + " expected ~" + expected + " (within 10%)");
        assertEquals(9_900L, m.durationMs());
    }

    @Test
    void currentBpsReactsToBurstAfterIdle() {
        // After 5 s of idle, push 100 MB across the next 1 second. currentBps should
        // see ~100 MB/s, not 0. We simulate the burst as 10 sub-chunks of 10 MB across
        // 100 ms intervals so all of them stay inside the 1-second window.
        AtomicLong now = new AtomicLong(2_000_000L);
        ThroughputMeter m = newMeterWithClock(now::get);

        // Initial activity then a long quiet period.
        m.onBytes(50L * 1024 * 1024);
        now.addAndGet(5_000L); // 5 s pause

        // currentBps must have decayed to 0 (window is empty).
        assertEquals(0L, m.currentBps(), "after 5s idle window should be empty");

        // Burst: 100 MB across the trailing ~1 s. We push 10 chunks of 10 MB at clock
        // offsets 0, 100, 200, ..., 900 ms relative to the burst start, then read
        // currentBps() immediately. All 10 samples sit within the trailing 1-second
        // window (cutoff = now - 1000 = -100, so the oldest sample at offset 0 stays).
        long burstChunk = 10L * 1024 * 1024;
        for (int i = 0; i < 10; i++) {
            m.onBytes(burstChunk);
            if (i < 9) {
                now.addAndGet(100L);
            }
        }

        long current = m.currentBps();
        long expected = 100L * 1024 * 1024;
        long delta = Math.abs(current - expected);
        assertTrue(delta * 100 / expected <= 10,
            "currentBps=" + current + " expected ~" + expected + " (within 10%)");
    }

    @Test
    void currentBpsDecaysToZeroAfterWindowExpires() {
        AtomicLong now = new AtomicLong(0L);
        ThroughputMeter m = newMeterWithClock(now::get);

        m.onBytes(10L * 1024 * 1024);
        // Within window: current > 0.
        assertTrue(m.currentBps() > 0L);

        // Advance past the window and read again.
        now.addAndGet(2_000L);
        assertEquals(0L, m.currentBps(), "samples older than window must be evicted");
    }

    @Test
    void resetClearsAllState() {
        AtomicLong now = new AtomicLong(0L);
        ThroughputMeter m = newMeterWithClock(now::get);

        m.onBytes(123L);
        now.addAndGet(500L);
        m.onBytes(456L);

        assertTrue(m.currentBps() > 0L);
        assertTrue(m.avgBps() > 0L);
        assertTrue(m.durationMs() > 0L);

        m.reset();

        assertEquals(0L, m.currentBps());
        assertEquals(0L, m.avgBps());
        assertEquals(0L, m.durationMs());

        // After reset, the meter should behave like a fresh instance.
        m.onBytes(1_000L);
        assertEquals(1_000L, total(m));
    }

    @Test
    void avgBpsIsZeroWhenDurationIsZero() {
        AtomicLong now = new AtomicLong(0L);
        ThroughputMeter m = newMeterWithClock(now::get);
        m.onBytes(1_000L); // first onBytes sets startMillis = now
        // No clock advance => durationMs stays 0 => avgBps must be 0 (avoid div-by-zero).
        assertEquals(0L, m.durationMs());
        assertEquals(0L, m.avgBps());
    }

    @Test
    void onBytesRejectsNegative() {
        ThroughputMeter m = new ThroughputMeter();
        assertThrows(IllegalArgumentException.class, () -> m.onBytes(-1L));
    }

    @Test
    void onBytesZeroIsNoOp() {
        AtomicLong now = new AtomicLong(0L);
        ThroughputMeter m = newMeterWithClock(now::get);
        m.onBytes(0L);
        // Must not start the duration timer.
        now.addAndGet(1_000L);
        assertEquals(0L, m.durationMs());
        assertEquals(0L, m.avgBps());
    }

    @Test
    void concurrentInvocationsDoNotLoseBytes() throws Exception {
        // Many threads pumping bytes into the same meter. We verify the cumulative total
        // equals the sum of every recorded onBytes() call. We use the real wall clock
        // so durationMs() makes sense, but we only assert on the total-bytes invariant.
        ThroughputMeter m = new ThroughputMeter();

        final int threads = 8;
        final int updatesPerThread = 10_000;
        final long bytesPerUpdate = 1_024L;
        final long expectedTotal = (long) threads * updatesPerThread * bytesPerUpdate;

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < updatesPerThread; i++) {
                        m.onBytes(bytesPerUpdate);
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(30, TimeUnit.SECONDS), "concurrent test did not finish in time");
        pool.shutdown();
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));

        assertEquals(expectedTotal, total(m));
    }

    /**
     * Reads the {@code totalBytes} private field for cross-check assertions. Going through
     * reflection (rather than adding a test-only getter to production code) keeps the
     * frozen public API surface untouched.
     */
    private static long total(ThroughputMeter m) {
        try {
            var f = ThroughputMeter.class.getDeclaredField("totalBytes");
            f.setAccessible(true);
            synchronized (m) {
                return f.getLong(m);
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
