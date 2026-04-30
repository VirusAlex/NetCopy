package dev.netcopy.server;

import dev.netcopy.config.PathResolver;
import dev.netcopy.hash.HashCache;
import dev.netcopy.hash.Xxh3Hasher;
import dev.netcopy.transfer.Manifest;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * REST endpoint that exposes file hashes computed lazily from the {@link HashCache}.
 *
 * <h2>Endpoint</h2>
 * <ul>
 *   <li>{@code GET /api/hash/{manifestId}/{fileId}} —
 *     <ul>
 *       <li>If the cache already holds a hash for the file's
 *           ({@code absPath, size, mtime}) tuple → {@code 200} with body
 *           {@code {"hash":"<hex>", "algo":"xxh3-128"}}.</li>
 *       <li>Otherwise → {@code 202 Accepted}, the file is queued onto
 *           {@code backgroundExecutor} for hashing, and a follow-up GET will hit the cache.
 *           Concurrent requests for the same file collapse onto a single background task.</li>
 *       <li>Manifest unknown / file id absent in manifest → {@code 404}.</li>
 *       <li>Source file no longer matches the manifest's recorded {@code (size, mtime)} or
 *           the file has gone missing → {@code 410 Gone}.</li>
 *     </ul>
 *   </li>
 * </ul>
 *
 * <h2>Background hashing</h2>
 * The handler dedupes in-flight computations through a small
 * {@link ConcurrentHashMap}{@code <Path, Boolean>}. Each pending task computes the XXH3-128
 * digest in 1 MiB strides via {@link Xxh3Hasher}, stores the result in the {@link HashCache}
 * keyed by {@code (absPath, size, mtime)}, and removes its entry from the in-flight map.
 * Re-computation triggered by a subsequent miss (size/mtime drift) is allowed.
 */
public final class HashRoutes {

    private static final Logger log = LoggerFactory.getLogger(HashRoutes.class);

    /** Buffer used by the background hasher when streaming bytes off disk. */
    private static final int HASH_READ_BUFFER = 1 << 20; // 1 MiB

    /** Algorithm tag returned in cache-hit responses. Frozen wire string. */
    public static final String ALGO = "xxh3-128";

    private HashRoutes() {}

    /**
     * Registers {@code GET /api/hash/{manifestId}/{fileId}} on {@code app}.
     *
     * @param app                 Javalin server
     * @param resolver            for resolving manifest entries against the configured shared roots
     * @param registry            holds the manifests this endpoint can answer for
     * @param cache               in-memory hash cache (filled on demand by background tasks)
     * @param backgroundExecutor  runs hash computations on cache misses; tests may pass
     *                            {@link Runnable#run} (synchronous) or a real pool
     * @throws NullPointerException if any argument is {@code null}
     */
    public static void register(Javalin app,
                                PathResolver resolver,
                                ManifestRegistry registry,
                                HashCache cache,
                                Executor backgroundExecutor) {
        Objects.requireNonNull(app, "app");
        Objects.requireNonNull(resolver, "resolver");
        Objects.requireNonNull(registry, "registry");
        Objects.requireNonNull(cache, "cache");
        Objects.requireNonNull(backgroundExecutor, "backgroundExecutor");

        // One inflight set per registration. The endpoint is registered once per Javalin instance,
        // so this keeps deduplication scoped to that instance and avoids static global state.
        ConcurrentHashMap<Path, Boolean> inflight = new ConcurrentHashMap<>();

        app.get("/api/hash/{manifestId}/{fileId}", ctx -> handle(
            ctx, resolver, registry, cache, backgroundExecutor, inflight));
    }

