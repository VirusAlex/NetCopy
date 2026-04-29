package dev.netcopy.fs;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ConflictResolverTest {

    // -------------------------------------------------------------------------------------------
    // SKIP
    // -------------------------------------------------------------------------------------------

    @Test
    void skipReturnsTargetWhenItDoesNotExist(@TempDir Path dir) {
        Path target = dir.resolve("absent.txt");
        Path resolved = ConflictResolver.resolve(target, ConflictPolicy.SKIP);
        assertSame(target, resolved);
    }

    @Test
    void skipReturnsNullWhenTargetExists(@TempDir Path dir) throws IOException {
        Path target = Files.write(dir.resolve("present.txt"), new byte[]{1});
        Path resolved = ConflictResolver.resolve(target, ConflictPolicy.SKIP);
        assertNull(resolved);
    }

    // -------------------------------------------------------------------------------------------
    // OVERWRITE
    // -------------------------------------------------------------------------------------------

    @Test
    void overwriteAlwaysReturnsTargetWhenAbsent(@TempDir Path dir) {
        Path target = dir.resolve("absent.txt");
        assertSame(target, ConflictResolver.resolve(target, ConflictPolicy.OVERWRITE));
    }

    @Test
    void overwriteAlwaysReturnsTargetWhenPresent(@TempDir Path dir) throws IOException {
        Path target = Files.write(dir.resolve("present.txt"), new byte[]{1});
        assertSame(target, ConflictResolver.resolve(target, ConflictPolicy.OVERWRITE));
    }

    // -------------------------------------------------------------------------------------------
    // RENAME
    // -------------------------------------------------------------------------------------------

    @Test
    void renameReturnsTargetUnchangedWhenItDoesNotExist(@TempDir Path dir) {
        Path target = dir.resolve("foo.txt");
        assertSame(target, ConflictResolver.resolve(target, ConflictPolicy.RENAME));
    }

    @Test
    void renameReturnsFirstSlotWhenOnlyOriginalExists(@TempDir Path dir) throws IOException {
        Path target = Files.write(dir.resolve("foo.txt"), new byte[]{1});
        Path resolved = ConflictResolver.resolve(target, ConflictPolicy.RENAME);
        assertNotNull(resolved);
        assertEquals(dir.resolve("foo (1).txt"), resolved);
    }

    @Test
    void renameSkipsTakenSlots(@TempDir Path dir) throws IOException {
        Path target = Files.write(dir.resolve("foo.txt"), new byte[]{1});
        Files.write(dir.resolve("foo (1).txt"), new byte[]{1});
        Files.write(dir.resolve("foo (2).txt"), new byte[]{1});
        Path resolved = ConflictResolver.resolve(target, ConflictPolicy.RENAME);
        assertEquals(dir.resolve("foo (3).txt"), resolved);
    }

    @Test
    void renameWithoutExtension(@TempDir Path dir) throws IOException {
        Path target = Files.write(dir.resolve("foo"), new byte[]{1});
        Path resolved = ConflictResolver.resolve(target, ConflictPolicy.RENAME);
        assertEquals(dir.resolve("foo (1)"), resolved);
    }

    @Test
    void renameMultiDotSplitsOnLastDot(@TempDir Path dir) throws IOException {
        // foo.tar.gz -> base = "foo.tar", ext = ".gz" -> foo.tar (1).gz
        Path target = Files.write(dir.resolve("foo.tar.gz"), new byte[]{1});
        Path resolved = ConflictResolver.resolve(target, ConflictPolicy.RENAME);
        assertEquals(dir.resolve("foo.tar (1).gz"), resolved);
    }

    @Test
    void renameDotfileTreatsLeadingDotAsBase(@TempDir Path dir) throws IOException {
        // ".hidden" has no real extension; lastIndexOf('.') == 0 should be treated as no-ext.
        Path target = Files.write(dir.resolve(".hidden"), new byte[]{1});
        Path resolved = ConflictResolver.resolve(target, ConflictPolicy.RENAME);
        assertEquals(dir.resolve(".hidden (1)"), resolved);
    }

    @Test
    void renameDotfileWithExtension(@TempDir Path dir) throws IOException {
        // ".hidden.bak" -> base = ".hidden", ext = ".bak"
        Path target = Files.write(dir.resolve(".hidden.bak"), new byte[]{1});
        Path resolved = ConflictResolver.resolve(target, ConflictPolicy.RENAME);
        assertEquals(dir.resolve(".hidden (1).bak"), resolved);
    }

    @Test
    void renameIsIdempotentBetweenInvocations(@TempDir Path dir) throws IOException {
        // Calling resolve twice without any side effects must return the same answer — the
        // contract is purely a query. (Race-conditions vs. external creators are documented as
        // acceptable; SafeFileOps.atomicRename has the defense-in-depth.)
        Path target = Files.write(dir.resolve("foo.txt"), new byte[]{1});
        Path first = ConflictResolver.resolve(target, ConflictPolicy.RENAME);
        Path second = ConflictResolver.resolve(target, ConflictPolicy.RENAME);
        assertEquals(first, second);
    }

    // -------------------------------------------------------------------------------------------
    // null arg validation
    // -------------------------------------------------------------------------------------------

    @Test
    void nullTargetIsRejected() {
        NullPointerException ex = assertThrows(NullPointerException.class,
            () -> ConflictResolver.resolve(null, ConflictPolicy.SKIP));
        assertEquals("target", ex.getMessage());
    }

    @Test
    void nullPolicyIsRejected(@TempDir Path dir) {
        Path target = dir.resolve("foo.txt");
        NullPointerException ex = assertThrows(NullPointerException.class,
            () -> ConflictResolver.resolve(target, null));
        assertEquals("policy", ex.getMessage());
    }
}
