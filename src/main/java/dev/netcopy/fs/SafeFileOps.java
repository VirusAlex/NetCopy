package dev.netcopy.fs;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Objects;

/**
 * The single sanctioned entry point for any filesystem mutation in NetCopy production code.
 *
 * <p>The class is whitelisted by {@code dev.netcopy.ArchitectureTest} as one of the few places
 * allowed to call {@link Files#move(Path, Path, java.nio.file.CopyOption...)} or use
 * {@link StandardCopyOption#REPLACE_EXISTING}. Anywhere else such calls are an architectural
 * regression.
 *
 * <p>The contract is frozen — see {@code tasks/contracts/interfaces.md} (section
 * {@code fs/SafeFileOps}).
 */
public final class SafeFileOps {

    private SafeFileOps() {}

    /**
     * Creates {@code dir} (and parent directories) after verifying that it lies inside one of the
     * trusted {@code receiveRoots}. If the candidate escapes every root, a {@link SecurityException}
     * is raised <em>before</em> any filesystem call is made.
     *
     * @throws SecurityException if {@code dir} is not contained in any element of {@code receiveRoots}
     * @throws UncheckedIOException for underlying I/O errors
     */
    public static void createDirectories(Path dir, List<Path> receiveRoots) {
        Objects.requireNonNull(dir, "dir");
        Objects.requireNonNull(receiveRoots, "receiveRoots");
        if (receiveRoots.isEmpty()) {
            throw new SecurityException("no receiveRoots configured; refusing to create " + dir);
        }
        Path absDir = dir.toAbsolutePath().normalize();
        boolean inside = false;
        for (Path root : receiveRoots) {
            Objects.requireNonNull(root, "receiveRoot");
            Path absRoot = root.toAbsolutePath().normalize();
            if (absDir.startsWith(absRoot)) {
                inside = true;
                break;
            }
        }
        if (!inside) {
            throw new SecurityException("refusing to create directory outside receive roots: " + absDir);
        }
        try {
            Files.createDirectories(absDir);
        } catch (IOException e) {
            throw new UncheckedIOException("createDirectories failed for " + absDir, e);
        }
    }

    /**
     * Opens (creates if missing) a {@link FileChannel} on {@code partial} for read-write access and
     * pre-allocates it to {@code preallocatedSize} bytes via {@link RandomAccessFile#setLength(long)}
     * — which produces a sparse file on filesystems that support it.
     *
     * <p><strong>Note:</strong> {@link RandomAccessFile#setLength(long)} can both grow and shrink a
     * file. Shrinking is forbidden by the architecture rules in production; this method is the only
     * site that calls {@code setLength} and it is whitelisted because the size is used purely to
     * grow the partial.
     *
     * @param partial          target partial file (created if absent)
     * @param preallocatedSize non-negative size to pre-allocate, in bytes
     * @return an open {@link FileChannel} positioned at offset 0; caller is responsible for closing
     */
    public static FileChannel openWritePartial(Path partial, long preallocatedSize) {
        Objects.requireNonNull(partial, "partial");
        if (preallocatedSize < 0) {
            throw new IllegalArgumentException("preallocatedSize must be >= 0: " + preallocatedSize);
        }
        try {
            // RandomAccessFile is the simplest portable way to get a FileChannel that supports
            // setLength() for sparse pre-allocation.
            @SuppressWarnings("resource") // intentionally leaked: the channel keeps it alive
            RandomAccessFile raf = new RandomAccessFile(partial.toFile(), "rw");
            raf.setLength(preallocatedSize);
            return raf.getChannel();
        } catch (IOException e) {
            throw new UncheckedIOException("openWritePartial failed for " + partial, e);
        }
    }

    /**
     * Atomically renames {@code partial} to {@code target}.
     *
     * <ul>
     *   <li>For {@link ConflictPolicy#OVERWRITE}: uses {@code REPLACE_EXISTING + ATOMIC_MOVE}. This
     *       is the <strong>only</strong> place in production code where {@code REPLACE_EXISTING} is
     *       allowed. The architecture test whitelists this class explicitly.</li>
     *   <li>For {@link ConflictPolicy#SKIP} and {@link ConflictPolicy#RENAME}: uses {@code
     *       ATOMIC_MOVE} only — the caller is responsible for ensuring {@code target} does not
     *       exist (e.g. by picking a fresh name beforehand).</li>
     * </ul>
     *
     * @throws UncheckedIOException if the underlying move fails (target exists, cross-device, etc.)
     */
    public static void atomicRename(Path partial, Path target, ConflictPolicy policy) {
        Objects.requireNonNull(partial, "partial");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(policy, "policy");
        try {
            switch (policy) {
                case OVERWRITE -> Files.move(partial, target,
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                case SKIP, RENAME -> {
                    // Defense-in-depth: SKIP/RENAME require the caller (typically ConflictResolver)
                    // to have picked a free target name. We re-check here because Files.move(...,
                    // ATOMIC_MOVE) without REPLACE_EXISTING is *not* portable: on Linux it throws
                    // FileAlreadyExistsException when the target exists, but on Windows the JDK
                    // implements ATOMIC_MOVE via MoveFileEx(MOVEFILE_REPLACE_EXISTING) and silently
                    // overwrites the target. Failing fast here gives identical semantics on both
                    // OSes and prevents accidental data loss if the caller's pre-check raced.
                    if (Files.exists(target)) {
                        throw new java.nio.file.FileAlreadyExistsException(target.toString());
                    }
                    Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(
                "atomicRename failed: " + partial + " -> " + target + " [" + policy + "]", e);
        }
    }

    /**
     * Creates a symbolic link at {@code link} pointing at {@code target}. The {@code target} string
     * is interpreted by the filesystem as-is — typically a relative path within the same receive
     * root. No traversal validation is performed here; callers are expected to have computed the
     * link location through {@link dev.netcopy.config.PathResolver}.
     */
    public static void createSymbolicLink(Path link, String target) {
        Objects.requireNonNull(link, "link");
        Objects.requireNonNull(target, "target");
        try {
            Files.createSymbolicLink(link, Paths.get(target));
        } catch (IOException e) {
            throw new UncheckedIOException(
                "createSymbolicLink failed: " + link + " -> " + target, e);
        }
    }
}
