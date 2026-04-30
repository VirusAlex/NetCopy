package dev.netcopy.transfer;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.netcopy.config.PathResolver;
import dev.netcopy.fs.ConflictPolicy;
import dev.netcopy.hash.HashCache;
import dev.netcopy.hash.Xxh3Hasher;
import dev.netcopy.progress.InMemoryProgressBus;
import dev.netcopy.progress.ProgressBus;
import dev.netcopy.server.BlobHttpRoutes;
import dev.netcopy.server.ManifestRegistry;
import dev.netcopy.state.FileSidecarStore;
import dev.netcopy.state.JobState;
import dev.netcopy.state.JsonJobStore;
import dev.netcopy.state.SidecarStore;
import io.javalin.Javalin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end integration test for {@link TransferEngine}.
 *
 * <p>Layout: a single JVM hosts both halves.
 * <ul>
 *   <li><b>Source side.</b> A Javalin server with {@link BlobHttpRoutes} serves bytes from a
 *       shared root. A {@link ManifestRegistry} holds the manifest the receiver references.</li>
 *   <li><b>Target side.</b> A {@link TransferEngine} configured with its own
 *       {@link PathResolver} and {@link FileSidecarStore}.</li>
 * </ul>
 *
 * <p>NOTE on Windows: Jetty's default {@code SelectorChannel} can fail to start on certain
 * Windows host configurations (firewall / WEPoll selector quirks). This suite is therefore
 * primarily exercised on Linux CI; the engine code under test is platform-agnostic.
 */
class TransferEngineIntegrationTest {

    private static final String TOKEN = "test-token-T4-1";

    @TempDir
    Path tempDir;

    // Source side
    private Path sourceShared;
    private Javalin sourceApp;
    private int sourcePort;
    private ManifestRegistry sourceRegistry;

    // Target side
    private Path targetReceive;
    private Path stateDir;
    private TransferEngine engine;

