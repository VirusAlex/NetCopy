package dev.netcopy.transfer;

import dev.netcopy.config.PathResolver;
import dev.netcopy.state.SidecarStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Walks a configured shared root and produces a {@link Manifest} describing every regular file,
 * directory and symlink reachable from a list of user-supplied seed paths.
 *
 * <p>Operating principles:
 * <ul>
 *   <li><b>No reads.</b> The planner inspects metadata only (size, mtime, link target).
 *       Hashing and chunk content live elsewhere.</li>
 *   <li><b>Stays inside the root.</b> Every seed is resolved via {@link PathResolver#resolve}
 *       which already rejects {@code ..} escapes; symlink targets are additionally checked when
 *       {@code followSymlinks} is enabled.</li>
 *   <li><b>Tolerant of weird files.</b> FIFOs, sockets, devices and other non-regular,
 *       non-directory, non-symlink filesystem objects are skipped with a {@code WARN} log
 *       entry rather than aborting the whole walk. Excessively long paths (&gt; {@value
 *       #MAX_PATH_LEN} characters) are likewise dropped with a warning.</li>
 *   <li><b>Cycle-safe with {@code followSymlinks=true}.</b> The walker maintains a set of
 *       already-visited {@code (device, inode)} pairs (or path identities on filesystems where
 *       inode keys are unavailable) and skips repeats with a warning.</li>
 * </ul>
 *
 * <p>This is the only piece of the transfer subsystem that exists at planning time — the
 * downstream chunk worker / blob puller / file finalizer all consume the produced
 * {@link Manifest} but do not call back into the planner.
 */
public final class ManifestPlanner {

    private static final Logger log = LoggerFactory.getLogger(ManifestPlanner.class);

    /** Hard limit on absolute path length (chars). Beyond this, the entry is skipped. */
    static final int MAX_PATH_LEN = 4096;

    private final PathResolver resolver;

    public ManifestPlanner(PathResolver resolver) {
        this.resolver = Objects.requireNonNull(resolver, "resolver");
    }

    /**
     * Plans a transfer rooted at {@code sharedRoots[rootIdx]}, walking each {@code paths}
     * entry in order. Each path is resolved to an absolute location under the shared root
     * before the walk begins; paths that do not exist are skipped with a warning rather than
     * causing the whole plan to fail (the user may have removed a file between selection and
     * submission).
     *
     * @param rootIdx index into {@link PathResolver#sharedRoots()}
     * @param paths   user-relative seed paths (files or directories under the shared root)
     * @param cfg     planning configuration (chunk thresholds, symlink mode)
     * @return populated {@link Manifest}; {@code totalBytes} and {@code totalFiles} are
     *         aggregated across {@link Manifest.EntryType#FILE} entries only
     */
    public Manifest plan(int rootIdx, List<String> paths, PlanConfig cfg) {
        return plan(rootIdx, "", paths, cfg);
    }

    /**
     * Variant that takes a {@code baseSubdir} the user has navigated into on the source side.
     * Seed paths are resolved against {@code sharedRoots[rootIdx] / baseSubdir} and entry
     * {@code relPath}s are computed relative to that combined directory — so a transfer
     * initiated from inside {@code /share/Media} drops files into the receiver's incoming
     * root as {@code file.mkv}, not {@code Media/file.mkv}. The data plane reconstructs
     * the absolute path on the source as {@code sharedRoot / baseSubdir / relPath}.
     */
    public Manifest plan(int rootIdx, String baseSubdir, List<String> paths, PlanConfig cfg) {
        Objects.requireNonNull(paths, "paths");
        Objects.requireNonNull(cfg, "cfg");

        Path sharedRoot = resolver.sharedRoot(rootIdx).toAbsolutePath().normalize();
        Path effectiveRoot = (baseSubdir == null || baseSubdir.isEmpty())
            ? sharedRoot
            : resolver.resolve(sharedRoot, baseSubdir).toAbsolutePath().normalize();
        String normalizedBase = (baseSubdir == null) ? "" : baseSubdir.replace('\\', '/');
        // Trim leading/trailing slashes so the wire form is always "Media/Series" or "".
        while (normalizedBase.startsWith("/")) normalizedBase = normalizedBase.substring(1);
        while (normalizedBase.endsWith("/")) normalizedBase = normalizedBase.substring(0, normalizedBase.length() - 1);

        UUID manifestId = UUID.randomUUID();

        List<Manifest.Entry> entries = new ArrayList<>();
        Set<Object> visitedKeys = new HashSet<>();
        IdAllocator ids = new IdAllocator();
        long[] totals = new long[]{0L, 0L}; // [totalBytes, totalFiles]

        for (String userPath : paths) {
            Path start;
            try {
                start = resolver.resolve(effectiveRoot, userPath);
            } catch (RuntimeException e) {
                log.warn("Skipping seed path '{}' under root {} (base='{}'): {}",
                    userPath, rootIdx, normalizedBase, e.getMessage());
                continue;
            }

            if (!Files.exists(start, LinkOption.NOFOLLOW_LINKS)) {
                log.warn("Seed path does not exist, skipping: {}", start);
                continue;
            }

            walk(start, effectiveRoot, cfg, ids, entries, visitedKeys, totals);
        }

        return new Manifest(
            manifestId,
            rootIdx,
            normalizedBase,
            totals[0],
            (int) totals[1],
            entries
        );
    }

    // -------------------------------------------------------------------------
    // Internals
    // -------------------------------------------------------------------------

    private void walk(Path start, Path sharedRoot, PlanConfig cfg, IdAllocator ids,
                      List<Manifest.Entry> entries, Set<Object> visitedKeys, long[] totals) {

        // The walk uses NOFOLLOW_LINKS unconditionally so that every symlink is surfaced as
        // such by the visitor. The {@code followSymlinks} flag is then enforced inside
        // {@link #handleSymlink} where we additionally validate that the target stays inside
        // the shared root before recursing into it. Letting walkFileTree silently follow links
        // would bypass that containment check.

        SimpleFileVisitor<Path> visitor = new SimpleFileVisitor<>() {

            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (tooLong(dir)) {
                    log.warn("Skipping directory with overly long path ({} chars): {}",
                        dir.toString().length(), dir);
                    return FileVisitResult.SKIP_SUBTREE;
                }
                if (!addVisited(visitedKeys, dir, attrs)) {
                    log.warn("Skipping already-visited directory (symlink cycle): {}", dir);
                    return FileVisitResult.SKIP_SUBTREE;
                }
                String relPath = relativize(sharedRoot, dir);
                // We always emit a directory entry, including for the seed itself, so the
                // receiver can recreate the tree (mkdir -p) before placing files.
                entries.add(Manifest.Entry.dir(ids.next("d"), relPath));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (tooLong(file)) {
                    log.warn("Skipping file with overly long path ({} chars): {}",
                        file.toString().length(), file);
                    return FileVisitResult.CONTINUE;
                }

                if (attrs.isSymbolicLink()) {
                    handleSymlink(file, sharedRoot, cfg, ids, entries, visitedKeys, totals);
                    return FileVisitResult.CONTINUE;
                }

                if (!attrs.isRegularFile()) {
                    log.warn("Skipping non-regular, non-directory, non-symlink entry: {}", file);
                    return FileVisitResult.CONTINUE;
                }

                if (!addVisited(visitedKeys, file, attrs)) {
                    // Same content reached via two different paths — keep the first occurrence.
                    return FileVisitResult.CONTINUE;
                }

                addFileEntry(file, attrs, sharedRoot, cfg, ids, entries, totals);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                log.warn("Skipping unreadable entry {}: {}", file, exc.getMessage());
                return FileVisitResult.CONTINUE;
            }
        };

        try {
            // Detect a seed that is itself a symlink (or non-existent) before walkFileTree gets
            // a chance to descend into it. walkFileTree applied to a symlink would follow it
            // implicitly when handing the start path to preVisitDirectory.
            BasicFileAttributes startAttrs =
                Files.readAttributes(start, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);

            if (startAttrs.isSymbolicLink()) {
                if (!tooLong(start)) {
                    handleSymlink(start, sharedRoot, cfg, ids, entries, visitedKeys, totals);
                } else {
                    log.warn("Skipping symlink with overly long path: {}", start);
                }
                return;
            }

            // No FOLLOW_LINKS option: walkFileTree will surface symlinks via visitFile with
            // attrs.isSymbolicLink()==true, and the visitor will dispatch to handleSymlink.
            Files.walkFileTree(start, Set.of(), Integer.MAX_VALUE, visitor);
        } catch (IOException e) {
            log.warn("Walk of '{}' aborted: {}", start, e.getMessage());
        }
    }

    private void handleSymlink(Path link, Path sharedRoot, PlanConfig cfg, IdAllocator ids,
                               List<Manifest.Entry> entries, Set<Object> visitedKeys,
                               long[] totals) {
        String relPath = relativize(sharedRoot, link);
        try {
            Path rawTarget = Files.readSymbolicLink(link);

            // Resolve the link target to an absolute path so we can both (a) emit a relative
            // string (when the target is inside the shared root) and (b) check root containment
            // when followSymlinks=true.
            Path absTarget = link.getParent() == null
                ? rawTarget.toAbsolutePath().normalize()
                : link.getParent().resolve(rawTarget).toAbsolutePath().normalize();

            if (cfg.followSymlinks()) {
                if (!absTarget.startsWith(sharedRoot)) {
                    log.warn("Skipping symlink {} -> {} (target escapes shared root)",
                        link, absTarget);
                    return;
                }
                // Walk the target as if it were a real file/dir.
                if (!Files.exists(absTarget)) {
                    log.warn("Skipping dangling symlink {} -> {}", link, rawTarget);
                    return;
                }
                BasicFileAttributes attrs;
                try {
                    attrs = Files.readAttributes(absTarget, BasicFileAttributes.class);
                } catch (IOException ioe) {
                    log.warn("Cannot stat symlink target {} -> {}: {}", link, absTarget,
                        ioe.getMessage());
                    return;
                }
                if (!addVisited(visitedKeys, absTarget, attrs)) {
                    log.warn("Skipping symlink cycle: {} -> {}", link, absTarget);
                    return;
                }
                if (attrs.isRegularFile()) {
                    addFileEntry(absTarget, attrs, sharedRoot, cfg, ids, entries, totals);
                } else if (attrs.isDirectory()) {
                    walk(absTarget, sharedRoot, cfg, ids, entries, visitedKeys, totals);
                } else {
                    log.warn("Skipping symlink to non-regular/non-directory target: {} -> {}",
                        link, absTarget);
                }
                return;
            }

            // followSymlinks=false: emit a symlink entry. Prefer a target relative to the link's
            // parent directory (matching the on-disk literal when the link itself is relative),
            // falling back to the raw target string if relativization fails.
            String targetStr;
            if (rawTarget.isAbsolute()) {
                if (absTarget.startsWith(sharedRoot)) {
                    // Translate to a path relative to the shared root for portability across
                    // hosts.
                    targetStr = sharedRoot.relativize(absTarget).toString().replace('\\', '/');
                } else {
                    log.warn("Symlink {} points outside shared root to {} — keeping literal target",
                        link, absTarget);
                    targetStr = rawTarget.toString().replace('\\', '/');
                }
            } else {
                targetStr = rawTarget.toString().replace('\\', '/');
            }
            entries.add(Manifest.Entry.symlink(ids.next("s"), relPath, targetStr));
        } catch (IOException e) {
            log.warn("Cannot read symlink {}: {}", link, e.getMessage());
        }
    }

    private void addFileEntry(Path file, BasicFileAttributes attrs, Path sharedRoot,
                              PlanConfig cfg, IdAllocator ids, List<Manifest.Entry> entries,
                              long[] totals) {
        long size = attrs.size();
        long mtime = attrs.lastModifiedTime().toMillis();
        List<SidecarStore.Chunk> chunks = ChunkPlanner.plan(
            size, cfg.chunkSize(), cfg.largeThreshold(), cfg.chunkSizeLarge());
        String relPath = relativize(sharedRoot, file);
        entries.add(Manifest.Entry.file(ids.next("f"), relPath, size, mtime, chunks));
        totals[0] += size;
        totals[1] += 1L;
    }

    /**
     * Returns {@code true} if {@code path} (or its inode identity) was not previously seen.
     * Uses {@link BasicFileAttributes#fileKey()} as the primary identity and falls back to the
     * normalized absolute path string on filesystems that do not expose inode keys (Windows
     * mostly). The path-based fallback is sufficient for cycle detection because symlink loops
     * always go through a re-entry of an already-walked path.
     */
    private static boolean addVisited(Set<Object> visited, Path path,
                                      BasicFileAttributes attrs) {
        Object key = attrs.fileKey();
        if (key == null) {
            key = "p:" + path.toAbsolutePath().normalize().toString();
        }
        return visited.add(key);
    }

    private static boolean tooLong(Path p) {
        return p.toString().length() > MAX_PATH_LEN;
    }

    private static String relativize(Path sharedRoot, Path absolute) {
        Path normalized = absolute.toAbsolutePath().normalize();
        if (!normalized.startsWith(sharedRoot)) {
            // Should not happen — defensive fallback uses the platform string.
            return normalized.toString().replace('\\', '/');
        }
        Path rel = sharedRoot.relativize(normalized);
        String s = rel.toString().replace('\\', '/');
        return s;
    }

    /**
     * Configuration for a single planning pass. Sourced from the application's
     * {@code RuntimeConfig} after {@code ByteUnits.parse}-ing the human-readable size strings.
     *
     * @param chunkSize       small/medium chunk size in bytes; also acts as the threshold below
     *                        which the file is emitted as a single chunk
     * @param largeThreshold  size at which planning switches to {@code chunkSizeLarge}
     * @param chunkSizeLarge  chunk size for files {@literal >=} {@code largeThreshold}
     * @param followSymlinks  whether to traverse symlinks as regular files/dirs (with cycle
     *                        protection) instead of emitting them as symlink entries
     */
    public record PlanConfig(
        long chunkSize,
        long largeThreshold,
        long chunkSizeLarge,
        boolean followSymlinks
    ) {
        public PlanConfig {
            if (chunkSize <= 0L) {
                throw new IllegalArgumentException("chunkSize must be > 0, got " + chunkSize);
            }
            if (chunkSizeLarge <= 0L) {
                throw new IllegalArgumentException(
                    "chunkSizeLarge must be > 0, got " + chunkSizeLarge);
            }
            if (largeThreshold < chunkSize) {
                throw new IllegalArgumentException(
                    "largeThreshold (" + largeThreshold + ") must be >= chunkSize ("
                        + chunkSize + ")");
            }
        }
    }

    /**
     * Sequential id allocator: produces stable, short, type-prefixed ids ({@code "f1"},
     * {@code "d1"}, {@code "s1"}, ...). The prefix mirrors the example payload in
     * {@code data-formats.md}.
     */
    private static final class IdAllocator {
        private int file;
        private int dir;
        private int symlink;

        String next(String prefix) {
            return switch (prefix.toLowerCase(Locale.ROOT)) {
                case "f" -> "f" + (++file);
                case "d" -> "d" + (++dir);
                case "s" -> "s" + (++symlink);
                default -> throw new IllegalArgumentException("unknown id prefix: " + prefix);
            };
        }
    }
}
