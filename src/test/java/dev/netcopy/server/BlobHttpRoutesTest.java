package dev.netcopy.server;

import dev.netcopy.config.PathResolver;
import dev.netcopy.hash.Xxh3Hasher;
import dev.netcopy.state.SidecarStore;
import dev.netcopy.transfer.Manifest;
import io.javalin.Javalin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end tests for {@link BlobHttpRoutes}. Each test starts a fresh Javalin instance on an
 * ephemeral port, stages a single file under a temporary shared root, registers a manifest
 * pointing at it, and exercises the {@code /api/blob/...} endpoint via {@link HttpClient}.
 */
class BlobHttpRoutesTest {

    private HttpClient client;

    @TempDir
    Path tempDir;

    private Javalin app;
    private int port;
    private final Map<UUID, Manifest> registry = new HashMap<>();
    private Path sharedRoot;

    @BeforeEach
    void setUp() throws IOException {
        sharedRoot = tempDir.resolve("shared");
        Files.createDirectories(sharedRoot);

        PathResolver resolver = new PathResolver(List.of(sharedRoot), List.of());
        ManifestLookup lookup = id -> Optional.ofNullable(registry.get(id));

        app = Javalin.create(cfg -> cfg.showJavalinBanner = false);
        BlobHttpRoutes.register(app, resolver, lookup);
        app.start(0);
        port = app.port();

        client = HttpClient.newHttpClient();
    }

