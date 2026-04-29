package dev.netcopy.fs;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class SafeFileOpsTest {

    // -------------------------------------------------------------------------------------------
    // createDirectories
    // -------------------------------------------------------------------------------------------

    @Test
    void createDirectoriesUnderReceiveRootSucceeds(@TempDir Path receive) {
        Path target = receive.resolve("a/b/c");
        SafeFileOps.createDirectories(target, List.of(receive));
        assertTrue(Files.isDirectory(target));
    }

    @Test
    void createDirectoriesOutsideReceiveRootIsBlocked(@TempDir Path receive, @TempDir Path other) {
        Path outside = other.resolve("evil");
        assertThrows(SecurityException.class,
            () -> SafeFileOps.createDirectories(outside, List.of(receive)));
        assertFalse(Files.exists(outside));
    }

    @Test
    void createDirectoriesWithEmptyReceiveRootsIsBlocked(@TempDir Path tmp) {
        Path target = tmp.resolve("anything");
        assertThrows(SecurityException.class,
            () -> SafeFileOps.createDirectories(target, List.of()));
    }

    @Test
    void createDirectoriesAcceptsAnyOfMultipleRoots(@TempDir Path r1, @TempDir Path r2) {
        Path target = r2.resolve("nested");
        SafeFileOps.createDirectories(target, List.of(r1, r2));
        assertTrue(Files.isDirectory(target));
    }

    @Test
    void createDirectoriesRejectsTraversalEvenIfRootMatchesPrefix(@TempDir Path receive) {
        // A path like ".../receive/../escape" normalises to outside the root.
        Path traversal = receive.resolve("..").resolve("escape");
        assertThrows(SecurityException.class,
            () -> SafeFileOps.createDirectories(traversal, List.of(receive)));
    }

    // -------------------------------------------------------------------------------------------
    // openWritePartial
    // -------------------------------------------------------------------------------------------

    @Test
    void openWritePartialPreallocatesSize(@TempDir Path dir) throws IOException {
        Path partial = dir.resolve("data.partial");
        try (FileChannel ch = SafeFileOps.openWritePartial(partial, 4096)) {
            assertNotNull(ch);
            assertEquals(4096L, ch.size());
        }
        assertEquals(4096L, Files.size(partial));
    }

    @Test
    void openWritePartialAllowsZeroSize(@TempDir Path dir) throws IOException {
        Path partial = dir.resolve("zero.partial");
        try (FileChannel ch = SafeFileOps.openWritePartial(partial, 0)) {
            assertEquals(0L, ch.size());
        }
    }

    @Test
    void openWritePartialAllowsRandomAccessWrites(@TempDir Path dir) throws IOException {
        Path partial = dir.resolve("rw.partial");
        try (FileChannel ch = SafeFileOps.openWritePartial(partial, 16)) {
            ByteBuffer buf = ByteBuffer.wrap(new byte[]{1, 2, 3, 4});
            ch.write(buf, 8);
        }
        byte[] bytes = Files.readAllBytes(partial);
        assertEquals(16, bytes.length);
        assertEquals(1, bytes[8]);
        assertEquals(4, bytes[11]);
    }

    @Test
    void openWritePartialRejectsNegativeSize(@TempDir Path dir) {
        Path partial = dir.resolve("bad.partial");
        assertThrows(IllegalArgumentException.class,
            () -> SafeFileOps.openWritePartial(partial, -1));
    }

    // -------------------------------------------------------------------------------------------
    // atomicRename
    // -------------------------------------------------------------------------------------------

    @Test
    void atomicRenameMovesPartialToTarget(@TempDir Path dir) throws IOException {
        Path partial = Files.write(dir.resolve("part"), new byte[]{1, 2, 3});
        Path target = dir.resolve("final");
        SafeFileOps.atomicRename(partial, target, ConflictPolicy.SKIP);
        assertFalse(Files.exists(partial));
        assertTrue(Files.exists(target));
        assertEquals(3, Files.size(target));
    }

    @Test
    void atomicRenameSkipFailsIfTargetExists(@TempDir Path dir) throws IOException {
        Path partial = Files.write(dir.resolve("part"), new byte[]{1});
        Path target = Files.write(dir.resolve("final"), new byte[]{9, 9, 9});
        // Without REPLACE_EXISTING, moving onto an existing file must fail.
        assertThrows(UncheckedIOException.class,
            () -> SafeFileOps.atomicRename(partial, target, ConflictPolicy.SKIP));
        // Target is preserved.
        assertEquals(3, Files.size(target));
    }

    @Test
    void atomicRenameRenameFailsIfTargetExists(@TempDir Path dir) throws IOException {
        Path partial = Files.write(dir.resolve("part"), new byte[]{1});
        Path target = Files.write(dir.resolve("final"), new byte[]{9, 9});
        assertThrows(UncheckedIOException.class,
            () -> SafeFileOps.atomicRename(partial, target, ConflictPolicy.RENAME));
        assertEquals(2, Files.size(target));
    }

    @Test
    void atomicRenameOverwriteReplacesExistingTarget(@TempDir Path dir) throws IOException {
        Path partial = Files.write(dir.resolve("part"), new byte[]{1, 2, 3, 4});
        Path target = Files.write(dir.resolve("final"), new byte[]{9});
        SafeFileOps.atomicRename(partial, target, ConflictPolicy.OVERWRITE);
        assertFalse(Files.exists(partial));
        assertEquals(4, Files.size(target));
    }

    @Test
    void atomicRenameNullPolicyRejected(@TempDir Path dir) throws IOException {
        Path partial = Files.write(dir.resolve("p"), new byte[]{1});
        Path target = dir.resolve("t");
        assertThrows(NullPointerException.class,
            () -> SafeFileOps.atomicRename(partial, target, null));
    }

    // -------------------------------------------------------------------------------------------
    // createSymbolicLink
    // -------------------------------------------------------------------------------------------

    @Test
    void createSymbolicLinkPointsAtTarget(@TempDir Path dir) throws IOException {
        Path target = Files.write(dir.resolve("real.txt"), new byte[]{42});
        Path link = dir.resolve("link.txt");
        try {
            SafeFileOps.createSymbolicLink(link, "real.txt");
        } catch (UncheckedIOException e) {
            // Windows usually requires elevated privileges to create symlinks; skip if so.
            assumeTrue(false, "symlink creation not permitted on this platform: " + e.getMessage());
        }
        assertTrue(Files.isSymbolicLink(link));
        assertEquals(java.nio.file.Paths.get("real.txt"), Files.readSymbolicLink(link));
        assertEquals(42, Files.readAllBytes(link)[0]);
    }
}
