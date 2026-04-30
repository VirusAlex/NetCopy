package dev.netcopy.config;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Resolves user-supplied paths against a known set of trusted roots while guarding against directory
 * traversal. Together with {@code dev.netcopy.fs.SafeFileOps}, this is the only sanctioned entry point
 * for converting external strings into filesystem locations inside NetCopy.
 *
 * <p>The contract is frozen — see {@code tasks/contracts/interfaces.md} (section
 * {@code config/PathResolver}).
 *
 * <h2>Resolution rules</h2>
 * <ol>
 *   <li>{@code userPath} may be relative ({@code "foo/bar"}) or rooted with a leading {@code '/'}
 *       ({@code "/foo/bar"}); the leading slash is treated as "relative to {@code root}", not as
 *       an absolute filesystem path.</li>
 *   <li>The result is normalized; any path containing {@code ..} that escapes {@code root}
 *       triggers {@link SecurityException}.</li>
 *   <li>Both {@code root} and the resolved path are converted to absolute, normalized form before
 *       comparison; the resolved path must {@link Path#startsWith(Path)} the absolute root.</li>
 * </ol>
 *
 * <p>The resolver does <strong>not</strong> consult the filesystem — symlink-escape detection is the
 * responsibility of {@code SafeFileOps} (which inspects {@code receiveRoots}) and the manifest
 * planner (which inspects {@code sharedRoots} during scans).
 */
public final class PathResolver {

    private final List<Path> sharedRoots;
    private final List<Path> receiveRoots;

    public PathResolver(List<Path> sharedRoots, List<Path> receiveRoots) {
        Objects.requireNonNull(sharedRoots, "sharedRoots");
        Objects.requireNonNull(receiveRoots, "receiveRoots");
        this.sharedRoots = List.copyOf(normalizeAll(sharedRoots));
        this.receiveRoots = List.copyOf(normalizeAll(receiveRoots));
    }

    /**
     * Resolves {@code userPath} under {@code root}, throwing {@link SecurityException} when the
     * resulting path escapes {@code root} (via {@code ..} segments, an absolute component, or the
     * normalized form leaving the root subtree).
     *
     * @param root     a trusted base directory; need not be one of {@link #sharedRoots()} /
     *                 {@link #receiveRoots()} (callers may pass a sub-tree of one of them)
     * @param userPath user-supplied path; may be empty (resolves to {@code root}), relative, or
     *                 leading-slash relative ({@code "/foo"} -&gt; {@code root/foo})
     * @return absolute, normalized {@link Path} guaranteed to start with the absolute, normalized
     *         {@code root}
     * @throws SecurityException    if {@code userPath} escapes {@code root}
     * @throws NullPointerException if either argument is {@code null}
     * @throws IllegalArgumentException if {@code userPath} is not a valid path syntactically
     */
    public Path resolve(Path root, String userPath) {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(userPath, "userPath");

        // Defense-in-depth: explicit reject of NUL bytes. The JDK's syscall layer rejects them
        // anyway (linux open(2) returns ENOENT, Windows returns ERROR_INVALID_NAME), but a fast
        // upfront 400 here keeps NUL-poisoned paths out of logs / error messages and closes the
        // door on JNI-style code paths that might bypass the syscall check.
        if (userPath.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("userPath contains a NUL byte");
        }

        Path absRoot = root.toAbsolutePath().normalize();

        // Strip a single leading "/" so that "/foo" is treated as "foo" relative to root,
        // never as a filesystem-absolute path. Backslash variant is accepted on Windows-like FSes
        // since Path.of is FS-aware; we strip it explicitly to avoid surprises.
        String trimmed = userPath;
        while (!trimmed.isEmpty() && (trimmed.charAt(0) == '/' || trimmed.charAt(0) == '\\')) {
            trimmed = trimmed.substring(1);
        }

        Path candidateRel;
        try {
            candidateRel = Paths.get(trimmed);
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("userPath is not a valid path: " + userPath, e);
        }
        if (candidateRel.isAbsolute()) {
            // We already trimmed leading slashes; an absolute result here means the path carries
            // a filesystem root (e.g. drive letter on Windows). That is an attempted escape.
            throw new SecurityException("userPath must not be absolute: " + userPath);
        }

        Path resolved = absRoot.resolve(candidateRel).normalize();
        if (!resolved.startsWith(absRoot)) {
            throw new SecurityException(
                "userPath escapes root: '" + userPath + "' resolves outside '" + absRoot + "'");
        }
        return resolved;
    }

    /** @return the shared root at {@code idx} (the original list order). */
    public Path sharedRoot(int idx) {
        return sharedRoots.get(idx);
    }

    /** @return the receive root at {@code idx} (the original list order). */
    public Path receiveRoot(int idx) {
        return receiveRoots.get(idx);
    }

    /** @return immutable view of all configured shared roots in their declared order. */
    public List<Path> sharedRoots() {
        return sharedRoots;
    }

    /** @return immutable view of all configured receive roots in their declared order. */
    public List<Path> receiveRoots() {
        return receiveRoots;
    }

    private static List<Path> normalizeAll(List<Path> in) {
        List<Path> out = new ArrayList<>(in.size());
        for (Path p : in) {
            Objects.requireNonNull(p, "root entry");
            out.add(p.toAbsolutePath().normalize());
        }
        return out;
    }
}