    private static void handle(Context ctx,
                               PathResolver resolver,
                               ManifestRegistry registry,
                               HashCache cache,
                               Executor backgroundExecutor,
                               ConcurrentHashMap<Path, Boolean> inflight) {
        String manifestIdRaw = ctx.pathParam("manifestId");
        UUID manifestId;
        try {
            manifestId = UUID.fromString(manifestIdRaw);
        } catch (IllegalArgumentException ex) {
            badRequest(ctx, "manifestId is not a valid UUID: " + manifestIdRaw);
            return;
        }
        String fileId = ctx.pathParam("fileId");
        if (fileId == null || fileId.isEmpty()) {
            badRequest(ctx, "fileId path parameter must not be empty");
            return;
        }

        Optional<Manifest> manifestOpt = registry.get(manifestId);
        if (manifestOpt.isEmpty()) {
            notFound(ctx, "manifest not found or expired: " + manifestId);
            return;
        }
        Manifest manifest = manifestOpt.get();

        Manifest.Entry target = null;
        for (Manifest.Entry e : manifest.entries()) {
            if (fileId.equals(e.id())) {
                target = e;
                break;
            }
        }
        if (target == null) {
            notFound(ctx, "fileId not found in manifest: " + fileId);
            return;
        }
        if (target.type() != Manifest.EntryType.FILE) {
            badRequest(ctx, "fileId refers to a non-file entry: " + target.type());
            return;
        }

        Path sharedRoot;
        try {
            sharedRoot = resolver.sharedRoot(manifest.rootIdx());
        } catch (IndexOutOfBoundsException ex) {
            ctx.status(HttpStatus.INTERNAL_SERVER_ERROR);
            ctx.json(Map.of(
                "error", "stale_manifest",
                "message", "manifest references unknown rootIdx " + manifest.rootIdx()
            ));
            return;
        }

        Path absPath;
        try {
            absPath = resolver.resolve(sharedRoot, target.relPath());
        } catch (SecurityException ex) {
            // The manifest was produced by our own planner, so this would indicate corruption.
            // Surface as 500 so the caller can distinguish it from a 403 on user input.
            log.warn("hash: manifest entry escapes root: {}", target.relPath());
            ctx.status(HttpStatus.INTERNAL_SERVER_ERROR);
            ctx.json(Map.of("error", "stale_manifest", "message", ex.getMessage()));
            return;
        }

        long expectedSize = target.size() == null ? -1L : target.size();
        long expectedMtime = target.mtime() == null ? -1L : target.mtime();

        byte[] hit = cache.get(absPath, expectedSize, expectedMtime);
        if (hit != null) {
            ctx.status(HttpStatus.OK);
            // Use LinkedHashMap so "hash" appears before "algo" in the JSON output.
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("hash", HexFormat.of().formatHex(hit));
            body.put("algo", ALGO);
            ctx.json(body);
            return;
        }

        // Cache miss: confirm the on-disk file still matches the manifest before scheduling work.
        BasicFileAttributes attrs;
        try {
            attrs = Files.readAttributes(absPath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (IOException ioe) {
            ctx.status(HttpStatus.GONE);
            ctx.json(Map.of(
                "error", "source_missing",
                "message", "cannot stat file: " + ioe.getMessage()
            ));
            return;
        }
        if (!attrs.isRegularFile()) {
            ctx.status(HttpStatus.GONE);
            ctx.json(Map.of(
                "error", "not_regular_file",
                "message", "no longer a regular file: " + target.relPath()
            ));
            return;
        }
        long actualSize = attrs.size();
        long actualMtime = attrs.lastModifiedTime().toMillis();
        if (actualSize != expectedSize || actualMtime != expectedMtime) {
            ctx.status(HttpStatus.GONE);
            ctx.json(Map.of(
                "error", "source_changed",
                "message", "size/mtime drift since manifest was planned"
            ));
            return;
        }

        scheduleIfAbsent(absPath, actualSize, actualMtime, cache, backgroundExecutor, inflight);
        ctx.status(HttpStatus.ACCEPTED);
        ctx.json(Map.of(
            "status", "computing",
            "message", "hash is being computed; retry shortly"
        ));
    }

    /**
     * Submits a hashing task for {@code absPath} unless one is already in flight. The task
     * itself removes its inflight marker when it completes (success or failure).
     */
    private static void scheduleIfAbsent(Path absPath,
                                         long size,
                                         long mtime,
                                         HashCache cache,
                                         Executor exec,
                                         ConcurrentHashMap<Path, Boolean> inflight) {
        if (inflight.putIfAbsent(absPath, Boolean.TRUE) != null) {
            // Another request already triggered the same computation.
            return;
        }
        try {
            exec.execute(() -> {
                try {
                    byte[] hash = computeHash(absPath, size, mtime);
                    if (hash != null) {
                        cache.put(absPath, size, mtime, hash);
                    }
                } catch (RuntimeException ex) {
                    log.warn("hash: background hashing of {} failed: {}", absPath, ex.toString());
                } finally {
                    inflight.remove(absPath);
                }
            });
        } catch (RuntimeException ex) {
            // Executor refused the task — surface as a removal of the inflight marker so the
            // next request gets a chance to retry.
            inflight.remove(absPath);
            throw ex;
        }
    }

    /**
     * Streams {@code absPath} through {@link Xxh3Hasher} after re-checking that
     * {@code (size, mtime)} still match. Returns {@code null} when the file has changed
     * underneath us (in which case the cache is left untouched).
     */
    private static byte[] computeHash(Path absPath, long expectedSize, long expectedMtime) {
        try (FileChannel ch = FileChannel.open(absPath, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            // Re-stat under the open channel to make the (size, mtime) check race-tight.
            BasicFileAttributes attrs =
                Files.readAttributes(absPath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.size() != expectedSize
                || attrs.lastModifiedTime().toMillis() != expectedMtime) {
                return null;
            }

            Xxh3Hasher hasher = new Xxh3Hasher();
            ByteBuffer buf = ByteBuffer.allocate(HASH_READ_BUFFER);
            int read;
            while ((read = ch.read(buf)) >= 0) {
                if (read == 0) {
                    // Avoid spinning on a zero-byte read; this is rare but possible on FileChannel.
                    continue;
                }
                buf.flip();
                hasher.update(buf);
                buf.clear();
            }
            return hasher.digest();
        } catch (IOException ioe) {
            log.warn("hash: I/O failure while hashing {}: {}", absPath, ioe.getMessage());
            return null;
        }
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
}