    @BeforeEach
    void setUp() {
        sourceShared = tempDir.resolve("source-share");
        targetReceive = tempDir.resolve("target-recv");
        stateDir = tempDir.resolve("state");
        try {
            Files.createDirectories(sourceShared);
            Files.createDirectories(targetReceive);
            Files.createDirectories(stateDir);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @AfterEach
    void tearDown() {
        if (engine != null) {
            engine.close();
        }
        if (sourceApp != null) {
            sourceApp.stop();
            sourceApp = null;
        }
        if (sourceRegistry != null) {
            sourceRegistry.close();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Tests
    // ---------------------------------------------------------------------------------------------

    @Test
    void singleFileSingleChunkHttpTransferCompletesWithMatchingHash() throws Exception {
        byte[] payload = randomBytes(8 * 1024, 0xC0FFEE);
        Path sourceFile = sourceShared.resolve("hello.bin");
        Files.write(sourceFile, payload);

        Manifest manifest = singleFileManifest(sourceFile, "hello.bin", payload.length);
        startSourceServer(List.of(sourceShared), manifest);

        engine = newTargetEngine();

        TransferEngine.NewTransferRequest req = new TransferEngine.NewTransferRequest(
            "http://127.0.0.1:" + sourcePort,
            0,
            TOKEN,
            JobState.BlobProtocol.HTTP,
            new ObjectMapper().writeValueAsString(manifest),
            0,
            "",
            ConflictPolicy.OVERWRITE,
            2,
            2
        );
        String id = engine.start(req);
        assertNotNull(id);

        TransferEngine.TransferStatus status = waitForCompletion(engine, id, 30_000);
        assertEquals(JobState.JobLifecycle.COMPLETED, status.state(), "transfer reached COMPLETED");

        Path landed = targetReceive.resolve("hello.bin");
        assertTrue(Files.isRegularFile(landed), "target file exists after transfer");
        byte[] actual = Files.readAllBytes(landed);
        assertArrayEquals(payload, actual, "target bytes match source");

        // Sidecar dir must be cleaned up by FileFinalizer.
        Path sidecar = targetReceive.resolve("hello.bin.netcopy");
        assertTrue(!Files.exists(sidecar), "sidecar dir should be cleaned up after success");

        // The on-disk hash equals xxh3(payload) — the puller verifies bytes via FileFinalizer.
        TransferEngine.FileStatus file = status.files().get(0);
        assertEquals("done", file.state());
        // hashHex is only populated while the puller's handle is still in memory; after removal
        // we just see "done" with hash=null. Either is acceptable here.
        if (file.hashHex() != null) {
            assertEquals(HexFormat.of().formatHex(xxh3(payload)), file.hashHex());
        }
    }

    @Test
    void multiChunkTransferCompletesWhenChunkSizeIsSmallerThanFile() throws Exception {
        // 64 KiB payload split into 8 KiB chunks → 8 chunks per file.
        byte[] payload = randomBytes(64 * 1024, 0xBADBEE7);
        Path sourceFile = sourceShared.resolve("multi.bin");
        Files.write(sourceFile, payload);

        // Build a manifest with explicit small chunks (8 KiB stride).
        long chunkLen = 8 * 1024L;
        long total = payload.length;
        java.util.ArrayList<SidecarStore.Chunk> chunks = new java.util.ArrayList<>();
        long offset = 0;
        int idx = 0;
        while (offset < total) {
            long len = Math.min(chunkLen, total - offset);
            chunks.add(new SidecarStore.Chunk(idx++, offset, len));
            offset += len;
        }

        UUID manifestId = UUID.randomUUID();
        Manifest.Entry e = Manifest.Entry.file(
            "f1", "multi.bin", total, Files.getLastModifiedTime(sourceFile).toMillis(), chunks);
        Manifest manifest = new Manifest(manifestId, 0, total, 1, List.of(e));

        startSourceServer(List.of(sourceShared), manifest);
        engine = newTargetEngine();

        TransferEngine.NewTransferRequest req = new TransferEngine.NewTransferRequest(
            "http://127.0.0.1:" + sourcePort,
            0,
            TOKEN,
            JobState.BlobProtocol.HTTP,
            new ObjectMapper().writeValueAsString(manifest),
            0,
            "subdir",
            ConflictPolicy.OVERWRITE,
            1,
            4
        );
        String id = engine.start(req);

        TransferEngine.TransferStatus status = waitForCompletion(engine, id, 60_000);
        assertEquals(JobState.JobLifecycle.COMPLETED, status.state());

        Path landed = targetReceive.resolve("subdir").resolve("multi.bin");
        assertTrue(Files.isRegularFile(landed));
        assertArrayEquals(payload, Files.readAllBytes(landed));
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private TransferEngine newTargetEngine() {
        PathResolver resolver = new PathResolver(
            List.of(),                 // no shared roots on the target side
            List.of(targetReceive));
        ProgressBus bus = new InMemoryProgressBus();
        return new TransferEngine(
            new JsonJobStore(stateDir),
            new FileSidecarStore(),
            bus,
            resolver,
            new HashCache());
    }

    private Manifest singleFileManifest(Path sourceFile, String relPath, long size) throws IOException {
        UUID manifestId = UUID.randomUUID();
        Manifest.Entry entry = Manifest.Entry.file(
            "f1", relPath, size, Files.getLastModifiedTime(sourceFile).toMillis(),
            List.of(new SidecarStore.Chunk(0, 0L, size)));
        return new Manifest(manifestId, 0, size, 1, List.of(entry));
    }

    private void startSourceServer(List<Path> sharedRoots, Manifest manifest) {
        sourceRegistry = new ManifestRegistry();
        sourceRegistry.store(manifest);

        PathResolver resolver = new PathResolver(sharedRoots, List.of());
        sourceApp = Javalin.create(cfg -> cfg.showJavalinBanner = false);

        // Auth filter mimicking App.java for this single endpoint.
        sourceApp.before(ctx -> {
            String supplied = ctx.header("X-NetCopy-Token");
            if (supplied == null) {
                supplied = ctx.queryParam("token");
            }
            if (!TOKEN.equals(supplied)) {
                ctx.status(io.javalin.http.HttpStatus.UNAUTHORIZED).result("unauthorized");
                ctx.skipRemainingHandlers();
            }
        });

        BlobHttpRoutes.register(sourceApp, resolver, id -> Optional.ofNullable(
            id.equals(manifest.manifestId()) ? manifest : null));

        sourceApp.start(0);
        sourcePort = sourceApp.port();
    }

    /**
     * Polls {@link TransferEngine#status(String)} until the job reaches a terminal lifecycle
     * (COMPLETED / FAILED / CANCELLED) or the deadline expires. Returns the terminal status; throws
     * an {@link AssertionError} carrying the last observed state and per-file progress for easy
     * post-mortem when the deadline is hit.
     */
    private TransferEngine.TransferStatus waitForCompletion(TransferEngine engine, String id, long timeoutMs)
        throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        TransferEngine.TransferStatus last = null;
        while (System.currentTimeMillis() < deadline) {
            Optional<TransferEngine.TransferStatus> s = engine.status(id);
            if (s.isPresent()) {
                last = s.get();
                if (last.state() == JobState.JobLifecycle.COMPLETED
                    || last.state() == JobState.JobLifecycle.FAILED
                    || last.state() == JobState.JobLifecycle.CANCELLED) {
                    return last;
                }
            }
            // Tight 50 ms polling loop — see helper comment in the task description; deliberately
            // not Thread.sleep(1000) since both tests run with sub-100ms work on Linux.
            Thread.sleep(50);
        }
        throw new AssertionError(diagnoseHang(id, timeoutMs, last));
    }

    /**
     * Builds a multi-line diagnostic string for a polling timeout: lifecycle, per-file state and
     * bytes-done counters, throughput readouts. Surfaces enough information that a CI failure log
     * pin-points which file/chunk got stuck without having to re-run with a debugger attached.
     */
    private static String diagnoseHang(String id, long timeoutMs, TransferEngine.TransferStatus last) {
        StringBuilder sb = new StringBuilder();
        sb.append("transfer ").append(id).append(" did not reach a terminal state within ")
            .append(timeoutMs).append("ms; last status=");
        if (last == null) {
            sb.append("<none>");
            return sb.toString();
        }
        sb.append(last.state()).append(" (").append(last.bytesDone()).append('/')
            .append(last.totalBytes()).append(" bytes, ")
            .append(last.filesDone()).append('/').append(last.totalFiles())
            .append(" files, currentBps=").append(last.currentThroughputBps())
            .append(", avgBps=").append(last.avgThroughputBps()).append(")");
        for (TransferEngine.FileStatus fs : last.files()) {
            sb.append("\n  file ").append(fs.relPath())
                .append(" state=").append(fs.state())
                .append(" bytesDone=").append(fs.bytesDone()).append('/').append(fs.size());
        }
        return sb.toString();
    }

    private static byte[] randomBytes(int n, long seed) {
        SecureRandom rnd = new SecureRandom(longToSeedBytes(seed));
        byte[] out = new byte[n];
        rnd.nextBytes(out);
        return out;
    }

    private static byte[] longToSeedBytes(long seed) {
        return java.nio.ByteBuffer.allocate(8).putLong(seed).array();
    }

    private static byte[] xxh3(byte[] data) {
        Xxh3Hasher h = new Xxh3Hasher();
        h.update(data, 0, data.length);
        return h.digest();
    }
}