    @AfterEach
    void tearDown() {
        if (app != null) {
            app.stop();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Happy-path cases
    // ---------------------------------------------------------------------------------------------

    @Test
    void getWithoutRangeReturnsFullFile() throws Exception {
        byte[] data = randomBytes(8 * 1024 + 7); // 8 KiB + a few bytes, not a clean buffer multiple
        Manifest manifest = stageFile("alpha.bin", data);
        UUID manifestId = manifest.manifestId();

        HttpResponse<byte[]> resp = client.send(
            HttpRequest.newBuilder(uri(manifestId, "f1")).GET().build(),
            HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(200, resp.statusCode());
        assertEquals(Long.toString(data.length), header(resp, "Content-Length"));
        assertNull(header(resp, "Content-Range"),
                   "200 OK responses must not carry Content-Range");
        assertArrayEquals(data, resp.body());

        // X-Chunk-Hash must match xxh3-128 of the entire file.
        assertEquals(xxh3Hex(data, 0, data.length), header(resp, BlobHttpRoutes.X_CHUNK_HASH));
        assertEquals("bytes", header(resp, "Accept-Ranges"));
    }

    @Test
    void getWithRangeReturnsPartialContent() throws Exception {
        byte[] data = randomBytes(4096);
        Manifest manifest = stageFile("beta.bin", data);

        HttpResponse<byte[]> resp = client.send(
            HttpRequest.newBuilder(uri(manifest.manifestId(), "f1"))
                       .header("Range", "bytes=0-99")
                       .GET().build(),
            HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(206, resp.statusCode());
        assertEquals("100", header(resp, "Content-Length"));
        assertEquals("bytes 0-99/" + data.length, header(resp, "Content-Range"));
        assertEquals(100, resp.body().length);

        byte[] expected = new byte[100];
        System.arraycopy(data, 0, expected, 0, 100);
        assertArrayEquals(expected, resp.body());
        assertEquals(xxh3Hex(data, 0, 100), header(resp, BlobHttpRoutes.X_CHUNK_HASH));
    }

    @Test
    void getWithSingleByteRangeReturnsOneByte() throws Exception {
        byte[] data = randomBytes(1024);
        Manifest manifest = stageFile("single.bin", data);
        int idx = 777;

        HttpResponse<byte[]> resp = client.send(
            HttpRequest.newBuilder(uri(manifest.manifestId(), "f1"))
                       .header("Range", "bytes=" + idx + "-" + idx)
                       .GET().build(),
            HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(206, resp.statusCode());
        assertEquals("1", header(resp, "Content-Length"));
        assertEquals("bytes " + idx + "-" + idx + "/" + data.length, header(resp, "Content-Range"));
        assertArrayEquals(new byte[]{data[idx]}, resp.body());
        assertEquals(xxh3Hex(data, idx, 1), header(resp, BlobHttpRoutes.X_CHUNK_HASH));
    }

    @Test
    void multipleChunkRequestsEachHashCorrectly() throws Exception {
        // Cover the cross-check: split the file into three contiguous slices and verify each
        // slice's body and X-Chunk-Hash independently.
        byte[] data = randomBytes(10_000);
        Manifest manifest = stageFile("chunks.bin", data);

        long[][] ranges = {
            {0L, 2999L},
            {3000L, 6999L},
            {7000L, 9999L}
        };
        byte[] reassembled = new byte[data.length];
        int writeOff = 0;

        for (long[] r : ranges) {
            HttpResponse<byte[]> resp = client.send(
                HttpRequest.newBuilder(uri(manifest.manifestId(), "f1"))
                           .header("Range", "bytes=" + r[0] + "-" + r[1])
                           .GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());

            assertEquals(206, resp.statusCode(),
                         "range " + r[0] + "-" + r[1] + " should be 206");
            int len = (int) (r[1] - r[0] + 1);
            assertEquals(Integer.toString(len), header(resp, "Content-Length"));
            assertEquals("bytes " + r[0] + "-" + r[1] + "/" + data.length,
                         header(resp, "Content-Range"));
            assertEquals(len, resp.body().length);
            assertEquals(xxh3Hex(data, (int) r[0], len),
                         header(resp, BlobHttpRoutes.X_CHUNK_HASH),
                         "X-Chunk-Hash mismatch for range " + r[0] + "-" + r[1]);

            System.arraycopy(resp.body(), 0, reassembled, writeOff, len);
            writeOff += len;
        }

        assertArrayEquals(data, reassembled,
                          "concatenation of all three chunks must reproduce the original file");
    }

    // ---------------------------------------------------------------------------------------------
    // Error cases
    // ---------------------------------------------------------------------------------------------

    @Test
    void rangePastEndOfFileReturns416() throws Exception {
        byte[] data = randomBytes(1024);
        Manifest manifest = stageFile("short.bin", data);

        HttpResponse<byte[]> resp = client.send(
            HttpRequest.newBuilder(uri(manifest.manifestId(), "f1"))
                       .header("Range", "bytes=2000-3000")
                       .GET().build(),
            HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(416, resp.statusCode());
        assertEquals("bytes */" + data.length, header(resp, "Content-Range"));
    }

    @Test
    void rangeWithEndPastFileSizeReturns416() throws Exception {
        byte[] data = randomBytes(1024);
        Manifest manifest = stageFile("short2.bin", data);

        // start in range, end past EOF — strict validation requires this to fail.
        HttpResponse<byte[]> resp = client.send(
            HttpRequest.newBuilder(uri(manifest.manifestId(), "f1"))
                       .header("Range", "bytes=100-9999")
                       .GET().build(),
            HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(416, resp.statusCode());
    }

    @Test
    void invertedRangeReturns416() throws Exception {
        byte[] data = randomBytes(1024);
        Manifest manifest = stageFile("short3.bin", data);

        HttpResponse<byte[]> resp = client.send(
            HttpRequest.newBuilder(uri(manifest.manifestId(), "f1"))
                       .header("Range", "bytes=500-100")
                       .GET().build(),
            HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(416, resp.statusCode());
    }

    @Test
    void unknownManifestIdReturns404() throws Exception {
        HttpResponse<byte[]> resp = client.send(
            HttpRequest.newBuilder(uri(UUID.randomUUID(), "f1")).GET().build(),
            HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(404, resp.statusCode());
    }

    @Test
    void malformedManifestIdReturns404() throws Exception {
        // Hit the route with a path-segment that is not a valid UUID. This must not 500.
        URI uri = URI.create("http://localhost:" + port + "/api/blob/not-a-uuid/f1");
        HttpResponse<byte[]> resp = client.send(
            HttpRequest.newBuilder(uri).GET().build(),
            HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(404, resp.statusCode());
    }

    @Test
    void unknownFileIdReturns404() throws Exception {
        Manifest manifest = stageFile("only.bin", randomBytes(16));

        HttpResponse<byte[]> resp = client.send(
            HttpRequest.newBuilder(uri(manifest.manifestId(), "does-not-exist")).GET().build(),
            HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(404, resp.statusCode());
    }

    @Test
    void directoryEntryReturns404() throws Exception {
        // Manifest contains a DIR entry only; serving its bytes is not a valid operation.
        UUID manifestId = UUID.randomUUID();
        Manifest manifest = new Manifest(
            manifestId,
            0,
            0L,
            0,
            List.of(Manifest.Entry.dir("d1", "subdir"))
        );
        registry.put(manifestId, manifest);
        Files.createDirectory(sharedRoot.resolve("subdir"));

        HttpResponse<byte[]> resp = client.send(
            HttpRequest.newBuilder(uri(manifestId, "d1")).GET().build(),
            HttpResponse.BodyHandlers.ofByteArray());

        assertEquals(404, resp.statusCode());
    }

    // ---------------------------------------------------------------------------------------------
    // Pure unit tests — exercise the private parser directly, without HTTP.
    // ---------------------------------------------------------------------------------------------

    @Test
    void parseRangeAcceptsValidSpec() {
        BlobHttpRoutes.Range r = BlobHttpRoutes.parseRange("bytes=10-19", 100);
        assertNotNull(r);
        assertTrue(r.partial());
        assertEquals(10L, r.start());
        assertEquals(19L, r.endInclusive());
        assertEquals(10L, r.length());
    }

    @Test
    void parseRangeRejectsSuffixAndOpenEndedSpecs() {
        assertNull(BlobHttpRoutes.parseRange("bytes=-50", 100));
        assertNull(BlobHttpRoutes.parseRange("bytes=10-", 100));
    }

    @Test
    void parseRangeRejectsMultiRangeSpec() {
        assertNull(BlobHttpRoutes.parseRange("bytes=0-9,20-29", 100));
    }

    @Test
    void parseRangeRejectsMissingPrefix() {
        assertNull(BlobHttpRoutes.parseRange("0-9", 100));
    }

    @Test
    void parseRangeRejectsRangeAtOrPastSize() {
        assertNull(BlobHttpRoutes.parseRange("bytes=100-150", 100)); // start == size
        assertNull(BlobHttpRoutes.parseRange("bytes=50-100", 100));  // end == size
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    /**
     * Writes {@code content} into the shared root under {@code relPath} and registers a manifest
     * with a single FILE entry whose {@code id} is {@code "f1"} pointing at it. Returns the
     * registered manifest.
     */
    private Manifest stageFile(String relPath, byte[] content) throws IOException {
        Path target = sharedRoot.resolve(relPath);
        Files.createDirectories(target.getParent() != null ? target.getParent() : sharedRoot);
        Files.write(target, content);

        UUID manifestId = UUID.randomUUID();
        // A single chunk covering the whole file is sufficient — we are exercising the HTTP
        // data plane, not the chunk planner.
        SidecarStore.Chunk chunk = new SidecarStore.Chunk(0, 0L, content.length);
        Manifest.Entry entry = Manifest.Entry.file(
            "f1", relPath, content.length, Files.getLastModifiedTime(target).toMillis(),
            content.length == 0 ? List.of() : List.of(chunk));
        Manifest manifest = new Manifest(
            manifestId, 0, content.length, 1, List.of(entry));
        registry.put(manifestId, manifest);
        return manifest;
    }

    private URI uri(UUID manifestId, String fileId) {
        return URI.create("http://localhost:" + port + "/api/blob/" + manifestId + "/" + fileId);
    }

    private static String header(HttpResponse<?> resp, String name) {
        return resp.headers().firstValue(name).orElse(null);
    }

    private static byte[] randomBytes(int n) {
        byte[] buf = new byte[n];
        new SecureRandom().nextBytes(buf);
        return buf;
    }

    private static String xxh3Hex(byte[] data, int off, int len) {
        Xxh3Hasher h = new Xxh3Hasher();
        h.update(data, off, len);
        return HexFormat.of().formatHex(h.digest());
    }
}
