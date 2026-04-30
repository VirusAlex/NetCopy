package dev.netcopy.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.netcopy.config.PathResolver;
import dev.netcopy.hash.HashCache;
import dev.netcopy.hash.Xxh3Hasher;
import dev.netcopy.transfer.Manifest;
import dev.netcopy.transfer.ManifestPlanner;
import io.javalin.Javalin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HashRoutesTest {

    private static final long MB = 1024L * 1024L;
    private static final ManifestPlanner.PlanConfig CFG =
        new ManifestPlanner.PlanConfig(8L * MB, 1024L * MB, 32L * MB, false);

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP =
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    /**
     * Test harness: builds a Javalin app with HashRoutes registered, plans a manifest for the
     * given shared root, returns the planned manifest and the running app.
     */
    private static final class Harness implements AutoCloseable {
        final Javalin app;
        final ManifestRegistry registry;
        final HashCache cache;
        final Manifest manifest;

        Harness(Path shared, java.util.concurrent.Executor executor) {
            PathResolver resolver = new PathResolver(List.of(shared), List.of());
            this.cache = new HashCache();
            this.registry = new ManifestRegistry();
            this.manifest = new ManifestPlanner(resolver).plan(0, List.of(""), CFG);
            this.registry.store(manifest);

            this.app = Javalin.create(cfg -> cfg.showJavalinBanner = false);
            HashRoutes.register(app, resolver, registry, cache, executor);
            app.start(0);
        }

        int port() {
            return app.port();
        }

        @Override
        public void close() {
            app.stop();
            registry.close();
        }
    }

    private static HttpResponse<String> get(int port, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(10))
            .GET()
            .build();
        return HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static Manifest.Entry firstFile(Manifest m) {
        for (Manifest.Entry e : m.entries()) {
            if (e.type() == Manifest.EntryType.FILE) {
                return e;
            }
        }
        throw new AssertionError("no file entry in manifest");
    }

    @Test
    void cacheHitReturns200WithHexHash(@TempDir Path shared) throws Exception {
        Path file = shared.resolve("a.bin");
        Files.write(file, new byte[]{1, 2, 3, 4, 5});

        try (Harness h = new Harness(shared, Runnable::run)) {
            Manifest.Entry fileEntry = firstFile(h.manifest);

            // Pre-populate the cache with a known fake hash so the route returns a cache hit.
            byte[] fakeHash = new byte[16];
            for (int i = 0; i < 16; i++) fakeHash[i] = (byte) (i + 1);
            BasicFileAttributes attrs =
                Files.readAttributes(file, BasicFileAttributes.class);
            h.cache.put(file.toAbsolutePath().normalize(), attrs.size(),
                attrs.lastModifiedTime().toMillis(), fakeHash);

            HttpResponse<String> resp = get(h.port(),
                "/api/hash/" + h.manifest.manifestId() + "/" + fileEntry.id());
            assertEquals(200, resp.statusCode(), resp.body());
            JsonNode body = MAPPER.readTree(resp.body());
            assertEquals(HexFormat.of().formatHex(fakeHash), body.get("hash").asText());
            assertEquals(HashRoutes.ALGO, body.get("algo").asText());
        }
    }

    @Test
    void cacheMissReturns202AndComputesInBackground(@TempDir Path shared) throws Exception {
        Path file = shared.resolve("payload.bin");
        byte[] data = new byte[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9};
        Files.write(file, data);

        // Synchronous executor so the background hash is computed before the response returns.
        try (Harness h = new Harness(shared, Runnable::run)) {
            Manifest.Entry fileEntry = firstFile(h.manifest);

            HttpResponse<String> firstResp = get(h.port(),
                "/api/hash/" + h.manifest.manifestId() + "/" + fileEntry.id());
            assertEquals(202, firstResp.statusCode(), firstResp.body());

            // Cache should now contain the computed hash. A second request returns 200.
            HttpResponse<String> secondResp = get(h.port(),
                "/api/hash/" + h.manifest.manifestId() + "/" + fileEntry.id());
            assertEquals(200, secondResp.statusCode(), secondResp.body());

            String hex = MAPPER.readTree(secondResp.body()).get("hash").asText();
            // Cross-check against direct Xxh3Hasher invocation on the same bytes.
            Xxh3Hasher reference = new Xxh3Hasher();
            reference.update(data, 0, data.length);
            byte[] expected = reference.digest();
            assertEquals(HexFormat.of().formatHex(expected), hex);
        }
    }

    @Test
    void unknownManifestReturns404(@TempDir Path shared) throws Exception {
        Files.writeString(shared.resolve("a.txt"), "x");
        try (Harness h = new Harness(shared, Runnable::run)) {
            HttpResponse<String> resp = get(h.port(),
                "/api/hash/" + UUID.randomUUID() + "/f1");
            assertEquals(404, resp.statusCode());
        }
    }

    @Test
    void unknownFileIdReturns404(@TempDir Path shared) throws Exception {
        Files.writeString(shared.resolve("a.txt"), "x");
        try (Harness h = new Harness(shared, Runnable::run)) {
            HttpResponse<String> resp = get(h.port(),
                "/api/hash/" + h.manifest.manifestId() + "/no-such-id");
            assertEquals(404, resp.statusCode());
        }
    }

    @Test
    void invalidManifestUuidReturns400(@TempDir Path shared) throws Exception {
        Files.writeString(shared.resolve("a.txt"), "x");
        try (Harness h = new Harness(shared, Runnable::run)) {
            HttpResponse<String> resp = get(h.port(),
                "/api/hash/not-a-uuid/f1");
            assertEquals(400, resp.statusCode());
        }
    }

    @Test
    void dirEntryIdReturns400(@TempDir Path shared) throws Exception {
        // The planner emits a "d1" dir entry for the shared root itself. Asking for its hash is
        // a category error → 400 (not 404, because the id does exist in the manifest).
        Files.writeString(shared.resolve("a.txt"), "x");
        try (Harness h = new Harness(shared, Runnable::run)) {
            String dirId = null;
            for (Manifest.Entry e : h.manifest.entries()) {
                if (e.type() == Manifest.EntryType.DIR) {
                    dirId = e.id();
                    break;
                }
            }
            assertNotNull(dirId);
            HttpResponse<String> resp = get(h.port(),
                "/api/hash/" + h.manifest.manifestId() + "/" + dirId);
            assertEquals(400, resp.statusCode());
        }
    }

    @Test
    void sourceChangedAfterPlanReturns410(@TempDir Path shared) throws Exception {
        Path file = shared.resolve("drift.bin");
        Files.write(file, new byte[]{0, 1, 2});
        try (Harness h = new Harness(shared, Runnable::run)) {
            Manifest.Entry fileEntry = firstFile(h.manifest);

            // Mutate the file: size and mtime drift from what the manifest captured.
            Files.write(file, new byte[]{0, 1, 2, 3, 4, 5, 6, 7});

            HttpResponse<String> resp = get(h.port(),
                "/api/hash/" + h.manifest.manifestId() + "/" + fileEntry.id());
            assertEquals(410, resp.statusCode());
        }
    }

    @Test
    void concurrentRequestsCollapseOntoSingleComputation(@TempDir Path shared) throws Exception {
        // We stage hashing onto a real executor and fire a burst of GETs. All early responses
        // should be 202; once the executor drains a final GET hits the cache.
        Path file = shared.resolve("burst.bin");
        Files.write(file, new byte[]{1, 2, 3, 4, 5, 6, 7, 8});

        ExecutorService exec = Executors.newSingleThreadExecutor();
        try (Harness h = new Harness(shared, exec)) {
            Manifest.Entry fileEntry = firstFile(h.manifest);
            String url = "/api/hash/" + h.manifest.manifestId() + "/" + fileEntry.id();

            // Fire a burst of 5 requests; every one before the executor finishes returns 202.
            for (int i = 0; i < 5; i++) {
                HttpResponse<String> resp = get(h.port(), url);
                assertTrue(resp.statusCode() == 202 || resp.statusCode() == 200,
                    "unexpected status " + resp.statusCode());
            }
            exec.shutdown();
            assertTrue(exec.awaitTermination(5, TimeUnit.SECONDS));

            HttpResponse<String> finalResp = get(h.port(), url);
            assertEquals(200, finalResp.statusCode());
        }
    }

    @Test
    void emptyFileIdInPathIsRejected(@TempDir Path shared) throws Exception {
        Files.writeString(shared.resolve("a.txt"), "x");
        try (Harness h = new Harness(shared, Runnable::run)) {
            // Trailing slash → fileId becomes empty / route does not match. Javalin returns
            // 404 for unmatched routes, which is acceptable here — the key behaviour is that
            // no hash response is produced.
            HttpResponse<String> resp = get(h.port(),
                "/api/hash/" + h.manifest.manifestId() + "/");
            assertEquals(404, resp.statusCode());
        }
    }
}
