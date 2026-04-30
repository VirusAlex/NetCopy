package dev.netcopy.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.netcopy.fs.ConflictPolicy;
import dev.netcopy.state.JobState;
import dev.netcopy.transfer.TransferEngine;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * REST control plane for transfers. Wraps a {@link TransferEngine} behind the contract documented
 * in {@code tasks/contracts/data-formats.md}, sections {@code POST /api/transfers} and
 * {@code GET /api/transfers/{id}}.
 *
 * <h2>Endpoints</h2>
 * <ul>
 *   <li>{@code POST /api/transfers} — create a new transfer; body shape per data-formats.md.
 *       Response: {@code {"transferId": "...", "state": "running"}}.</li>
 *   <li>{@code GET /api/transfers} — list status snapshots, newest first.</li>
 *   <li>{@code GET /api/transfers/{id}} — single snapshot or {@code 404}.</li>
 *   <li>{@code POST /api/transfers/{id}/pause} — request a pause; returns {@code 204}.</li>
 *   <li>{@code POST /api/transfers/{id}/resume} — re-launch a paused job; returns {@code 204}.</li>
 *   <li>{@code POST /api/transfers/{id}/cancel} — soft-stop, sidecar kept; returns {@code 204}.</li>
 * </ul>
 *
 * <p>This route module is intentionally a thin adapter — every state mutation goes through
 * {@link TransferEngine}, which is the single owner of in-flight job state.
 */
public final class TransferRoutes {

