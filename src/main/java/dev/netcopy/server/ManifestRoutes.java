package dev.netcopy.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.netcopy.config.PathResolver;
import dev.netcopy.transfer.Manifest;
import dev.netcopy.transfer.ManifestPlanner;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * REST endpoint that turns a (rootIdx, paths[]) request into a freshly-planned
 * {@link Manifest}, registers it in a {@link ManifestRegistry}, and returns it as JSON.
 *
 * <h2>Endpoint</h2>
 * <ul>
 *   <li>{@code POST /api/manifest} — body
 *     {@code {"rootIdx": <int>, "paths": [<string>, ...]}}; response is the full
 *     {@link Manifest} as serialized by Jackson (see {@code data-formats.md},
 *     section {@code POST /api/manifest}).</li>
 * </ul>
 *
 * <h2>Errors</h2>
 * <ul>
 *   <li>malformed JSON body or missing fields → {@code 400}</li>
 *   <li>{@code rootIdx} out of range for the configured shared roots → {@code 400}</li>
 *   <li>any seed path that escapes the shared root is silently dropped by the planner
 *       (logged at WARN); the request still succeeds with whatever was planned. This matches
 *       the planner's own contract (see {@link ManifestPlanner#plan}).</li>
 * </ul>
 *
 * <p>This route does not enforce auth itself; the global {@code TokenGate} filter will be
 * wired in a separate task.
 */
public final class ManifestRoutes {

    private static final Logger log = LoggerFactory.getLogger(ManifestRoutes.class);

    /** Single mapper instance: Jackson serialization is thread-safe after configuration. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ManifestRoutes() {}

    /**
     * Registers {@code POST /api/manifest} on {@code app}.
     *
     * @param app                Javalin server (must not be {@code null})
     * @param resolver           supplies the configured shared-root list
     * @param registry           where successfully-planned manifests are stored
     * @param defaultPlanConfig  chunk thresholds + symlink mode used for every planning pass
     * @throws NullPointerException if any argument is {@code null}
     */
    public static void register(Javalin app,
                                PathResolver resolver,
                                ManifestRegistry registry,
                                ManifestPlanner.PlanConfig defaultPlanConfig) {
        Objects.requireNonNull(app, "app");
        Objects.requireNonNull(resolver, "resolver");
        Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(defaultPlanConfig, "defaultPlanConfig");

        ManifestPlanner planner = new ManifestPlanner(resolver);
        app.post("/api/manifest", ctx -> handle(ctx, resolver, planner, registry, defaultPlanConfig));
        app.post("/api/manifest/register", ctx -> handleRegister(ctx, resolver, registry));
    }

    /**
     * Re-registers a previously-issued manifest by its full JSON. The pulling side calls this
     * at the start of every {@code Puller.run} so a source-side restart that wiped the
     * in-memory {@link ManifestRegistry} doesn't leave its cached job unable to resume —
     * without this, every {@code REQUEST} frame would come back {@code manifest not found}.
     *
     * <p>Security: the endpoint refuses to accept any entry whose {@code relPath} does not
     * resolve under the sender-side shared root identified by {@code rootIdx}. That keeps the
     * authenticated-but-malicious-client path from registering a manifest pointing at
     * {@code /etc/passwd} and then immediately fetching it via {@code /api/blob}.
     *
     * <p>Idempotent: re-registering the same {@code manifestId} just overwrites the entry.
     */
    private static void handleRegister(Context ctx,
                                       PathResolver resolver,
                                       ManifestRegistry registry) {
        String body = ctx.body();
        if (body == null || body.isBlank()) {
            badRequest(ctx, "empty request body");
            return;
        }
        Manifest manifest;
        try {
            manifest = MAPPER.readValue(body, Manifest.class);
        } catch (Exception ex) {
            badRequest(ctx, "malformed manifest JSON: " + ex.getMessage());
            return;
        }
        if (manifest == null || manifest.manifestId() == null) {
            badRequest(ctx, "manifest missing manifestId");
            return;
        }
        int rootIdx = manifest.rootIdx();
        if (rootIdx < 0 || rootIdx >= resolver.sharedRoots().size()) {
            badRequest(ctx, "rootIdx out of range: " + rootIdx);
            return;
        }
        java.nio.file.Path sharedRoot = resolver.sharedRoot(rootIdx);
        // Path-traversal + symlink guard. PathResolver.resolve is purely lexical (it does NOT
        // consult the FS), so a relPath that traverses a symlink which points outside the
        // sharedRoot would pass that check and then be served by /api/blob's FileChannel.open.
        // We close the gap here: every FILE entry must, on disk and seen with NOFOLLOW_LINKS,
        // be a regular file that resolves to inside the sharedRoot via Path.toRealPath() (which
        // DOES walk symlinks and we then re-verify containment). DIR / SYMLINK entries are
        // accepted as before — they are not directly read out by the data plane.
        if (manifest.entries() != null) {
            java.nio.file.Path absRoot = sharedRoot.toAbsolutePath().normalize();
            for (Manifest.Entry e : manifest.entries()) {
                String rel = e.relPath();
                if (rel == null) continue;
                java.nio.file.Path absPath;
                try {
                    absPath = resolver.resolve(sharedRoot, rel);
                } catch (SecurityException | IllegalArgumentException sec) {
                    badRequest(ctx, "entry rejected: " + rel + " — " + sec.getMessage());
                    return;
                }
                if (e.type() == Manifest.EntryType.FILE) {
                    if (!verifyFileEntry(absPath, absRoot)) {
                        badRequest(ctx, "entry rejected: " + rel
                            + " — not a regular file under the shared root, or symlink-traversed");
                        return;
                    }
                }
            }
        }
        registry.store(manifest);
        log.info("manifest re-registered: {} ({} entries, {} bytes)",
                 manifest.manifestId(), manifest.totalFiles(), manifest.totalBytes());
        ctx.status(HttpStatus.NO_CONTENT);
    }

