package dev.netcopy.transfer;

import dev.netcopy.hash.HashMismatchException;
import dev.netcopy.hash.Xxh3Hasher;
import dev.netcopy.state.SourceChangedException;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end tests for {@link HttpBlobPuller}. Each test starts a Javalin server on an ephemeral
 * port with a hand-rolled handler emulating the real {@code /api/blob/...} contract just enough
 * to drive the puller through a particular code path. Using a hand-rolled handler — rather than
 * the production {@link dev.netcopy.server.BlobHttpRoutes} — lets each test inject specific
 * statuses, header values, and connection-counting semantics without staging full
 * {@code Manifest} fixtures.
 *
 * <p>NOTE on Windows: Jetty's default {@code SelectorChannel} does not start cleanly on some
 * Windows host configurations (firewall-related), which is why this suite is expected to be run
 * primarily on Linux CI. The code under test is platform-agnostic; the tests are written to that
 * assumption.
 */
class HttpBlobPullerTest {

    private Javalin app;
    private int port;
    private URI baseUrl;

    @TempDir
    Path tempDir;

    @AfterEach
    void tearDown() {
        if (app != null) {
            app.stop();
            app = null;
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Happy-path
    // ---------------------------------------------------------------------------------------------

    @Test
    void pullChunkWritesBytesAndReturnsHash() throws Exception {
        byte[] full = randomBytes(8 * 1024);
        long off = 1000;
        int len = 512;
        byte[] expectedSlice = sliceOf(full, (int) off, len);
        String expectedHashHex = xxh3Hex(expectedSlice);

        startServer(ctx -> {
            assertEquals("test-token", ctx.header("X-NetCopy-Token"));
            assertEquals("bytes=" + off + "-" + (off + len - 1), ctx.header("Range"));
            ctx.status(HttpStatus.PARTIAL_CONTENT);
            ctx.header("Content-Range", "bytes " + off + "-" + (off + len - 1) + "/" + full.length);
            ctx.header("Content-Length", Integer.toString(len));
            ctx.header("X-Chunk-Hash", expectedHashHex);
            try (OutputStream out = ctx.outputStream()) {
                out.write(expectedSlice);
            }
        });

        Path partial = tempDir.resolve("partial.bin");
        try (FileChannel ch = openWrite(partial);
             HttpBlobPuller puller = new HttpBlobPuller(baseUrl, "test-token")) {
            byte[] computed = puller.pullChunk(
                "11111111-1111-1111-1111-111111111111", "f1", off, len, ch, () -> {});
            assertArrayEquals(HexFormat.of().parseHex(expectedHashHex), computed);
        }

        // Bytes landed at the right absolute offset in the partial.
        byte[] readBack = new byte[len];
        try (FileChannel ch = FileChannel.open(partial, StandardOpenOption.READ)) {
            ch.read(java.nio.ByteBuffer.wrap(readBack), off);
        }
        assertArrayEquals(expectedSlice, readBack);
    }

    // ---------------------------------------------------------------------------------------------
    // Error mapping
    // ---------------------------------------------------------------------------------------------

    @Test
    void notFoundMapsToBlobNotFoundException() throws Exception {
        startServer(ctx -> ctx.status(HttpStatus.NOT_FOUND).result("nope"));

        Path partial = tempDir.resolve("partial.bin");
        try (FileChannel ch = openWrite(partial);
             HttpBlobPuller puller = new HttpBlobPuller(baseUrl, "tok")) {
            assertThrows(BlobNotFoundException.class,
                () -> puller.pullChunk("mid", "fid", 0L, 16L, ch, () -> {}));
        }
    }

    @Test
    void rangeNotSatisfiableMapsToSourceChangedException() throws Exception {
        startServer(ctx -> {
            ctx.status(HttpStatus.RANGE_NOT_SATISFIABLE);
            ctx.header("Content-Range", "bytes */100");
        });

        Path partial = tempDir.resolve("partial.bin");
        try (FileChannel ch = openWrite(partial);
             HttpBlobPuller puller = new HttpBlobPuller(baseUrl, "tok")) {
            assertThrows(SourceChangedException.class,
                () -> puller.pullChunk("mid", "fid", 1_000_000L, 16L, ch, () -> {}));
        }
    }

    @Test
    void unauthorizedMapsToUnauthorizedException() throws Exception {
        startServer(ctx -> ctx.status(HttpStatus.UNAUTHORIZED));

        Path partial = tempDir.resolve("partial.bin");
        try (FileChannel ch = openWrite(partial);
             HttpBlobPuller puller = new HttpBlobPuller(baseUrl, "wrong")) {
            assertThrows(UnauthorizedException.class,
                () -> puller.pullChunk("mid", "fid", 0L, 8L, ch, () -> {}));
        }
    }

    @Test
    void hashMismatchFromServerHeaderTriggersHashMismatchException() throws Exception {
        byte[] payload = randomBytes(64);
        // Send a wrong X-Chunk-Hash deliberately — all zeros.
        String wrongHash = "00000000000000000000000000000000";

        startServer(ctx -> {
            ctx.status(HttpStatus.PARTIAL_CONTENT);
            ctx.header("Content-Range", "bytes 0-" + (payload.length - 1) + "/" + payload.length);
            ctx.header("Content-Length", Integer.toString(payload.length));
            ctx.header("X-Chunk-Hash", wrongHash);
            try (OutputStream out = ctx.outputStream()) {
                out.write(payload);
            }
        });

        Path partial = tempDir.resolve("partial.bin");
        try (FileChannel ch = openWrite(partial);
             HttpBlobPuller puller = new HttpBlobPuller(baseUrl, "tok")) {
            assertThrows(HashMismatchException.class,
                () -> puller.pullChunk("mid", "fid", 0L, payload.length, ch, () -> {}));
        }
    }

    @Test
    void serverWithoutChunkHashHeaderStillReturnsComputedHash() throws Exception {
        byte[] payload = randomBytes(128);
        startServer(ctx -> {
            ctx.status(HttpStatus.PARTIAL_CONTENT);
            ctx.header("Content-Range", "bytes 0-" + (payload.length - 1) + "/" + payload.length);
            ctx.header("Content-Length", Integer.toString(payload.length));
            try (OutputStream out = ctx.outputStream()) {
                out.write(payload);
            }
        });

        Path partial = tempDir.resolve("partial.bin");
        try (FileChannel ch = openWrite(partial);
             HttpBlobPuller puller = new HttpBlobPuller(baseUrl, "tok")) {
            byte[] computed = puller.pullChunk("mid", "fid", 0L, payload.length, ch, () -> {});
            // No header to verify against — must not throw, and must surface the computed digest.
            assertArrayEquals(HexFormat.of().parseHex(xxh3Hex(payload)), computed);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Keep-alive / connection reuse
    // ---------------------------------------------------------------------------------------------

    @Test
    void multipleSequentialPullsReuseConnection() throws Exception {
        byte[] full = randomBytes(4096);
        AtomicInteger requestCount = new AtomicInteger();
        AtomicReference<Integer> firstRemotePort = new AtomicReference<>();
        AtomicReference<Integer> lastRemotePort = new AtomicReference<>();

        startServer(ctx -> {
            int seen = requestCount.incrementAndGet();
            int remotePort = ctx.req().getRemotePort();
            if (seen == 1) {
                firstRemotePort.set(remotePort);
            }
            lastRemotePort.set(remotePort);

            String range = ctx.header("Range");
            // Trivial parser — input is always "bytes=A-B".
            assertTrue(range != null && range.startsWith("bytes="));
            String spec = range.substring("bytes=".length());
            int dash = spec.indexOf('-');
            int start = Integer.parseInt(spec.substring(0, dash));
            int end = Integer.parseInt(spec.substring(dash + 1));
            int len = end - start + 1;
            byte[] slice = sliceOf(full, start, len);

            ctx.status(HttpStatus.PARTIAL_CONTENT);
            ctx.header("Content-Range", "bytes " + start + "-" + end + "/" + full.length);
            ctx.header("Content-Length", Integer.toString(len));
            ctx.header("X-Chunk-Hash", xxh3Hex(slice));
            try (OutputStream out = ctx.outputStream()) {
                out.write(slice);
            }
        });

        Path partial = tempDir.resolve("partial.bin");
        try (FileChannel ch = openWrite(partial);
             HttpBlobPuller puller = new HttpBlobPuller(baseUrl, "tok")) {
            puller.pullChunk("mid", "f1", 0L, 1024L, ch, () -> {});
            puller.pullChunk("mid", "f1", 1024L, 1024L, ch, () -> {});
            puller.pullChunk("mid", "f1", 2048L, 1024L, ch, () -> {});
            puller.pullChunk("mid", "f1", 3072L, 1024L, ch, () -> {});
        }

        assertEquals(4, requestCount.get(), "expected exactly four requests to the test server");
        // If keep-alive worked, every request came in on the same client TCP socket — i.e. the
        // remote port observed by the server stays the same across requests.
        assertEquals(firstRemotePort.get(), lastRemotePort.get(),
            "keep-alive: all sequential pulls should reuse the same client TCP socket "
                + "(first remote port=" + firstRemotePort.get()
                + ", last=" + lastRemotePort.get() + ")");
    }

    // ---------------------------------------------------------------------------------------------
    // Custom-client constructor smoke test
    // ---------------------------------------------------------------------------------------------

    @Test
    void customHttpClientIsUsedAndNotShutDownByPuller() throws Exception {
        byte[] payload = randomBytes(256);
        startServer(ctx -> {
            ctx.status(HttpStatus.PARTIAL_CONTENT);
            ctx.header("Content-Range", "bytes 0-" + (payload.length - 1) + "/" + payload.length);
            ctx.header("Content-Length", Integer.toString(payload.length));
            ctx.header("X-Chunk-Hash", xxh3Hex(payload));
            try (OutputStream out = ctx.outputStream()) {
                out.write(payload);
            }
        });

        HttpClient external = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .build();

        Path partial = tempDir.resolve("partial.bin");
        try (FileChannel ch = openWrite(partial);
             HttpBlobPuller puller = new HttpBlobPuller(baseUrl, "tok", external)) {
            byte[] computed = puller.pullChunk("mid", "fid", 0L, payload.length, ch, () -> {});
            assertArrayEquals(HexFormat.of().parseHex(xxh3Hex(payload)), computed);
        }
        // After the puller's close(), an externally-supplied client must remain usable.
        // Send any quick request against the still-running test server to verify the client is
        // not shut down. (The body content does not matter; we just need a non-throwing send.)
        var req = java.net.http.HttpRequest.newBuilder(baseUrl).GET().build();
        var resp = external.send(req, java.net.http.HttpResponse.BodyHandlers.discarding());
        // Any non-5xx response confirms the client still routes traffic.
        assertTrue(resp.statusCode() < 500,
            "external HttpClient should remain usable after puller.close()");
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    /** Starts {@link #app} on an ephemeral port with a single GET handler matching any path. */
    private void startServer(Handler handler) {
        app = Javalin.create(cfg -> cfg.showJavalinBanner = false);
        // Match any path under /api/blob/... — the puller uses two path segments after /api/blob/,
        // but using a wildcard keeps the test handler agnostic to fileId encoding nuances.
        app.get("/api/blob/{manifestId}/{fileId}", handler::handle);
        app.start(0);
        port = app.port();
        baseUrl = URI.create("http://localhost:" + port);
    }

    /** Functional alias around Javalin's {@code Handler} that allows checked exceptions. */
    @FunctionalInterface
    private interface Handler {
        void handle(Context ctx) throws Exception;
    }

    private static FileChannel openWrite(Path p) throws IOException {
        return FileChannel.open(p,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.READ);
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        new SecureRandom().nextBytes(b);
        return b;
    }

    private static byte[] sliceOf(byte[] arr, int off, int len) {
        byte[] out = new byte[len];
        System.arraycopy(arr, off, out, 0, len);
        return out;
    }

    private static String xxh3Hex(byte[] data) {
        Xxh3Hasher h = new Xxh3Hasher();
        h.update(data, 0, data.length);
        return HexFormat.of().formatHex(h.digest());
    }
}
