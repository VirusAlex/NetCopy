package dev.netcopy.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.netcopy.config.PathResolver;
import io.javalin.Javalin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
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
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BrowseRoutesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP =
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    /** Spins up a Javalin app on an ephemeral port, runs {@code body}, and stops the server. */
    private static void withApp(PathResolver resolver, Consumer<Integer> body) {
        Javalin app = Javalin.create(cfg -> cfg.showJavalinBanner = false);
        BrowseRoutes.register(app, resolver);
        app.start(0);
        try {
            body.accept(app.port());
        } finally {
            app.stop();
        }
    }

    private static HttpResponse<String> get(int port, String path) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
            .timeout(Duration.ofSeconds(10))
            .GET()
            .build();
        return HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    void listsSharedRootContents(@TempDir Path shared) throws Exception {
        Files.writeString(shared.resolve("a.txt"), "hello");
        Files.writeString(shared.resolve("b.txt"), "world!!");
        Files.createDirectory(shared.resolve("subdir"));

        PathResolver resolver = new PathResolver(List.of(shared), List.of());
        withApp(resolver, port -> {
            try {
                HttpResponse<String> resp = get(port, "/api/browse?root=0");
                assertEquals(200, resp.statusCode());
                JsonNode root = MAPPER.readTree(resp.body());
                assertEquals(0, root.get("rootIdx").asInt());
                assertEquals("", root.get("path").asText());

                Set<String> names = new HashSet<>();
                for (JsonNode entry : root.get("entries")) {
                    names.add(entry.get("name").asText());
                }
                assertEquals(Set.of("a.txt", "b.txt", "subdir"), names);
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    @Test
    void includesFileMetadata(@TempDir Path shared) throws Exception {
        Files.writeString(shared.resolve("payload.bin"), "0123456789");
        PathResolver resolver = new PathResolver(List.of(shared), List.of());
        withApp(resolver, port -> {
            try {
                HttpResponse<String> resp = get(port, "/api/browse?root=0");
                assertEquals(200, resp.statusCode());
                JsonNode entries = MAPPER.readTree(resp.body()).get("entries");
                JsonNode file = null;
                for (JsonNode e : entries) {
                    if ("payload.bin".equals(e.get("name").asText())) {
                        file = e;
                        break;
                    }
                }
                assertNotNull(file);
                assertEquals("file", file.get("type").asText());
                assertEquals(10L, file.get("size").asLong());
                assertTrue(file.get("mtime").asLong() > 0L);
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    @Test
    void directoriesSortBeforeFiles(@TempDir Path shared) throws Exception {
        Files.writeString(shared.resolve("zzz.txt"), "z");
        Files.createDirectory(shared.resolve("aaa"));
        Files.createDirectory(shared.resolve("bbb"));

        PathResolver resolver = new PathResolver(List.of(shared), List.of());
        withApp(resolver, port -> {
            try {
                HttpResponse<String> resp = get(port, "/api/browse?root=0");
                JsonNode entries = MAPPER.readTree(resp.body()).get("entries");
                // dirs first → "aaa", "bbb", "zzz.txt"
                assertEquals("aaa", entries.get(0).get("name").asText());
                assertEquals("bbb", entries.get(1).get("name").asText());
                assertEquals("zzz.txt", entries.get(2).get("name").asText());
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    @Test
    void browsesIntoSubdirectory(@TempDir Path shared) throws Exception {
        Path sub = shared.resolve("movies");
        Files.createDirectory(sub);
        Files.writeString(sub.resolve("big.mkv"), "x");

        PathResolver resolver = new PathResolver(List.of(shared), List.of());
        withApp(resolver, port -> {
            try {
                HttpResponse<String> resp = get(port, "/api/browse?root=0&path=movies");
                assertEquals(200, resp.statusCode());
                JsonNode root = MAPPER.readTree(resp.body());
                assertEquals("movies", root.get("path").asText());
                JsonNode entries = root.get("entries");
                assertEquals(1, entries.size());
                assertEquals("big.mkv", entries.get(0).get("name").asText());
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    @Test
    void traversalIsRejectedWith403(@TempDir Path shared) throws Exception {
        PathResolver resolver = new PathResolver(List.of(shared), List.of());
        withApp(resolver, port -> {
            try {
                HttpResponse<String> resp = get(port, "/api/browse?root=0&path=..%2Fetc");
                assertEquals(403, resp.statusCode());
                assertTrue(resp.body().contains("forbidden"));
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    @Test
    void missingDirectoryReturns404(@TempDir Path shared) throws Exception {
        PathResolver resolver = new PathResolver(List.of(shared), List.of());
        withApp(resolver, port -> {
            try {
                HttpResponse<String> resp = get(port, "/api/browse?root=0&path=nope");
                assertEquals(404, resp.statusCode());
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    @Test
    void pathPointingAtFileReturns404(@TempDir Path shared) throws Exception {
        Files.writeString(shared.resolve("a.txt"), "hello");
        PathResolver resolver = new PathResolver(List.of(shared), List.of());
        withApp(resolver, port -> {
            try {
                HttpResponse<String> resp = get(port, "/api/browse?root=0&path=a.txt");
                assertEquals(404, resp.statusCode());
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    @Test
    void invalidRootIdxReturns400(@TempDir Path shared) throws Exception {
        PathResolver resolver = new PathResolver(List.of(shared), List.of());
        withApp(resolver, port -> {
            try {
                assertEquals(400, get(port, "/api/browse?root=5").statusCode());
                assertEquals(400, get(port, "/api/browse?root=abc").statusCode());
                assertEquals(400, get(port, "/api/browse").statusCode());
                assertEquals(400, get(port, "/api/browse?root=-1").statusCode());
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    @Test
    void browseLocalListsReceiveRoot(@TempDir Path shared, @TempDir Path receive)
        throws IOException {
        Files.writeString(receive.resolve("incoming.txt"), "data");
        Files.createDirectory(receive.resolve("inbox"));

        PathResolver resolver = new PathResolver(List.of(shared), List.of(receive));
        withApp(resolver, port -> {
            try {
                HttpResponse<String> resp = get(port, "/api/browse-local?root=0");
                assertEquals(200, resp.statusCode());
                Set<String> names = new HashSet<>();
                for (JsonNode entry : MAPPER.readTree(resp.body()).get("entries")) {
                    names.add(entry.get("name").asText());
                }
                assertEquals(Set.of("incoming.txt", "inbox"), names);
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    @Test
    void browseLocalRejectsBadRootIdx(@TempDir Path shared, @TempDir Path receive)
        throws IOException {
        PathResolver resolver = new PathResolver(List.of(shared), List.of(receive));
        withApp(resolver, port -> {
            try {
                assertEquals(400, get(port, "/api/browse-local?root=2").statusCode());
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }

    @Test
    void emptyPathParameterIsAcceptedAsRoot(@TempDir Path shared) throws Exception {
        Files.writeString(shared.resolve("hello.txt"), "1");
        PathResolver resolver = new PathResolver(List.of(shared), List.of());
        withApp(resolver, port -> {
            try {
                HttpResponse<String> resp = get(port, "/api/browse?root=0&path=");
                assertEquals(200, resp.statusCode());
                JsonNode root = MAPPER.readTree(resp.body());
                assertEquals("", root.get("path").asText());
                assertEquals(1, root.get("entries").size());
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }
}