    private static void handle(Context ctx,
                               PathResolver resolver,
                               ManifestPlanner planner,
                               ManifestRegistry registry,
                               ManifestPlanner.PlanConfig defaultPlanConfig) {
        String body = ctx.body();
        if (body == null || body.isBlank()) {
            badRequest(ctx, "empty request body");
            return;
        }

        JsonNode root;
        try {
            root = MAPPER.readTree(body);
        } catch (Exception ex) {
            badRequest(ctx, "malformed JSON: " + ex.getMessage());
            return;
        }
        if (root == null || !root.isObject()) {
            badRequest(ctx, "expected a JSON object");
            return;
        }

        JsonNode rootIdxNode = root.get("rootIdx");
        if (rootIdxNode == null || !rootIdxNode.isInt()) {
            badRequest(ctx, "missing or non-integer field: rootIdx");
            return;
        }
        int rootIdx = rootIdxNode.asInt();
        if (rootIdx < 0 || rootIdx >= resolver.sharedRoots().size()) {
            badRequest(ctx, "rootIdx out of range: " + rootIdx);
            return;
        }

        // Optional v0.2.5+ field: source-side navigation prefix the user is currently viewing.
        // Files under it become entries with relPath relative to the prefix, not to the shared
        // root, so the receiver lays them out without the prefix. Empty / missing = root level.
        String baseSubdir = "";
        JsonNode baseSubdirNode = root.get("baseSubdir");
        if (baseSubdirNode != null && baseSubdirNode.isTextual()) {
            baseSubdir = baseSubdirNode.asText();
        }

        JsonNode pathsNode = root.get("paths");
        if (pathsNode == null || !pathsNode.isArray()) {
            badRequest(ctx, "missing or non-array field: paths");
            return;
        }
        List<String> paths = new ArrayList<>(pathsNode.size());
        for (JsonNode element : pathsNode) {
            if (element == null || !element.isTextual()) {
                badRequest(ctx, "paths must be an array of strings");
                return;
            }
            paths.add(element.asText());
        }
        if (paths.isEmpty()) {
            // Treat an empty paths array as "scan the whole shared root" — that mirrors what
            // an empty ("") seed does inside the planner and gives the UI a simple way to
            // request a top-level manifest without special-casing.
            paths = List.of("");
        }

        Manifest manifest;
        try {
            manifest = planner.plan(rootIdx, baseSubdir, paths, defaultPlanConfig);
        } catch (RuntimeException ex) {
            log.warn("manifest plan failed for rootIdx={} paths={}: {}",
                rootIdx, paths, ex.toString());
            ctx.status(HttpStatus.INTERNAL_SERVER_ERROR);
            ctx.json(Map.of(
                "error", "plan_failed",
                "message", ex.getMessage() == null ? ex.toString() : ex.getMessage()
            ));
            return;
        }

        registry.store(manifest);
        ctx.status(HttpStatus.OK);
        ctx.json(manifest);
    }

    /**
     * Returns true iff {@code absPath} is, on the filesystem, a regular file (not a symlink, not
     * a directory, not a special file) AND its real path (via {@link java.nio.file.Path#toRealPath})
     * still starts with {@code absRoot}. The combination defends against both "FILE entry that
     * is actually a symlink to outside" and "FILE entry that traverses an intermediate-directory
     * symlink to outside the shared root". Non-existent files return false.
     */
    private static boolean verifyFileEntry(java.nio.file.Path absPath, java.nio.file.Path absRoot) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(
                absPath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile()) return false;
            // toRealPath follows symlinks anywhere along the path. If the real path no longer
            // sits under the shared root, the entry traversed a symlink-to-outside.
            java.nio.file.Path real = absPath.toRealPath();
            return real.startsWith(absRoot);
        } catch (IOException ex) {
            // File missing / permission denied / FS error — refuse.
            return false;
        }
    }

    private static void badRequest(Context ctx, String message) {
        ctx.status(HttpStatus.BAD_REQUEST);
        ctx.json(Map.of(
            "error", "bad_request",
            "message", message == null ? "" : message
        ));
    }
}
