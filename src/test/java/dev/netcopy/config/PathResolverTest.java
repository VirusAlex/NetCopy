package dev.netcopy.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PathResolverTest {

    @Test
    void resolvesPlainRelativePath(@TempDir Path root) {
        PathResolver pr = new PathResolver(List.of(), List.of(root));
        Path resolved = pr.resolve(root, "foo/bar.txt");
        assertEquals(root.toAbsolutePath().normalize().resolve("foo/bar.txt"), resolved);
    }

    @Test
    void resolvesLeadingSlashAsRelative(@TempDir Path root) {
        PathResolver pr = new PathResolver(List.of(), List.of(root));
        Path resolved = pr.resolve(root, "/foo/bar.txt");
        assertEquals(root.toAbsolutePath().normalize().resolve("foo/bar.txt"), resolved);
    }

    @Test
    void resolvesEmptyStringToRoot(@TempDir Path root) {
        PathResolver pr = new PathResolver(List.of(), List.of(root));
        assertEquals(root.toAbsolutePath().normalize(), pr.resolve(root, ""));
    }

    @Test
    void resolvesDotToRoot(@TempDir Path root) {
        PathResolver pr = new PathResolver(List.of(), List.of(root));
        assertEquals(root.toAbsolutePath().normalize(), pr.resolve(root, "."));
    }

    @Test
    void traversalViaDotDotIsRejected(@TempDir Path root) {
        PathResolver pr = new PathResolver(List.of(), List.of(root));
        assertThrows(SecurityException.class, () -> pr.resolve(root, "../etc/passwd"));
        assertThrows(SecurityException.class, () -> pr.resolve(root, "foo/../../bar"));
        assertThrows(SecurityException.class, () -> pr.resolve(root, "/../etc/passwd"));
    }

    @Test
    void innerDotDotThatStaysWithinRootIsAllowed(@TempDir Path root) {
        PathResolver pr = new PathResolver(List.of(), List.of(root));
        Path resolved = pr.resolve(root, "foo/bar/../baz");
        assertEquals(root.toAbsolutePath().normalize().resolve("foo/baz"), resolved);
    }

    @Test
    void absolutePathWithWindowsDriveLetterIsRejected(@TempDir Path root) {
        PathResolver pr = new PathResolver(List.of(), List.of(root));
        // Drive-letter prefix is treated as absolute on Windows by Paths.get; on POSIX it is a
        // valid relative segment ("C:") that resolves under root and stays inside, so we only
        // assert the negative behaviour on Windows.
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        if (windows) {
            assertThrows(SecurityException.class, () -> pr.resolve(root, "C:\\Windows\\System32"));
        }
    }

    @Test
    void symlinkEscapeStillCaughtByNormalization(@TempDir Path root) throws Exception {
        // PathResolver does not follow symlinks (by design — that's SafeFileOps' job at write
        // time), but it must still reject lexical traversal even if a symlink is in the way.
        Path inside = root.resolve("inside");
        Files.createDirectories(inside);
        PathResolver pr = new PathResolver(List.of(), List.of(root));
        assertThrows(SecurityException.class, () -> pr.resolve(root, "inside/../../outside"));
    }

    @Test
    void rootListsArePreserved(@TempDir Path a, @TempDir Path b) {
        PathResolver pr = new PathResolver(List.of(a), List.of(b));
        assertEquals(1, pr.sharedRoots().size());
        assertEquals(1, pr.receiveRoots().size());
        assertEquals(a.toAbsolutePath().normalize(), pr.sharedRoot(0));
        assertEquals(b.toAbsolutePath().normalize(), pr.receiveRoot(0));
    }

    @Test
    void rootListsAreImmutable(@TempDir Path a) {
        PathResolver pr = new PathResolver(List.of(a), List.of(a));
        assertThrows(UnsupportedOperationException.class, () -> pr.sharedRoots().add(a));
        assertThrows(UnsupportedOperationException.class, () -> pr.receiveRoots().add(a));
    }

    @Test
    void nullArgumentsRejected(@TempDir Path root) {
        PathResolver pr = new PathResolver(List.of(), List.of(root));
        assertThrows(NullPointerException.class, () -> pr.resolve(null, "x"));
        assertThrows(NullPointerException.class, () -> pr.resolve(root, null));
        assertThrows(NullPointerException.class, () -> new PathResolver(null, List.of()));
        assertThrows(NullPointerException.class, () -> new PathResolver(List.of(), null));
    }

    @Test
    void resolvedPathIsAbsoluteAndStartsWithRoot(@TempDir Path root) {
        PathResolver pr = new PathResolver(List.of(), List.of(root));
        Path resolved = pr.resolve(root, "deep/nested/file.bin");
        assertTrue(resolved.isAbsolute());
        assertTrue(resolved.startsWith(root.toAbsolutePath().normalize()));
    }

    @Test
    void resolveAcceptsMultipleLeadingSlashes(@TempDir Path root) {
        PathResolver pr = new PathResolver(List.of(), List.of(root));
        Path resolved = pr.resolve(root, "///foo");
        assertEquals(root.toAbsolutePath().normalize().resolve("foo"), resolved);
    }
}
