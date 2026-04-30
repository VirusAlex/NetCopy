package dev.netcopy.transfer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.netcopy.hash.HashMismatchException;
import dev.netcopy.hash.Xxh3Hasher;
import dev.netcopy.progress.InMemoryProgressBus;
import dev.netcopy.progress.ProgressBus;
import dev.netcopy.progress.ProgressEvent;
import dev.netcopy.state.FileSidecarStore;
import dev.netcopy.state.Sidecar;
import dev.netcopy.state.SidecarStore;
import dev.netcopy.state.SidecarStore.Chunk;
import dev.netcopy.state.SidecarStore.FileMeta;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkWorkerTest {

    private static final String TRANSFER_ID = "t-123";
    private static final String MANIFEST_ID = "m-abc";
    private static final String FILE_ID = "f-1";
    private static final long FILE_SIZE = 32L;
    private static final long CHUNK_OFFSET = 0L;
    private static final long CHUNK_LEN = 16L;

    /**
     * Builds a sidecar with a single chunk of {@code CHUNK_LEN} bytes at offset 0.
     */
    private Sidecar newSidecar(Path tmp) {
        SidecarStore store = new FileSidecarStore();
        Path target = tmp.resolve("payload.bin");
        List<Chunk> plan = List.of(new Chunk(0, CHUNK_OFFSET, CHUNK_LEN),
            new Chunk(1, CHUNK_LEN, FILE_SIZE - CHUNK_LEN));
        FileMeta source = new FileMeta("payload.bin", FILE_SIZE, 1_000_000L, null);
        return store.createOrOpen(target, FILE_SIZE, plan, source);
    }

    @Test
    void successOnFirstTry(@TempDir Path tmp) throws Exception {
        SidecarStore store = new FileSidecarStore();
        Sidecar sidecar = newSidecar(tmp);
        InMemoryProgressBus bus = new InMemoryProgressBus();
        List<ProgressEvent> events = new ArrayList<>();
        bus.subscribe(TRANSFER_ID, events::add);
        ThroughputMeter meter = new ThroughputMeter();

        byte[] payload = repeating((byte) 0x42, (int) CHUNK_LEN);
        byte[] expectedHash = xxh3(payload);

        CountingPuller puller = new CountingPuller((mid, fid, off, len, ch) -> {
            assertEquals(MANIFEST_ID, mid);
            assertEquals(FILE_ID, fid);
            assertEquals(CHUNK_OFFSET, off);
            assertEquals(CHUNK_LEN, len);
            ch.write(ByteBuffer.wrap(payload), off);
            return expectedHash;
        });

        ChunkWorker worker = new ChunkWorker(puller, store, bus, meter, TRANSFER_ID, MANIFEST_ID);
        worker.execute(sidecar, FILE_ID, 0);

        assertEquals(1, puller.calls.get());
        assertTrue(sidecar.bitmap().get(0), "chunk 0 should be marked done");
        assertEquals(CHUNK_LEN, totalBytes(events));
        assertEquals(1, events.size());
        ProgressEvent.ChunkCompleted ev = (ProgressEvent.ChunkCompleted) events.get(0);
        assertEquals(TRANSFER_ID, ev.transferId());
        assertEquals(FILE_ID, ev.fileId());
        assertEquals(0, ev.chunkIdx());
        assertEquals(CHUNK_LEN, ev.bytes());

        // verify partial actually contains the bytes at the right offset
        byte[] readBack = new byte[(int) CHUNK_LEN];
        sidecar.channel().read(ByteBuffer.wrap(readBack), CHUNK_OFFSET);
        assertArrayEquals(payload, readBack);

        store.close(sidecar);
    }

    @Test
    void retriesOnIoExceptionThenSucceeds(@TempDir Path tmp) throws Exception {
        SidecarStore store = new FileSidecarStore();
        Sidecar sidecar = newSidecar(tmp);
        InMemoryProgressBus bus = new InMemoryProgressBus();
        List<ProgressEvent> events = new ArrayList<>();
        bus.subscribe(TRANSFER_ID, events::add);
        ThroughputMeter meter = new ThroughputMeter();

        byte[] payload = repeating((byte) 0x11, (int) CHUNK_LEN);
        byte[] expectedHash = xxh3(payload);

        AtomicInteger attempt = new AtomicInteger();
        CountingPuller puller = new CountingPuller((mid, fid, off, len, ch) -> {
            int n = attempt.incrementAndGet();
            if (n < 3) {
                throw new IOException("flaky network attempt " + n);
            }
            ch.write(ByteBuffer.wrap(payload), off);
            return expectedHash;
        });

        long started = System.nanoTime();
        ChunkWorker worker = new ChunkWorker(puller, store, bus, meter, TRANSFER_ID, MANIFEST_ID);
        worker.execute(sidecar, FILE_ID, 0);
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;

        assertEquals(3, puller.calls.get());
        assertTrue(sidecar.bitmap().get(0));
        assertEquals(1, events.size(), "one ChunkCompleted on success only");
        // 200 ms + 1000 ms backoff between attempts. Allow generous slack for slow CI.
        assertTrue(elapsedMs >= 1_100L,
            "expected at least 1100ms of backoff, got " + elapsedMs + "ms");

        store.close(sidecar);
    }

    @Test
    void retriesOnHashMismatchThenSucceeds(@TempDir Path tmp) throws Exception {
        SidecarStore store = new FileSidecarStore();
        Sidecar sidecar = newSidecar(tmp);
        InMemoryProgressBus bus = new InMemoryProgressBus();
        ThroughputMeter meter = new ThroughputMeter();

        byte[] payload = repeating((byte) 0x55, (int) CHUNK_LEN);
        byte[] expectedHash = xxh3(payload);

        AtomicInteger attempt = new AtomicInteger();
        CountingPuller puller = new CountingPuller((mid, fid, off, len, ch) -> {
            int n = attempt.incrementAndGet();
            if (n == 1) {
                throw new HashMismatchException("peer sent wrong hash on attempt " + n);
            }
            ch.write(ByteBuffer.wrap(payload), off);
            return expectedHash;
        });

        ChunkWorker worker = new ChunkWorker(puller, store, bus, meter, TRANSFER_ID, MANIFEST_ID);
        worker.execute(sidecar, FILE_ID, 0);

        assertEquals(2, puller.calls.get());
        assertTrue(sidecar.bitmap().get(0));

        store.close(sidecar);
    }

    @Test
    void allThreeAttemptsFail_propagatesIoException(@TempDir Path tmp) {
        SidecarStore store = new FileSidecarStore();
        Sidecar sidecar = newSidecar(tmp);
        InMemoryProgressBus bus = new InMemoryProgressBus();
        List<ProgressEvent> events = new ArrayList<>();
        bus.subscribe(TRANSFER_ID, events::add);
        ThroughputMeter meter = new ThroughputMeter();

        IOException finalFailure = new IOException("doomed final attempt");
        AtomicInteger attempt = new AtomicInteger();
        CountingPuller puller = new CountingPuller((mid, fid, off, len, ch) -> {
            int n = attempt.incrementAndGet();
            if (n < 3) {
                throw new IOException("attempt " + n);
            }
            throw finalFailure;
        });

        ChunkWorker worker = new ChunkWorker(puller, store, bus, meter, TRANSFER_ID, MANIFEST_ID);
        IOException thrown = assertThrows(IOException.class,
            () -> worker.execute(sidecar, FILE_ID, 0));

        assertSame(finalFailure, thrown, "should propagate the most recent failure");
        assertEquals(3, puller.calls.get());
        assertEquals(0, events.size(), "no ChunkCompleted on total failure");
        assertFalse(sidecar.bitmap().get(0), "chunk should NOT be marked done on total failure");

        store.close(sidecar);
    }

    @Test
    void allThreeAttemptsFail_propagatesHashMismatch(@TempDir Path tmp) {
        SidecarStore store = new FileSidecarStore();
        Sidecar sidecar = newSidecar(tmp);
        InMemoryProgressBus bus = new InMemoryProgressBus();
        ThroughputMeter meter = new ThroughputMeter();

        HashMismatchException finalFailure = new HashMismatchException("final mismatch");
        AtomicInteger attempt = new AtomicInteger();
        CountingPuller puller = new CountingPuller((mid, fid, off, len, ch) -> {
            int n = attempt.incrementAndGet();
            if (n < 3) {
                throw new HashMismatchException("attempt " + n);
            }
            throw finalFailure;
        });

        ChunkWorker worker = new ChunkWorker(puller, store, bus, meter, TRANSFER_ID, MANIFEST_ID);
        HashMismatchException thrown = assertThrows(HashMismatchException.class,
            () -> worker.execute(sidecar, FILE_ID, 0));

        assertSame(finalFailure, thrown);
        assertEquals(3, puller.calls.get());

        store.close(sidecar);
    }

    @Test
    void markChunkDoneReceivesHashFromPuller(@TempDir Path tmp) throws Exception {
        Sidecar sidecar = newSidecar(tmp);
        InMemoryProgressBus bus = new InMemoryProgressBus();
        ThroughputMeter meter = new ThroughputMeter();

        byte[] payload = repeating((byte) 0x77, (int) CHUNK_LEN);
        byte[] hashFromPuller = xxh3(payload);

        AtomicReference<byte[]> capturedHash = new AtomicReference<>();
        AtomicReference<Integer> capturedIdx = new AtomicReference<>();
        SidecarStore spyStore = new RecordingSidecarStore(new FileSidecarStore(), capturedHash, capturedIdx);

        CountingPuller puller = new CountingPuller((mid, fid, off, len, ch) -> {
            ch.write(ByteBuffer.wrap(payload), off);
            return hashFromPuller;
        });

        ChunkWorker worker = new ChunkWorker(puller, spyStore, bus, meter, TRANSFER_ID, MANIFEST_ID);
        worker.execute(sidecar, FILE_ID, 0);

        assertNotNull(capturedHash.get());
        assertArrayEquals(hashFromPuller, capturedHash.get());
        assertEquals(Integer.valueOf(0), capturedIdx.get());

        new FileSidecarStore().close(sidecar);
    }

    @Test
    void chunkWorkerNoLongerDrivesThroughputMeter(@TempDir Path tmp) throws Exception {
        // Throughput is now metered by the BlobPuller's bytes-observer (see Puller.createBlobPuller),
        // wired up at construction. ChunkWorker on success only marks the chunk done in the
        // sidecar and emits ChunkCompleted; it does NOT call meter.onBytes any more. This test
        // pins that contract so a regression that re-adds meter.onBytes here will fail loudly:
        // double-counting on retry would inflate avgBps, and the spike-then-zero pattern that
        // motivated the original fix (currentBps = 0 most of the time, 32-64 MB/s every ~40 s)
        // would silently come back.
        SidecarStore store = new FileSidecarStore();
        Sidecar sidecar = newSidecar(tmp);
        InMemoryProgressBus bus = new InMemoryProgressBus();
        ThroughputMeter meter = new ThroughputMeter();

        byte[] payload = repeating((byte) 0x33, (int) CHUNK_LEN);
        byte[] hash = xxh3(payload);
        CountingPuller puller = new CountingPuller((mid, fid, off, len, ch) -> {
            ch.write(ByteBuffer.wrap(payload), off);
            return hash;
        });

        ChunkWorker worker = new ChunkWorker(puller, store, bus, meter, TRANSFER_ID, MANIFEST_ID);

        worker.execute(sidecar, FILE_ID, 0);
        assertEquals(0L, meter.currentBps(),
            "ChunkWorker must not feed the meter — that's the puller's bytes-observer's job");

        worker.execute(sidecar, FILE_ID, 1);
        assertEquals(0L, meter.currentBps(),
            "still zero after a second chunk — the meter remains untouched by ChunkWorker");

        assertTrue(sidecar.bitmap().get(0));
        assertTrue(sidecar.bitmap().get(1));

        store.close(sidecar);
    }

    // ---------- helpers --------------------------------------------------

    private static byte[] repeating(byte b, int n) {
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) out[i] = b;
        return out;
    }

    private static byte[] xxh3(byte[] payload) {
        Xxh3Hasher h = new Xxh3Hasher();
        h.update(payload, 0, payload.length);
        return h.digest();
    }

    private static long totalBytes(List<ProgressEvent> events) {
        long s = 0;
        for (ProgressEvent ev : events) {
            if (ev instanceof ProgressEvent.ChunkCompleted cc) {
                s += cc.bytes();
            }
        }
        return s;
    }

    /** Functional interface mirroring {@link BlobPuller#pullChunk}. */
    @FunctionalInterface
    private interface PullFn {
        byte[] pull(String manifestId, String fileId, long offset, long length, FileChannel ch) throws IOException;
    }

    /** Test {@link BlobPuller} that delegates to a {@link PullFn} and counts invocations. */
    private static final class CountingPuller implements BlobPuller {
        final AtomicInteger calls = new AtomicInteger();
        final PullFn fn;

        CountingPuller(PullFn fn) {
            this.fn = fn;
        }

        @Override
        public byte[] pullChunk(String manifestId, String fileId,
                                long offset, long length,
                                FileChannel partialChannel, Runnable onFirstByte) throws IOException {
            calls.incrementAndGet();
            return fn.pull(manifestId, fileId, offset, length, partialChannel);
        }

        @Override
        public void close() {
        }
    }

    /**
     * Decorator that captures the {@code (chunkIdx, hash)} arguments passed to
     * {@link SidecarStore#markChunkDone}. Delegates everything else to the wrapped store.
     */
    private static final class RecordingSidecarStore implements SidecarStore {
        private final SidecarStore delegate;
        private final AtomicReference<byte[]> capturedHash;
        private final AtomicReference<Integer> capturedIdx;

        RecordingSidecarStore(SidecarStore delegate,
                              AtomicReference<byte[]> capturedHash,
                              AtomicReference<Integer> capturedIdx) {
            this.delegate = delegate;
            this.capturedHash = capturedHash;
            this.capturedIdx = capturedIdx;
        }

        @Override
        public Sidecar createOrOpen(Path target, long size, List<Chunk> plan, FileMeta source) {
            return delegate.createOrOpen(target, size, plan, source);
        }

        @Override
        public java.util.Optional<Sidecar> findExisting(Path target) {
            return delegate.findExisting(target);
        }

        @Override
        public void markChunkDone(Sidecar s, int chunkIdx, byte[] chunkHash) {
            capturedIdx.set(chunkIdx);
            capturedHash.set(chunkHash == null ? null : chunkHash.clone());
            delegate.markChunkDone(s, chunkIdx, chunkHash);
        }

        @Override
        public void close(Sidecar s) {
            delegate.close(s);
        }

        @Override
        public boolean isComplete(Sidecar s) {
            return delegate.isComplete(s);
        }
    }
}
