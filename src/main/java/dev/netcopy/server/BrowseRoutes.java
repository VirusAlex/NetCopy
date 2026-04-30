package dev.netcopy.server;

import dev.netcopy.config.PathResolver;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Read-only directory listing endpoints.
 *
 * <h2>Endpoints</h2>
 * <ul>
 *   <li>{@code GET /api/browse?root=<idx>&path=<rel>} — lists a directory under the
 *       configured shared root at the given index.</li>
 *   <li>{@code GET /api/browse-local?root=<idx>&path=<rel>} — same shape, but rooted
 *       under a configured receive root. Used by the UI to pick a target subdir.</li>
 * </ul>
 *
 * <p>Response shape (frozen — see {@code tasks/contracts/data-formats.md}, section
 * {@code GET /api/browse}):
 * <pre>{@code
 * {
 *   "root": "/home/user/share",
 *   "rootIdx": 0,
 *   "path": "movies",
 *   "entries": [
 *     { "name": "big.mkv", "type": "file", "size": 5368709120, "mtime": 1714000000 },
 *     { "name": "subs",    "type": "dir" }
 *   ]
 * }
 * }</pre>
 *
 * <h2>Errors</h2>
 * <ul>
 *   <li>missing/invalid {@code root} query parameter or out-of-range idx — {@code 400}</li>
 *   <li>{@code path} that escapes the root (via {@code ..} or absolute prefix) — {@code 403}</li>
 *   <li>resolved path does not exist or is not a directory — {@code 404}</li>
 *   <li>I/O failure during listing — {@code 500}</li>
 * </ul>
 *
 * <p>This class is stateless; auth is the caller's responsibility (the {@code TokenGate}
 * filter is wired globally in a separate task).
 */
public final class BrowseRoutes {

    private static final Logger log = LoggerFactory.getLogger(BrowseRoutes.class);

    private BrowseRoutes() {}

    /**
     * Registers {@code GET /api/browse} and {@code GET /api/browse-local} on {@code app}.
     *
     * @throws NullPointerException if any argument is {@code null}
     */
    public static void register(Javalin app, PathResolver resolver) {
        Objects.requireNonNull(app, "app");
        Objects.requireNonNull(resolver, "resolver");
        app.get("/api/browse", ctx -> handle(ctx, resolver, RootKind.SHARED));
        app.get("/api/browse-local", ctx -> handle(ctx, resolver, RootKind.RECEIVE));
        app.post("/api/browse/stats", ctx -> handleStats(ctx, resolver));
    }

    private enum RootKind {SHARED, RECEIVE}

    private static void handle(Context ctx, PathResolver resolver, RootKind kind) {
        Integer rootIdx = parseRootIdx(ctx);
        if (rootIdx == null) {
            return;
        }
        Path root;
        try {
            root = (kind == RootKind.SHARED)
                ? resolver.sharedRoot(rootIdx)
                : resolver.receiveRoot(rootIdx);
        } catch (IndexOutOfBoundsException ex) {
            badRequest(ctx, "root index out of range: " + rootIdx);
            return;
        }

        String userPath = ctx.queryParam("path");
        if (userPath == null) {
            userPath = "";
        }

        Path resolved;
        try {
            resolved = resolver.resolve(root, userPath);
        } catch (SecurityException ex) {
            ctx.status(HttpStatus.FORBIDDEN);
            ctx.json(Map.of(
                "error", "forbidden",
                "message", ex.getMessage()
            ));
            return;
        } catch (IllegalArgumentException ex) {
            badRequest(ctx, ex.getMessage());
            return;
        }

        if (!Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)) {
            notFound(ctx, "path does not exist: " + userPath);
            return;
        }
        if (!Files.isDirectory(resolved, LinkOption.NOFOLLOW_LINKS)) {
            notFound(ctx, "path is not a directory: " + userPath);
            return;
        }

