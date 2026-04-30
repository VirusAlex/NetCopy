package dev.netcopy.transfer;

import dev.netcopy.config.PathResolver;
import dev.netcopy.config.TokenGate;
import dev.netcopy.hash.Hasher;
import dev.netcopy.hash.Xxh3Hasher;
import dev.netcopy.server.tcp.BlobTcpServer;
import dev.netcopy.state.SidecarStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TcpBlobPullerTest {

    private static final String TOKEN = "test-token-xxx";

    @TempDir
    Path tempDir;

    private byte[] sourceContents;
    private UUID manifestId;

    private final Map<UUID, Manifest> registry = new HashMap<>();
    private BlobTcpServer server;
    private FileChannel partialChannel;

    @BeforeEach
    void setUp() throws IOException {
        Path sharedRoot = tempDir.resolve("share");
        Files.createDirectories(sharedRoot);

        // ~1.5 MB exercises multiple Data frames (server uses 256 KiB chunks).
        sourceContents = new byte[1_500_000];
        new SecureRandom(new byte[]{9, 8, 7, 6}).nextBytes(sourceContents);
        Path sourceFile = sharedRoot.resolve("data.bin");
        Files.write(sourceFile, sourceContents);

        manifestId = UUID.randomUUID();
        Manifest.Entry entry = Manifest.Entry.file(
            "f1", "data.bin", sourceContents.length,
            Files.getLastModifiedTime(sourceFile).toMillis(),
            List.of(new SidecarStore.Chunk(0, 0L, (long) sourceContents.length))
        );
        Manifest manifest = new Manifest(
            manifestId, 0, sourceContents.length, 1, List.of(entry));
        registry.put(manifestId, manifest);

        PathResolver resolver = new PathResolver(
            List.of(sharedRoot), List.of(tempDir.resolve("recv")));
        TokenGate gate = new TokenGate(TOKEN);

        server = new BlobTcpServer("127.0.0.1", 0, gate, resolver,
            id -> Optional.ofNullable(registry.get(id)));
        server.start();

        Path partial = tempDir.resolve("data.partial");
        // Pre-size so positional writes always land in valid space.
        Files.write(partial, new byte[sourceContents.length]);
        partialChannel = FileChannel.open(partial,
            StandardOpenOption.READ, StandardOpenOption.WRITE);
    }

    @AfterEach
    void tearDown() throws IOException {
        if (partialChannel != null) {
            partialChannel.close();
        }
        if (server != null) {
            server.close();
        }
    }

    // -------------------------------------------------------------------------------------------
    // Happy path
    // -------------------------------------------------------------------------------------------

    @Test
    void pullChunk_writesBytesAndReturnsHash() throws IOException {
        try (TcpBlobPuller puller = newPuller(2)) {
            byte[] hash = puller.pullChunk(
                manifestId.toString(), "f1", 0L, sourceContents.length, partialChannel, () -> {});

            assertEquals(16, hash.length, "xxh3-128 digest must be 16 bytes");

            byte[] expectedHash = freshHash(sourceContents);
            assertArrayEquals(expectedHash, hash);

            byte[] readBack = readBackPartial(0, sourceContents.length);
            assertArrayEquals(sourceContents, readBack);
        }
    }

    @Test
    void pullChunk_partialRange_writesAtCorrectOffset() throws IOException {
        try (TcpBlobPuller puller = newPuller(1)) {
            long offset = 250_000L;
            long length = 600_000L;

            byte[] hash = puller.pullChunk(
                manifestId.toString(), "f1", offset, length, partialChannel, () -> {});

            byte[] expected = new byte[(int) length];
            System.arraycopy(sourceContents, (int) offset, expected, 0, (int) length);
            assertArrayEquals(freshHash(expected), hash);

            byte[] readBack = readBackPartial(offset, (int) length);
            assertArrayEquals(expected, readBack);
        }
    }

    @Test
    void pullChunk_zeroLength_writesNoBytes() throws IOException {
        try (TcpBlobPuller puller = newPuller(1)) {
            byte[] hash = puller.pullChunk(
                manifestId.toString(), "f1", 0L, 0L, partialChannel, () -> {});

            // Hash of empty range = digest of an empty Xxh3Hasher.
            byte[] expectedHash = new Xxh3Hasher().digest();
            assertArrayEquals(expectedHash, hash);
        }
    }

    @Test
    void multipleSequentialPulls_reuseSameConnection() throws IOException {
        try (TcpBlobPuller puller = newPuller(1)) {
            // poolSize = 1 — every successful pull must release the same socket back to the pool.
            for (int i = 0; i < 4; i++) {
                long offset = i * 10_000L;
                long length = 5_000L;
                byte[] hash = puller.pullChunk(
                    manifestId.toString(), "f1", offset, length, partialChannel, () -> {});

                byte[] expected = new byte[(int) length];
                System.arraycopy(sourceContents, (int) offset, expected, 0, (int) length);
                assertArrayEquals(freshHash(expected), hash);
            }
        }
    }

    @Test
    void concurrentPulls_useSeparatePoolSlots() throws Exception {
        int parallelism = 4;
        try (TcpBlobPuller puller = newPuller(parallelism)) {
            ExecutorService exec = Executors.newFixedThreadPool(parallelism);
            try {
                CountDownLatch latch = new CountDownLatch(1);
                java.util.List<Future<?>> futures = new java.util.ArrayList<>();
                for (int i = 0; i < parallelism; i++) {
                    final long offset = i * 100_000L;
                    final long length = 50_000L;
                    futures.add(exec.submit(() -> {
                        latch.await();
                        byte[] hash = puller.pullChunk(
                            manifestId.toString(), "f1", offset, length, partialChannel, () -> {});
                        byte[] expected = new byte[(int) length];
                        System.arraycopy(sourceContents, (int) offset, expected, 0, (int) length);
                        assertArrayEquals(freshHash(expected), hash);
                        return null;
                    }));
                }
                latch.countDown();
                for (Future<?> f : futures) {
                    f.get(20, TimeUnit.SECONDS);
                }
                // Spot-check a few ranges materialized at the right offsets.
                for (int i = 0; i < parallelism; i++) {
                    long offset = i * 100_000L;
                    int length = 50_000;
                    byte[] readBack = readBackPartial(offset, length);
                    byte[] expected = new byte[length];
                    System.arraycopy(sourceContents, (int) offset, expected, 0, length);
                    assertArrayEquals(expected, readBack,
                        "range at offset=" + offset + " did not match");
                }
            } finally {
                exec.shutdownNow();
            }
        }
    }

    // -------------------------------------------------------------------------------------------
    // Error paths
    // -------------------------------------------------------------------------------------------

    @Test
    void wrongToken_pullChunkThrowsIOException() {
        try (TcpBlobPuller puller = new TcpBlobPuller(
                "127.0.0.1", server.boundPort(), "wrong-token", 1)) {
            IOException ex = assertThrows(IOException.class,
                () -> puller.pullChunk(manifestId.toString(), "f1", 0L, 1024L, partialChannel, () -> {}));
            // Either rejected at HELLO ("peer rejected HELLO") or as ERR mid-conversation.
            assertNotNull(ex.getMessage());
            String msg = ex.getMessage().toLowerCase();
            assertTrue(msg.contains("hello") || msg.contains("unauthorized") || msg.contains("rejected"),
                "unexpected message: " + ex.getMessage());
        }
    }

    @Test
    void unknownFileId_throwsBlobNotFoundException() {
        try (TcpBlobPuller puller = newPuller(1)) {
            assertThrows(BlobNotFoundException.class,
                () -> puller.pullChunk(manifestId.toString(), "no-such-id", 0L, 1024L, partialChannel, () -> {}));
        }
    }

    @Test
    void unknownManifestId_throwsBlobNotFoundException() {
        try (TcpBlobPuller puller = newPuller(1)) {
            UUID bogus = UUID.randomUUID();
            assertThrows(BlobNotFoundException.class,
                () -> puller.pullChunk(bogus.toString(), "f1", 0L, 1024L, partialChannel, () -> {}));
        }
    }

    @Test
    void offsetBeyondFile_throwsIOException() {
        try (TcpBlobPuller puller = newPuller(1)) {
            IOException ex = assertThrows(IOException.class,
                () -> puller.pullChunk(manifestId.toString(), "f1",
                    sourceContents.length + 100L, 10L, partialChannel, () -> {}));
            assertTrue(ex.getMessage().toLowerCase().contains("bad request"),
                "unexpected message: " + ex.getMessage());
        }
    }

    @Test
    void invalidManifestId_throwsIllegalArgumentException() {
        try (TcpBlobPuller puller = newPuller(1)) {
            assertThrows(IllegalArgumentException.class,
                () -> puller.pullChunk("not-a-uuid", "f1", 0L, 10L, partialChannel, () -> {}));
        }
    }

    @Test
    void close_isIdempotentAndDrainsPool() throws IOException {
        TcpBlobPuller puller = newPuller(2);
        // Use both pool slots so they enter the idle queue.
        puller.pullChunk(manifestId.toString(), "f1", 0L, 1024L, partialChannel, () -> {});
        puller.pullChunk(manifestId.toString(), "f1", 1024L, 1024L, partialChannel, () -> {});

        puller.close();
        // Idempotent — second close is a no-op.
        puller.close();

        // After close, further pullChunks are rejected with IOException ("connection pool closed").
        IOException ex = assertThrows(IOException.class,
            () -> puller.pullChunk(manifestId.toString(), "f1", 0L, 1024L, partialChannel, () -> {}));
        assertTrue(ex.getMessage().toLowerCase().contains("closed"),
            "unexpected message: " + ex.getMessage());
    }

    @Test
    void pullAfterErrorAcquiresFreshConnection() throws IOException {
        try (TcpBlobPuller puller = newPuller(1)) {
            // First call fails with BlobNotFound — the connection used is discarded internally.
            assertThrows(BlobNotFoundException.class,
                () -> puller.pullChunk(manifestId.toString(), "no-such-id", 0L, 1024L, partialChannel, () -> {}));
            // Second call must succeed with a freshly opened connection.
            byte[] hash = puller.pullChunk(manifestId.toString(), "f1", 0L, 1024L, partialChannel, () -> {});
            byte[] expected = new byte[1024];
            System.arraycopy(sourceContents, 0, expected, 0, 1024);
            assertArrayEquals(freshHash(expected), hash);
        }
    }

    @Test
    void pullChunk_rejectsNullArgs() {
        try (TcpBlobPuller puller = newPuller(1)) {
            assertThrows(IllegalArgumentException.class,
                () -> puller.pullChunk(null, "f1", 0L, 1024L, partialChannel, () -> {}));
            assertThrows(IllegalArgumentException.class,
                () -> puller.pullChunk(manifestId.toString(), null, 0L, 1024L, partialChannel, () -> {}));
            assertThrows(IllegalArgumentException.class,
                () -> puller.pullChunk(manifestId.toString(), "f1", -1L, 1024L, partialChannel, () -> {}));
            assertThrows(IllegalArgumentException.class,
                () -> puller.pullChunk(manifestId.toString(), "f1", 0L, -1L, partialChannel, () -> {}));
            assertThrows(IllegalArgumentException.class,
                () -> puller.pullChunk(manifestId.toString(), "f1", 0L, 1024L, null, () -> {}));
        }
    }

    // -------------------------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------------------------

    private TcpBlobPuller newPuller(int poolSize) {
        return new TcpBlobPuller("127.0.0.1", server.boundPort(), TOKEN, poolSize);
    }

    private static byte[] freshHash(byte[] bytes) {
        Hasher h = new Xxh3Hasher();
        h.update(bytes, 0, bytes.length);
        return h.digest();
    }

    private byte[] readBackPartial(long offset, int length) throws IOException {
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(length);
        long pos = offset;
        while (buf.hasRemaining()) {
            int n = partialChannel.read(buf, pos);
            if (n < 0) {
                throw new IOException("EOF reading partial");
            }
            pos += n;
        }
        byte[] out = new byte[length];
        buf.flip();
        buf.get(out);
        return out;
    }
}
