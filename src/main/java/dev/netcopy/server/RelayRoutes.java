package dev.netcopy.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/**
 * Push-from-here-to-peer flow.
 *
 * <p>NetCopy is a pure pull architecture: the receiving side runs a {@link
 * dev.netcopy.transfer.TransferEngine}, contacts a source peer's HTTP+TCP data plane and pulls
 * blobs from it. To start a transfer the receiver therefore needs to issue
 * {@code POST /api/transfers} <em>on its own server</em>.
 *
 * <p>The "push" UI metaphor — "I have files, send them to that other host" — is implemented by
 * proxying the request: the local UI calls {@code POST /api/relay/push} on this side, which then
 * forwards the body to the peer's {@code POST /api/transfers}. The peer then pulls from us. This
 * keeps the wire contract symmetric (every transfer is initiated as a pull on the receiving side)
 * while still giving the user a one-click "send to peer" button.
 *
 * <h2>Endpoint</h2>
 * <ul>
 *   <li>{@code POST /api/relay/push} — body shape:
 *     {@snippet :
 *     {
 *       "peerUrl": "http://192.168.1.20:7777",
 *       "peerToken": "...",
 *       "transfer": { ...exact body of POST /api/transfers... }
 *     }
 *     }
 *     Returns the peer's response verbatim (status + JSON body).</li>
 * </ul>
 *
 * <p>Errors:
 * <ul>
 *   <li>missing/blank required fields → {@code 400}</li>
 *   <li>peer unreachable / timeout → {@code 502}</li>
 * </ul>
 */
public final class RelayRoutes {

    private static final Logger log = LoggerFactory.getLogger(RelayRoutes.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Connect/read timeout for the proxied call. */
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(15);

    private static final String X_TOKEN_HEADER = "X-NetCopy-Token";

    /**
     * Lazily-built singleton {@link HttpClient}. Pre-v0.4.0 the handler created a fresh
     * HttpClient per request — JDK 21+ keeps two background selector threads alive per client
     * until shutdown(), so under sustained relay traffic the JVM accumulated thread per
     * request × 2 until GC reclaimed them. One shared client serves the whole process.
     */
    private static final java.util.concurrent.atomic.AtomicReference<HttpClient> SHARED_CLIENT =
        new java.util.concurrent.atomic.AtomicReference<>();

    private static HttpClient sharedClient() {
        HttpClient existing = SHARED_CLIENT.get();
        if (existing != null) return existing;
        HttpClient created = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(HTTP_TIMEOUT)
            .build();
        return SHARED_CLIENT.compareAndSet(null, created) ? created : SHARED_CLIENT.get();
    }

    private RelayRoutes() {}

    /** Wires {@code POST /api/relay/push} onto {@code app}. */
    public static void register(Javalin app) {
        Objects.requireNonNull(app, "app");
        app.post("/api/relay/push", RelayRoutes::handle);
    }

    private static void handle(Context ctx) {
        String body = ctx.body();
        if (body == null || body.isBlank()) {
            badRequest(ctx, "empty request body");
            return;
        }

        com.fasterxml.jackson.databind.JsonNode root;
        try {
            root = MAPPER.readTree(body);
        } catch (Exception ex) {
            badRequest(ctx, "malformed JSON: " + ex.getMessage());
            return;
        }
        if (root == null || !root.isObject()) {
            badRequest(ctx, "expected JSON object");
            return;
        }

        String peerUrl = textOrNull(root, "peerUrl");
        String peerToken = textOrNull(root, "peerToken");
        com.fasterxml.jackson.databind.JsonNode transfer = root.get("transfer");
        if (peerUrl == null || peerToken == null || transfer == null || !transfer.isObject()) {
            badRequest(ctx, "missing required fields: peerUrl, peerToken, transfer");
            return;
        }

        String forwardedBody;
        try {
            forwardedBody = MAPPER.writeValueAsString(transfer);
        } catch (Exception ex) {
            badRequest(ctx, "could not serialize transfer body: " + ex.getMessage());
            return;
        }

        URI peerEndpoint;
        try {
            URI base = new URI(peerUrl);
            peerEndpoint = base.resolve("/api/transfers");
        } catch (Exception ex) {
            badRequest(ctx, "invalid peerUrl: " + ex.getMessage());
            return;
        }

        HttpClient client = sharedClient();
        HttpRequest req = HttpRequest.newBuilder(peerEndpoint)
            .timeout(HTTP_TIMEOUT)
            .header("Content-Type", "application/json")
            .header(X_TOKEN_HEADER, peerToken)
            .POST(HttpRequest.BodyPublishers.ofString(forwardedBody, StandardCharsets.UTF_8))
            .build();

        HttpResponse<String> resp;
        try {
            resp = client.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (java.io.IOException ex) {
            log.warn("relay/push to {} failed: {}", peerEndpoint, ex.toString());
            ctx.status(HttpStatus.BAD_GATEWAY);
            ctx.json(Map.of(
                "error", "peer_unreachable",
                "peer", peerEndpoint.toString(),
                "message", String.valueOf(ex.getMessage())
            ));
            return;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            ctx.status(HttpStatus.BAD_GATEWAY);
            ctx.json(Map.of(
                "error", "interrupted",
                "peer", peerEndpoint.toString()
            ));
            return;
        }

        // Mirror the peer's status + body verbatim. Use raw bytes to preserve any UTF-8 subtleties.
        ctx.status(resp.statusCode());
        String contentType = resp.headers().firstValue("Content-Type").orElse("application/json");
        ctx.contentType(contentType);
        ctx.result(resp.body());
    }

    private static String textOrNull(com.fasterxml.jackson.databind.JsonNode root, String name) {
        com.fasterxml.jackson.databind.JsonNode n = root.get(name);
        if (n == null || !n.isTextual() || n.asText().isEmpty()) return null;
        return n.asText();
    }

    private static void badRequest(Context ctx, String message) {
        ctx.status(HttpStatus.BAD_REQUEST);
        ctx.json(Map.of("error", "bad_request", "message", message == null ? "" : message));
    }
}
