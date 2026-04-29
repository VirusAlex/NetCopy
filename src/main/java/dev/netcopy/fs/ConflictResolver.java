package dev.netcopy.fs;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Pure helper that decides the final {@link Path} a transfer should land on, given a desired
 * target and a {@link ConflictPolicy}.
 *
 * <p>This class performs only filesystem <em>queries</em> ({@link Files#exists(Path,
 * java.nio.file.LinkOption...)}); it never mutates anything. The actual rename is delegated to
 * {@link SafeFileOps#atomicRename(Path, Path, ConflictPolicy)}, which has its own
 * defense-in-depth check for {@code SKIP} / {@code RENAME} so a race between the
 * {@code Files.exists} probe here and the move call there cannot silently overwrite data.
 *
 * <p>Naming for {@link ConflictPolicy#RENAME}: the basename / extension split uses the
 * <em>last</em> dot-section as the extension, so {@code foo.tar.gz} is split into
 * {@code base = "foo.tar"} and {@code ext = ".gz"} — yielding {@code foo.tar (1).gz}. Files
 * whose name starts with a dot and contains no other dot (e.g. {@code .hidden}) are treated as
 * having no extension, so they become {@code .hidden (1)}.
 */
public final class ConflictResolver {

    private ConflictResolver() {}

    /**
     * Returns the path that should be used as the final target.
     *
     * <ul>
     *   <li>{@link ConflictPolicy#SKIP}: returns {@code null} if {@code target} already exists,
     *       otherwise returns {@code target} unchanged.</li>
     *   <li>{@link ConflictPolicy#RENAME}: returns {@code target} if it does not exist, otherwise
     *       walks {@code base + " (1)" + ext}, {@code base + " (2)" + ext}, ... until the first
     *       free name and returns it.</li>
     *   <li>{@link ConflictPolicy#OVERWRITE}: returns {@code target} unchanged. The caller is
     *       expected to use {@link SafeFileOps#atomicRename(Path, Path, ConflictPolicy)} with
     *       {@link ConflictPolicy#OVERWRITE} to actually replace the existing file.</li>
     * </ul>
     *
     * @throws NullPointerException if {@code target} or {@code policy} is {@code null}
     */
    public static Path resolve(Path target, ConflictPolicy policy) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(policy, "policy");
        return switch (policy) {
            case SKIP -> Files.exists(target) ? null : target;
            case OVERWRITE -> target;
            case RENAME -> resolveRename(target);
        };
    }

    private static Path resolveRename(Path target) {
        if (!Files.exists(target)) {
            return target;
        }
        Path parent = target.getParent();
        String name = target.getFileName().toString();
        String base;
        String ext;
        int dot = name.lastIndexOf('.');
        // A leading dot (e.g. ".hidden") is treated as part of the base, not as an extension
        // separator — there is no extension in that case.
        if (dot <= 0) {
            base = name;
            ext = "";
        } else {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        for (int n = 1; n > 0; n++) {
            String candidateName = base + " (" + n + ")" + ext;
            Path candidate = (parent == null) ? Path.of(candidateName) : parent.resolve(candidateName);
            if (!Files.exists(candidate)) {
                return candidate;
            }
        }
        // Practically unreachable: would require Integer.MAX_VALUE existing siblings.
        throw new IllegalStateException("could not find a free rename slot for " + target);
    }
}
