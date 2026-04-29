package dev.netcopy.hash;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HashCacheTest {

    private static byte[] hash(int seed) {
        byte[] h = new byte[16];
        for (int i = 0; i < 16; i++) h[i] = (byte) (seed + i);
        return h;
    }

    @Test
    void hitWhenSizeAndMtimeMatch() {
        HashCache cache = new HashCache();
        Path p = Paths.get("/tmp/file.bin");
        byte[] h = hash(1);
        cache.put(p, 100L, 1700000000L, h);

        byte[] got = cache.get(p, 100L, 1700000000L);
        assertArrayEquals(h, got);
    }

    @Test
    void missWhenSizeDiffers() {
        HashCache cache = new HashCache();
        Path p = Paths.get("/tmp/file.bin");
        cache.put(p, 100L, 1700000000L, hash(1));
        assertNull(cache.get(p, 101L, 1700000000L));
    }

    @Test
    void missWhenMtimeDiffers() {
        HashCache cache = new HashCache();
        Path p = Paths.get("/tmp/file.bin");
        cache.put(p, 100L, 1700000000L, hash(1));
        assertNull(cache.get(p, 100L, 1700000001L));
    }

    @Test
    void missWhenAbsent() {
        HashCache cache = new HashCache();
        assertNull(cache.get(Paths.get("/nope"), 0L, 0L));
    }

    @Test
    void putReplacesExistingEntry() {
        HashCache cache = new HashCache();
        Path p = Paths.get("/tmp/file.bin");
        cache.put(p, 100L, 1700000000L, hash(1));
        cache.put(p, 200L, 1700000099L, hash(2));

        assertNull(cache.get(p, 100L, 1700000000L));
        assertArrayEquals(hash(2), cache.get(p, 200L, 1700000099L));
    }

    @Test
    void invalidateRemovesEntry() {
        HashCache cache = new HashCache();
        Path p = Paths.get("/tmp/file.bin");
        cache.put(p, 100L, 1700000000L, hash(1));
        cache.invalidate(p);
        assertNull(cache.get(p, 100L, 1700000000L));
    }

    @Test
    void invalidateAbsentIsSilent() {
        new HashCache().invalidate(Paths.get("/nope"));
    }

    @Test
    void putDefensivelyCopiesHash() {
        HashCache cache = new HashCache();
        Path p = Paths.get("/tmp/file.bin");
        byte[] h = hash(7);
        cache.put(p, 1L, 2L, h);
        h[0] = 0;
        h[1] = 0;
        byte[] got = cache.get(p, 1L, 2L);
        assertArrayEquals(hash(7), got);
    }

    @Test
    void getDefensivelyCopiesHash() {
        HashCache cache = new HashCache();
        Path p = Paths.get("/tmp/file.bin");
        cache.put(p, 1L, 2L, hash(7));
        byte[] got1 = cache.get(p, 1L, 2L);
        byte[] got2 = cache.get(p, 1L, 2L);
        assertNotSame(got1, got2);
        got1[0] = 99;
        assertArrayEquals(hash(7), got2);
    }

    @Test
    void concurrentPutsAndGetsAreSafe() throws InterruptedException {
        HashCache cache = new HashCache();
        int threads = 8;
        int iters = 2_000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger errors = new AtomicInteger();

        for (int t = 0; t < threads; t++) {
            final int seed = t;
            pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < iters; i++) {
                        Path p = Paths.get("/tmp/" + (seed * iters + i));
                        byte[] h = hash(seed + i);
                        cache.put(p, i, i, h);
                        byte[] got = cache.get(p, i, i);
                        if (got == null) errors.incrementAndGet();
                        cache.invalidate(p);
                    }
                } catch (Throwable e) {
                    errors.incrementAndGet();
                }
            });
        }
        start.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
        assertTrue(errors.get() == 0, "errors during concurrent ops: " + errors.get());
    }
}
