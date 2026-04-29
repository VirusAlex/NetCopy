package dev.netcopy.state;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkBitmapTest {

    @Test
    void freshBitmapHasNoBitsSet() {
        ChunkBitmap b = new ChunkBitmap(17);
        assertEquals(17, b.total());
        assertEquals(0, b.countDone());
        for (int i = 0; i < 17; i++) {
            assertFalse(b.get(i), "bit " + i + " should be unset");
        }
    }

    @Test
    void setIsIdempotent() {
        ChunkBitmap b = new ChunkBitmap(8);
        b.set(3);
        b.set(3);
        b.set(3);
        assertEquals(1, b.countDone());
        assertTrue(b.get(3));
    }

    @Test
    void countDoneTracksAllSetBits() {
        ChunkBitmap b = new ChunkBitmap(20);
        int[] toSet = {0, 1, 7, 8, 15, 16, 19};
        for (int idx : toSet) {
            b.set(idx);
        }
        assertEquals(toSet.length, b.countDone());
        for (int idx : toSet) {
            assertTrue(b.get(idx), "bit " + idx);
        }
    }

    @Test
    void getThrowsOnOutOfRange() {
        ChunkBitmap b = new ChunkBitmap(10);
        assertThrows(IndexOutOfBoundsException.class, () -> b.get(-1));
        assertThrows(IndexOutOfBoundsException.class, () -> b.get(10));
    }

    @Test
    void zeroChunkCountIsLegal() {
        ChunkBitmap b = new ChunkBitmap(0);
        assertEquals(0, b.total());
        assertEquals(0, b.countDone());
        assertThrows(IndexOutOfBoundsException.class, () -> b.get(0));
    }

    @Test
    void flushRequiresBoundFile() {
        ChunkBitmap b = new ChunkBitmap(4);
        b.set(1);
        assertThrows(IllegalStateException.class, b::flush);
    }

    @Test
    void roundTrip_chunkCountMultipleOf8(@TempDir Path tmp) {
        Path file = tmp.resolve("chunks.bitmap");
        // Pre-create the file at correct size, since load() requires it (fresh sidecars do this
        // in FileSidecarStore.createFresh).
        primeFile(file, 16);

        ChunkBitmap b = new ChunkBitmap(128, file);
        b.set(0);
        b.set(63);
        b.set(64);
        b.set(127);
        b.flush();

        ChunkBitmap loaded = ChunkBitmap.load(file, 128);
        assertEquals(128, loaded.total());
        assertTrue(loaded.get(0));
        assertTrue(loaded.get(63));
        assertTrue(loaded.get(64));
        assertTrue(loaded.get(127));
        assertEquals(4, loaded.countDone());
    }

    @Test
    void roundTrip_chunkCountNotMultipleOf8(@TempDir Path tmp) {
        Path file = tmp.resolve("chunks.bitmap");
        primeFile(file, 2); // ceil(13/8) = 2

        ChunkBitmap b = new ChunkBitmap(13, file);
        b.set(0);
        b.set(7);
        b.set(8);
        b.set(12);
        b.flush();

        ChunkBitmap loaded = ChunkBitmap.load(file, 13);
        assertEquals(13, loaded.total());
        assertEquals(4, loaded.countDone());
        assertTrue(loaded.get(0));
        assertTrue(loaded.get(7));
        assertTrue(loaded.get(8));
        assertTrue(loaded.get(12));
        assertFalse(loaded.get(1));
        assertFalse(loaded.get(11));
    }

    @Test
    void roundTrip_singleChunk(@TempDir Path tmp) {
        Path file = tmp.resolve("chunks.bitmap");
        primeFile(file, 1);

        ChunkBitmap b = new ChunkBitmap(1, file);
        b.set(0);
        b.flush();

        ChunkBitmap loaded = ChunkBitmap.load(file, 1);
        assertTrue(loaded.get(0));
        assertEquals(1, loaded.countDone());
    }

    @Test
    void loadDetectsSizeMismatch(@TempDir Path tmp) {
        Path file = tmp.resolve("chunks.bitmap");
        primeFile(file, 4);
        assertThrows(IllegalStateException.class, () -> ChunkBitmap.load(file, 13));
    }

    @Test
    void concurrentSetIsRaceFree(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("chunks.bitmap");
        int chunks = 1024;
        primeFile(file, (chunks + 7) >>> 3);
        ChunkBitmap b = new ChunkBitmap(chunks, file);

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger failures = new AtomicInteger();
        try {
            for (int t = 0; t < threads; t++) {
                final int from = (chunks / threads) * t;
                final int to = (t == threads - 1) ? chunks : from + (chunks / threads);
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = from; i < to; i++) {
                            b.set(i);
                        }
                    } catch (Exception e) {
                        failures.incrementAndGet();
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(0, failures.get());
        assertEquals(chunks, b.countDone());
        b.flush();
        ChunkBitmap loaded = ChunkBitmap.load(file, chunks);
        assertEquals(chunks, loaded.countDone());
    }

    /** Creates {@code file} with the given number of zero bytes so {@link ChunkBitmap#load} accepts it. */
    private static void primeFile(Path file, int size) {
        try {
            Files.write(file, new byte[size]);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
