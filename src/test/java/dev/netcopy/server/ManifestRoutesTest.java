package dev.netcopy.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.netcopy.config.PathResolver;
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
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManifestRoutesTest {

    private static final long MB = 1024L * 1024L;
    private static final ManifestPlanner.PlanConfig CFG =
        new ManifestPlanner.PlanConfig(8L * MB, 1024L * MB, 32L * MB, false);

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP =
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private static void withApp(PathResolver resolver,
                                BiConsumer<Integer, ManifestRegistry> body) {
        ManifestRegistry registry = new ManifestRegistry();
        Javalin app = Javalin.create(cfg -> cfg.showJavalinBanner = false);
        ManifestRoutes.register(app, resolver, registry, CFG);
        app.start(0);
        try {
            body.accept(app.port(), registry);
        } finally {
            app.stop();
            registry.close();
        }
    }

    private static HttpResponse<String> postJson(int port, String path, String json)
        throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
            .build();
        return HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    void plansManifestForFlatTree(@TempDir Path shared) throws Exception {
        Files.writeString(shared.resolve("a.txt"), "hello");
        Files.writeString(shared.resolve("b.txt"), "world!!");

        PathResolver resolver = new PathResolver(List.of(shared), List.of());
        withApp(resolver, (port, registry) -> {
            try {
                HttpResponse<String> resp = postJson(port, "/api/manifest",
                    "{\"rootIdx\":0,\"paths\":[\"\"]}");
                assertEquals(200, resp.statusCode(), resp.body());

                JsonNode body = MAPPER.readTree(resp.body());
                String idStr = body.get("manifestId").asText();
                UUID id = UUID.fromString(idStr); // sanity-check format
                assertEquals(0, body.get("rootIdx").asInt());
                assertEquals(2, body.get("totalFiles").asInt());
                assertEquals(5L + 7L, body.get("totalBytes").asLong());

                Set<String> filePaths = new HashSet<>();
                for (JsonNode entry : body.get("entries")) {
                    if ("file".equals(entry.get("type").asText())) {
                        filePaths.add(entry.get("relPath").asText());
                    }
                }
                assertEquals(Set.of("a.txt", "b.txt"), filePaths);

                // Manifest stored in registry under the returned id.
                assertNotNull(registry.get(id).orElse(null));
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    @Test
    void distinctRequestsProduceDistinctIds(@TempDir Path shared) throws Exception {
        Files.writeString(shared.resolve("a.txt"), "x");
        PathResolver resolver = new PathResolver(List.of(shared), List.of());
        withApp(resolver, (port, registry) -> {
            try {
                String first = MAPPER.readTree(postJson(port, "/api/manifest",
                    "{\"rootIdx\":0,\"paths\":[\"\"]}").body()).get("manifestId").asText();
                String second = MAPPER.readTree(postJson(port, "/api/manifest",
                    "{\"rootIdx\":0,\"paths\":[\"\"]}").body()).get("manifestId").asText();
                assertNotNull(first);
                assertNotNull(second);
                assertTrue(!first.equals(second), "manifest ids should be unique per request");
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    @Test
    void rejectsMissingRootIdx(@TempDir Path shared) throws Exception {
        PathResolver resolver = new PathResolver(List.of(shared), List.of());
        withApp(resolver, (port, registry) -> {
            try {
                HttpResponse<String> resp = postJson(port, "/api/manifest",
                    "{\"paths\":[\"\"]}");
                assertEquals(400, resp.statusCode());
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    @Test
    void rejectsMissingPathsArray(@TempDir Path shared) throws Exception {
        PathResolver resolver = new PathResolver(List.of(shared), List.of());
        withApp(resolver, (port, registry) -> {
            try {
                HttpResponse<String> resp = postJson(port, "/api/manifest",
                    "{\"rootIdx\":0}");
                assertEquals(400, resp.statusCode());
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    @Test
    void rejectsRootIdxOutOfRange(@TempDir Path shared) throws Exception {
        PathResolver resolver = new PathResolver(List.of(shared), List.of());
        withApp(resolver, (port, registry) -> {
            try {
                HttpResponse<String> resp = postJson(port, "/api/manifest",
                    "{\"rootIdx\":7,\"paths\":[\"\"]}");
                assertEquals(400, resp.statusCode());
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    @Test
    void rejectsMalformedJson(@TempDir Path shared) throws Exception {
        PathResolver resolver = new PathResolver(List.of(shared), List.of());
        withApp(resolver, (port, registry) -> {
            try {
                HttpResponse<String> resp = postJson(port, "/api/manifest",
                    "not-a-json");
                assertEquals(400, resp.statusCode());
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    @Test
    void rejectsNonStringPathEntries(@TempDir Path shared) throws Exception {
        PathResolver resolver = new PathResolver(List.of(shared), List.of());
        withApp(resolver, (port, registry) -> {
            try {
                HttpResponse<String> resp = postJson(port, "/api/manifest",
                    "{\"rootIdx\":0,\"paths\":[123]}");
                assertEquals(400, resp.statusCode());
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    @Test
    void emptyPathsArrayPlansEntireRoot(@TempDir Path shared) throws Exception {
        Files.writeString(shared.resolve("a.txt"), "abc");
        PathResolver resolver = new PathResolver(List.of(shared), List.of());
        withApp(resolver, (port, registry) -> {
            try {
                HttpResponse<String> resp = postJson(port, "/api/manifest",
                    "{\"rootIdx\":0,\"paths\":[]}");
                assertEquals(200, resp.statusCode(), resp.body());
                JsonNode body = MAPPER.readTree(resp.body());
                assertEquals(1, body.get("totalFiles").asInt());
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    @Test
    void traversalSeedsAreSilentlyDroppedNotFatal(@TempDir Path shared) throws Exception {
        // Planner logs and skips traversal seeds rather than aborting; the request still
        // produces a well-formed manifest (possibly empty).
        Files.writeString(shared.resolve("a.txt"), "abc");
        PathResolver resolver = new PathResolver(List.of(shared), List.of());
        withApp(resolver, (port, registry) -> {
            try {
                HttpResponse<String> resp = postJson(port, "/api/manifest",
                    "{\"rootIdx\":0,\"paths\":[\"../../etc\"]}");
                assertEquals(200, resp.statusCode(), resp.body());
                JsonNode body = MAPPER.readTree(resp.body());
                assertEquals(0, body.get("totalFiles").asInt());
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    @Test
    void manifestIncludesChunksForFiles(@TempDir Path shared) throws Exception {
        Files.writeString(shared.resolve("hello.txt"), "hello");
        PathResolver resolver = new PathResolver(List.of(shared), List.of());
        withApp(resolver, (port, registry) -> {
            try {
                HttpResponse<String> resp = postJson(port, "/api/manifest",
                    "{\"rootIdx\":0,\"paths\":[\"\"]}");
                JsonNode body = MAPPER.readTree(resp.body());
                JsonNode fileEntry = null;
                for (JsonNode entry : body.get("entries")) {
                    if ("file".equals(entry.get("type").asText())) {
                        fileEntry = entry;
                        break;
                    }
                }
                assertNotNull(fileEntry);
                JsonNode chunks = fileEntry.get("chunks");
                assertNotNull(chunks);
                assertEquals(1, chunks.size());
                assertEquals(0L, chunks.get(0).get("offset").asLong());
                assertEquals(5L, chunks.get(0).get("len").asLong());
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }
}