    private static final Logger log = LoggerFactory.getLogger(TransferRoutes.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private TransferRoutes() {}

    /** Wires every {@code /api/transfers...} endpoint onto {@code app}. */
    public static void register(Javalin app, TransferEngine engine) {
        Objects.requireNonNull(app, "app");
        Objects.requireNonNull(engine, "engine");

        app.post("/api/transfers", ctx -> create(ctx, engine));
        app.get("/api/transfers", ctx -> list(ctx, engine));
        app.get("/api/transfers/{id}", ctx -> get(ctx, engine));
        app.post("/api/transfers/{id}/pause", ctx -> pause(ctx, engine));
        app.post("/api/transfers/{id}/resume", ctx -> resume(ctx, engine));
        app.post("/api/transfers/{id}/cancel", ctx -> cancel(ctx, engine));
        app.delete("/api/transfers/{id}", ctx -> dismiss(ctx, engine));
    }

    // ---------------------------------------------------------------------------------------------
    // Handlers
    // ---------------------------------------------------------------------------------------------

    private static void create(Context ctx, TransferEngine engine) {
        JsonNode root = parseJson(ctx);
        if (root == null) return;

        String peerUrl = stringField(root, "sourcePeerUrl");
        String peerToken = stringField(root, "sourcePeerToken");
        if (peerUrl == null || peerToken == null) {
            badRequest(ctx, "missing sourcePeerUrl or sourcePeerToken");
            return;
        }
        int peerTcpPort = intField(root, "sourcePeerTcpPort", 0);

        String protocolStr = stringField(root, "protocol");
        if (protocolStr == null) {
            badRequest(ctx, "missing protocol");
            return;
        }
        JobState.BlobProtocol protocol;
        try {
            protocol = JobState.BlobProtocol.valueOf(protocolStr.toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            badRequest(ctx, "unknown protocol: " + protocolStr);
            return;
        }

        // The manifest must be inlined: the registry is on the source side, not ours, so we
        // can't resolve a bare manifestId. (We *used to* accept manifestId-only and silently
        // synthesise an empty-entries manifest, which made transfers "start" with zero work
        // and hang in the UI as active-forever. Big footgun, gone now.)
        String manifestJson;
        JsonNode manifestNode = root.get("manifest");
        if (manifestNode != null && manifestNode.isObject()) {
            manifestJson = manifestNode.toString();
        } else {
            badRequest(ctx, "request body must contain a 'manifest' object "
                + "(use the JSON returned by POST /api/manifest on the source side; "
                + "manifestId-only is no longer accepted)");
            return;
        }

        int targetRootIdx = intField(root, "targetRootIdx", 0);
        String targetSubdir = stringFieldOr(root, "targetSubdir", "");

        ConflictPolicy conflictPolicy = ConflictPolicy.SKIP;
        String policyStr = stringField(root, "conflictPolicy");
        if (policyStr != null) {
            try {
                conflictPolicy = ConflictPolicy.valueOf(policyStr.toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                badRequest(ctx, "unknown conflictPolicy: " + policyStr);
                return;
            }
        }

        // Backend gate for OVERWRITE. The UI requires the user to tick an "I understand this
        // destroys files" checkbox before submit (see web/index.html). Without ALSO enforcing
        // the same flag here, any scripted client (a curl, a misbehaving second tab, an
        // /api/relay/push from a peer) could request OVERWRITE and silently destroy files in
        // the receive root — turning the UI gate into security theater.
        if (conflictPolicy == ConflictPolicy.OVERWRITE) {
            JsonNode ack = root.get("acknowledgeOverwrite");
            if (ack == null || !ack.isBoolean() || !ack.asBoolean()) {
                badRequest(ctx, "conflictPolicy=overwrite requires "
                    + "\"acknowledgeOverwrite\": true in the request body");
                return;
            }
        }

        int fileParallelism = 4;
        int chunksPerFile = 8;
        JsonNode parallelism = root.get("parallelism");
        if (parallelism != null && parallelism.isObject()) {
            fileParallelism = intField(parallelism, "files", fileParallelism);
            chunksPerFile = intField(parallelism, "chunksPerFile", chunksPerFile);
        }

        TransferEngine.NewTransferRequest req;
        try {
            req = new TransferEngine.NewTransferRequest(
                peerUrl, peerTcpPort, peerToken, protocol, manifestJson,
                targetRootIdx, targetSubdir, conflictPolicy, fileParallelism, chunksPerFile);
        } catch (RuntimeException ex) {
            badRequest(ctx, ex.getMessage());
            return;
        }

        String id;
        try {
            id = engine.start(req);
        } catch (RuntimeException ex) {
            log.warn("transfer create failed: {}", ex.toString());
            ctx.status(HttpStatus.INTERNAL_SERVER_ERROR);
            ctx.json(Map.of("error", "create_failed", "message", String.valueOf(ex.getMessage())));
            return;
        }

        log.info("created transfer {} (protocol={}, peer={} tcpPort={}, targetRoot=#{} subdir='{}')",
                 id, protocol, peerUrl, peerTcpPort, targetRootIdx, targetSubdir);
        ctx.status(HttpStatus.OK);
        ctx.json(Map.of("transferId", id, "state", "running"));
    }

    private static void list(Context ctx, TransferEngine engine) {
        ctx.status(HttpStatus.OK);
        ctx.json(engine.listAll());
    }

    private static void get(Context ctx, TransferEngine engine) {
        String id = ctx.pathParam("id");
        Optional<TransferEngine.TransferStatus> status = engine.status(id);
        if (status.isEmpty()) {
            ctx.status(HttpStatus.NOT_FOUND);
            ctx.json(Map.of("error", "not_found", "id", id));
            return;
        }
        ctx.status(HttpStatus.OK);
        ctx.json(status.get());
    }

    private static void pause(Context ctx, TransferEngine engine) {
        String id = ctx.pathParam("id");
        engine.pause(id);
        ctx.status(HttpStatus.NO_CONTENT);
    }

    private static void resume(Context ctx, TransferEngine engine) {
        String id = ctx.pathParam("id");
        // The peer token isn't persisted in JobState (security), so after a JVM restart the
        // engine has no way to authenticate to the source unless the UI hands the token back.
        // Body is optional: an empty / absent body resumes with whatever the engine has in
        // memory (works for same-JVM pause/resume; will 401 against source if the JVM was
        // restarted in between).
        String peerToken = null;
        String body = ctx.body();
        if (body != null && !body.isBlank()) {
            try {
                JsonNode root = MAPPER.readTree(body);
                if (root != null && root.isObject()) {
                    JsonNode tokNode = root.get("peerToken");
                    if (tokNode != null && tokNode.isTextual()) {
                        peerToken = tokNode.asText();
                    }
                }
            } catch (Exception ignored) {
                // Treat unparseable body as missing token; the engine falls back to in-memory.
            }
        }
        engine.resume(id, peerToken);
        ctx.status(HttpStatus.NO_CONTENT);
    }

    private static void cancel(Context ctx, TransferEngine engine) {
        String id = ctx.pathParam("id");
        engine.cancel(id);
        ctx.status(HttpStatus.NO_CONTENT);
    }

    /**
     * Permanently removes a terminal-state job from the persistent store. The UI calls this so
     * the user's "Dismiss" click sticks across container restarts (jobs live under
     * {@code <state-dir>/jobs/}, which is typically a Docker named volume — without this they
     * would be re-loaded on next boot and re-appear in the drawer via the polling refresh).
     *
     * <p>Maps to {@link TransferEngine#dismiss(String)} which only accepts terminal lifecycles.
     * Non-terminal jobs return 409 so the UI can show a useful message; missing ids return 404
     * (idempotent: calling Dismiss twice in a row returns 404 on the second attempt).
     */
    private static void dismiss(Context ctx, TransferEngine engine) {
        String id = ctx.pathParam("id");
        try {
            boolean removed = engine.dismiss(id);
            if (!removed) {
                ctx.status(HttpStatus.NOT_FOUND);
                ctx.json(Map.of("error", "not_found", "id", id));
                return;
            }
            ctx.status(HttpStatus.NO_CONTENT);
        } catch (IllegalStateException ex) {
            ctx.status(HttpStatus.CONFLICT);
            ctx.json(Map.of("error", "not_terminal", "id", id, "detail", ex.getMessage()));
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private static JsonNode parseJson(Context ctx) {
        String body = ctx.body();
        if (body == null || body.isBlank()) {
            badRequest(ctx, "empty request body");
            return null;
        }
        try {
            JsonNode n = MAPPER.readTree(body);
            if (n == null || !n.isObject()) {
                badRequest(ctx, "expected a JSON object");
                return null;
            }
            return n;
        } catch (Exception ex) {
            badRequest(ctx, "malformed JSON: " + ex.getMessage());
            return null;
        }
    }

    private static String stringField(JsonNode root, String name) {
        JsonNode n = root.get(name);
        if (n == null || !n.isTextual() || n.asText().isEmpty()) return null;
        return n.asText();
    }

    private static String stringFieldOr(JsonNode root, String name, String fallback) {
        JsonNode n = root.get(name);
        if (n == null || !n.isTextual()) return fallback;
        return n.asText();
    }

    private static int intField(JsonNode root, String name, int fallback) {
        JsonNode n = root.get(name);
        if (n == null || !n.isInt()) return fallback;
        return n.asInt();
    }

    private static void badRequest(Context ctx, String message) {
        ctx.status(HttpStatus.BAD_REQUEST);
        ctx.json(Map.of("error", "bad_request", "message", message == null ? "" : message));
    }

    /** Validates that {@code id} parses as a UUID. Currently unused — JobStore ids are arbitrary strings. */
    @SuppressWarnings("unused")
    private static boolean isValidUuid(String id) {
        try {
            UUID.fromString(id);
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }
}