        List<Map<String, Object>> entries = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(resolved)) {
            for (Path child : stream) {
                Map<String, Object> entry = describeChild(child);
                if (entry != null) {
                    entries.add(entry);
                }
            }
        } catch (IOException e) {
            log.warn("browse: I/O error listing {}: {}", resolved, e.getMessage());
            ctx.status(HttpStatus.INTERNAL_SERVER_ERROR);
            ctx.json(Map.of(
                "error", "io_error",
                "message", "failed to list directory"
            ));
            return;
        }

        // Stable, locale-insensitive ordering: directories first, then files, then symlinks,
        // each group sorted by name.
        entries.sort(Comparator
            .<Map<String, Object>, Integer>comparing(e -> typeOrder((String) e.get("type")))
            .thenComparing(e -> (String) e.get("name")));

        // Use LinkedHashMap to preserve a friendly key order in the JSON output.
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("root", root.toString().replace('\\', '/'));
        body.put("rootIdx", rootIdx);
        body.put("path", normalizedRelPath(root, resolved));
        body.put("entries", entries);
        // Disk free for the filesystem hosting the root. Lets the UI show "Free: 5 TB / 7 TB"
        // in the panel header without having to open the Performance modal — particularly
        // useful in receive-root panels where the user is choosing a target.
        Map<String, Object> rootFree = readRootFreeQuietly(root);
        if (rootFree != null) body.put("rootFree", rootFree);
        ctx.json(body);
    }

    /**
     * {@code POST /api/browse/stats} body:
     * {@code {"rootIdx":0, "kind":"shared|receive", "baseSubdir":"...", "paths":["a","b/c"]}}.
     * For each path, recursively walks the subtree (or just stats the file) and returns total
     * regular-file count and byte sum. Used by the panel header to show
     * "N selected · X files · Y total" — for selections that include directories the count
     * differs from the visible-entry count.
     *
     * <p>Errors mirror {@code GET /api/browse}'s shape; a single bad path causes a 400 only
     * if {@code rootIdx}/{@code kind}/{@code paths} themselves are malformed. Individual
     * paths that don't exist or escape the root are reported per-path with {@code "error"}
     * but don't fail the batch — the UI shows partial results gracefully.
     */
    private static void handleStats(Context ctx, PathResolver resolver) {
        com.fasterxml.jackson.databind.JsonNode req;
        try {
            String raw = ctx.body();
            if (raw == null || raw.isBlank()) {
                badRequest(ctx, "empty request body");
                return;
            }
            req = new com.fasterxml.jackson.databind.ObjectMapper().readTree(raw);
        } catch (Exception ex) {
            badRequest(ctx, "malformed JSON: " + ex.getMessage());
            return;
        }
        com.fasterxml.jackson.databind.JsonNode rootIdxNode = req.get("rootIdx");
        if (rootIdxNode == null || !rootIdxNode.canConvertToInt()) {
            badRequest(ctx, "missing/invalid rootIdx");
            return;
        }
        int rootIdx = rootIdxNode.asInt();
        String kind = req.has("kind") ? req.get("kind").asText("shared") : "shared";
        Path root;
        try {
            root = "receive".equals(kind)
                ? resolver.receiveRoot(rootIdx)
                : resolver.sharedRoot(rootIdx);
        } catch (IndexOutOfBoundsException ex) {
            badRequest(ctx, "root index out of range: " + rootIdx);
            return;
        }
        String baseSubdir = req.has("baseSubdir") ? req.get("baseSubdir").asText("") : "";
        Path effectiveRoot;
        try {
            effectiveRoot = (baseSubdir == null || baseSubdir.isEmpty())
                ? root
                : resolver.resolve(root, baseSubdir);
        } catch (RuntimeException ex) {
            badRequest(ctx, "bad baseSubdir: " + ex.getMessage());
            return;
        }
        com.fasterxml.jackson.databind.JsonNode pathsNode = req.get("paths");
        if (pathsNode == null || !pathsNode.isArray()) {
            badRequest(ctx, "missing/invalid paths array");
            return;
        }

        long totalFiles = 0L;
        long totalBytes = 0L;
        List<Map<String, Object>> perPath = new ArrayList<>();
        for (com.fasterxml.jackson.databind.JsonNode pn : pathsNode) {
            if (!pn.isTextual()) continue;
            String userPath = pn.asText();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("path", userPath);
            try {
                Path resolved = resolver.resolve(effectiveRoot, userPath);
                long[] agg = aggregatePathStats(resolved);
                row.put("files", agg[0]);
                row.put("bytes", agg[1]);
                totalFiles += agg[0];
                totalBytes += agg[1];
            } catch (SecurityException | IllegalArgumentException ex) {
                row.put("error", "forbidden");
            } catch (java.nio.file.NoSuchFileException ex) {
                row.put("error", "not_found");
            } catch (IOException ex) {
                row.put("error", "io_error");
            }
            perPath.add(row);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("totalFiles", totalFiles);
        body.put("totalBytes", totalBytes);
        body.put("perPath", perPath);
        ctx.json(body);
    }

    /**
     * Walks {@code path}: returns {@code [files, bytes]}. For a regular file: 1, size. For a
     * directory: counts every regular file under it (recursively, NOFOLLOW_LINKS) and sums
     * their sizes. Symlinks and other non-regular entries are skipped from the totals — they
     * don't carry transferable bytes in our model.
     *
     * <p>Walk is bounded:
     * <ul>
     *   <li>{@link Files#walk} without {@code FOLLOW_LINKS} — symlinks are reported but not
     *       descended into. Eliminates the "symlink inside the shared root points to /" class
     *       of attacks where one stats request would walk the entire host filesystem.</li>
     *   <li>{@code maxDepth = 32} — well above any realistic transfer hierarchy and bounds
     *       worst-case walk time on pathological trees.</li>
     * </ul>
     */
    private static long[] aggregatePathStats(Path path) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(
            path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isRegularFile()) {
            return new long[]{1L, attrs.size()};
        }
        if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
            return new long[]{0L, 0L};
        }
        long files = 0L;
        long bytes = 0L;
        try (java.util.stream.Stream<Path> walk = Files.walk(path, MAX_STATS_DEPTH)) {
            for (java.util.Iterator<Path> it = walk.iterator(); it.hasNext(); ) {
                Path p = it.next();
                BasicFileAttributes a;
                try {
                    a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                } catch (IOException ignored) {
                    continue;
                }
                if (a.isRegularFile()) {
                    files++;
                    bytes += a.size();
                }
            }
        }
        return new long[]{files, bytes};
    }

    /** Cap on directory-walk depth for {@code POST /api/browse/stats}. 32 levels is well above
     *  any realistic transfer tree (Linux PATH_MAX gets hit long before this matters) but
     *  bounds worst-case walk time on pathological / circular layouts. */
    private static final int MAX_STATS_DEPTH = 32;

    /** Best-effort {@code FileStore} stats for {@code root}. Returns {@code null} on
     *  failure — callers omit the field. */
    private static Map<String, Object> readRootFreeQuietly(Path root) {
        try {
            java.nio.file.FileStore fs = Files.getFileStore(root);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("usable", fs.getUsableSpace());
            m.put("total", fs.getTotalSpace());
            return m;
        } catch (IOException ex) {
            return null;
        }
    }

    private static Map<String, Object> describeChild(Path child) {
        String name = child.getFileName() == null ? "" : child.getFileName().toString();
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", name);

        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException e) {
            log.debug("browse: cannot stat child {}: {}", child, e.getMessage());
            // Skip entries we cannot stat — they would render incomplete in the UI anyway.
            return null;
        }

        if (attrs.isSymbolicLink()) {
            entry.put("type", "symlink");
            try {
                Path target = Files.readSymbolicLink(child);
                entry.put("target", target.toString().replace('\\', '/'));
            } catch (IOException e) {
                // Best-effort: surface the entry without a target.
                log.debug("browse: cannot read symlink {}: {}", child, e.getMessage());
            }
        } else if (attrs.isDirectory()) {
            entry.put("type", "dir");
        } else if (attrs.isRegularFile()) {
            entry.put("type", "file");
            entry.put("size", attrs.size());
            entry.put("mtime", attrs.lastModifiedTime().toMillis());
        } else {
            // FIFOs, sockets, devices: surface a neutral type so the UI can ignore them.
            entry.put("type", "other");
        }
        return entry;
    }

    private static int typeOrder(String type) {
        return switch (type) {
            case "dir" -> 0;
            case "file" -> 1;
            case "symlink" -> 2;
            default -> 3;
        };
    }

    /**
     * Returns the requested {@code root} index as an integer or sends a 400 response and
     * returns {@code null}. Empty / missing parameter is treated as a 400.
     */
    private static Integer parseRootIdx(Context ctx) {
        String raw = ctx.queryParam("root");
        if (raw == null || raw.isEmpty()) {
            badRequest(ctx, "missing required query parameter: root");
            return null;
        }
        try {
            int idx = Integer.parseInt(raw);
            if (idx < 0) {
                badRequest(ctx, "root must be >= 0, got " + idx);
                return null;
            }
            return idx;
        } catch (NumberFormatException ex) {
            badRequest(ctx, "root must be an integer, got: " + raw);
            return null;
        }
    }

    private static String normalizedRelPath(Path root, Path resolved) {
        Path absRoot = root.toAbsolutePath().normalize();
        Path absResolved = resolved.toAbsolutePath().normalize();
        if (!absResolved.startsWith(absRoot)) {
            return "";
        }
        Path rel = absRoot.relativize(absResolved);
        String s = rel.toString().replace('\\', '/');
        return s;
    }

    private static void badRequest(Context ctx, String message) {
        ctx.status(HttpStatus.BAD_REQUEST);
        ctx.json(Map.of(
            "error", "bad_request",
            "message", message == null ? "" : message
        ));
    }

    private static void notFound(Context ctx, String message) {
        ctx.status(HttpStatus.NOT_FOUND);
        ctx.json(Map.of(
            "error", "not_found",
            "message", message == null ? "" : message
        ));
    }

    /**
     * Test-only accessor for the route paths. Kept here to avoid magic strings in tests.
     */
    static List<String> routePaths() {
        return Collections.unmodifiableList(List.of("/api/browse", "/api/browse-local"));
    }
}
