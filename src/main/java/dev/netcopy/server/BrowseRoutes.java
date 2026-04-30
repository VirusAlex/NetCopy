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
        ctx.json(body);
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
