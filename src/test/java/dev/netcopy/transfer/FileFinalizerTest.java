package dev.netcopy.transfer;

import dev.netcopy.fs.ConflictPolicy;
import dev.netcopy.hash.HashMismatchException;
import dev.netcopy.state.FileSidecarStore;
import dev.netcopy.state.Sidecar;
import dev.netcopy.state.SidecarStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileFinalizerTest {

    private static final long MTIME = 1_700_000_000L;

    // ---------------------------------------------------------------------------------------------
    // Happy path
    // ---------------------------------------------------------------------------------------------

    @Test
    void finalize_hashMatches_renamesPartialAndDeletesSidecar(@TempDir Path tmp) throws IOException {
        byte[] payload = randomBytes(4_096, 0xDEADBEEFL);
        Path target = tmp.resolve("happy.bin");

        FileSidecarStore store = new FileSidecarStore();
        Sidecar sidecar = createSidecarWithPayload(store, target, payload);
        Path sidecarDir = sidecar.dir();
        Path partial = sidecar.partial();

        byte[] expected = sha256Of(payload);
        store.close(sidecar);

        FileFinalizer.FinalizeResult result =
            FileFinalizer.finalize(sidecar, target, ConflictPolicy.OVERWRITE, expected);

        // Target now holds the bytes; partial and sidecar dir are gone.
        assertTrue(Files.isRegularFile(target), "target file should exist after finalize");
        assertArrayEquals(payload, Files.readAllBytes(target), "target content matches payload");
        assertFalse(Files.exists(partial), "data.partial removed by atomic rename");
        assertFalse(Files.exists(sidecarDir), "sidecar dir cleaned up");

        // FinalizeResult is consistent.
        assertEquals(payload.length, result.size());
        assertEquals(target, result.target());
        assertEquals(HexFormat.of().formatHex(expected), result.hashHex());
    }

    @Test
    void finalize_emptyFile_hashesEmptyAndRenamesCleanly(@TempDir Path tmp) throws IOException {
        Path target = tmp.resolve("empty.bin");

        FileSidecarStore store = new FileSidecarStore();
        // Zero-size file: no chunks in the plan. FileSidecarStore accepts an empty plan; the
        // bitmap is sized 0/8 = 0 bytes and chunks.bitmap ends up empty.
        Sidecar sidecar = createSidecarWithPayload(store, target, new byte[0]);
        Path sidecarDir = sidecar.dir();
        store.close(sidecar);

        byte[] expected = sha256Of(new byte[0]);
        FileFinalizer.FinalizeResult result =
            FileFinalizer.finalize(sidecar, target, ConflictPolicy.OVERWRITE, expected);

        assertTrue(Files.isRegularFile(target));
        assertEquals(0L, Files.size(target));
        assertFalse(Files.exists(sidecarDir));
        assertEquals(0L, result.size());
        assertEquals(HexFormat.of().formatHex(expected), result.hashHex());
    }

    // ---------------------------------------------------------------------------------------------
    // Hash mismatch: partial + sidecar must survive so the caller can retry.
    // ---------------------------------------------------------------------------------------------

    @Test
    void finalize_hashMismatch_throwsAndLeavesPartialIntact(@TempDir Path tmp) throws IOException {
        byte[] payload = randomBytes(2_048, 1L);
        Path target = tmp.resolve("corrupt.bin");

        FileSidecarStore store = new FileSidecarStore();
        Sidecar sidecar = createSidecarWithPayload(store, target, payload);
        Path partial = sidecar.partial();
        Path sidecarDir = sidecar.dir();
        store.close(sidecar);

        byte[] wrongHash = sha256Of(new byte[]{0x00});
        // Sanity: must actually disagree.
        assertFalse(java.util.Arrays.equals(wrongHash, sha256Of(payload)));

        assertThrows(HashMismatchException.class,
            () -> FileFinalizer.finalize(sidecar, target, ConflictPolicy.OVERWRITE, wrongHash));

        // Nothing was renamed: partial and sidecar are still on disk, target is not.
        assertTrue(Files.isRegularFile(partial), "partial must survive a hash mismatch");
        assertTrue(Files.isDirectory(sidecarDir), "sidecar dir must survive a hash mismatch");
        assertFalse(Files.exists(target), "target must not be created on hash mismatch");
        // Partial bytes are unchanged so a re-pull / re-verify is still meaningful.
        assertArrayEquals(payload, Files.readAllBytes(partial));
    }

    // ---------------------------------------------------------------------------------------------
    // Conflict policies
    // ---------------------------------------------------------------------------------------------

    @Test
    void finalize_overwritePolicy_replacesExistingTarget(@TempDir Path tmp) throws IOException {
        byte[] oldBytes = "OLD CONTENT".getBytes();
        byte[] newBytes = randomBytes(1_500, 42L);
        Path target = tmp.resolve("over.bin");
        Files.write(target, oldBytes);

        FileSidecarStore store = new FileSidecarStore();
        Sidecar sidecar = createSidecarWithPayload(store, target, newBytes);
        Path sidecarDir = sidecar.dir();
        store.close(sidecar);

        FileFinalizer.finalize(sidecar, target, ConflictPolicy.OVERWRITE, sha256Of(newBytes));

        assertArrayEquals(newBytes, Files.readAllBytes(target),
            "target should now hold the new payload, not the pre-existing one");
        assertFalse(Files.exists(sidecarDir));
    }

    @Test
    void finalize_skipPolicy_failsIfTargetExists(@TempDir Path tmp) throws IOException {
        // FileFinalizer is invoked by the engine only after ConflictResolver has cleared the way.
        // If the caller mis-uses SKIP against an existing target, SafeFileOps trips and we expose
        // a checked IOException; verify both the failure mode and the fact that nothing leaked.
        byte[] existing = "DO-NOT-TOUCH".getBytes();
        byte[] payload = randomBytes(800, 7L);
        Path target = tmp.resolve("skip.bin");
        Files.write(target, existing);

        FileSidecarStore store = new FileSidecarStore();
        Sidecar sidecar = createSidecarWithPayload(store, target, payload);
        Path partial = sidecar.partial();
        Path sidecarDir = sidecar.dir();
        store.close(sidecar);

        IOException ex = assertThrows(IOException.class,
            () -> FileFinalizer.finalize(sidecar, target, ConflictPolicy.SKIP, sha256Of(payload)));
        assertTrue(ex instanceof FileAlreadyExistsException
                || ex.getCause() instanceof FileAlreadyExistsException
                || ex.getMessage().contains(target.toString()),
            "expected FileAlreadyExistsException-flavoured failure, got: " + ex);

        assertArrayEquals(existing, Files.readAllBytes(target),
            "existing target must be untouched on a SKIP-against-existing");
        // Partial and sidecar still live so caller can retry / clean up explicitly.
        assertTrue(Files.isRegularFile(partial));
        assertTrue(Files.isDirectory(sidecarDir));
    }

    @Test
    void finalize_renamePolicy_failsIfTargetExists(@TempDir Path tmp) throws IOException {
        // RENAME is the same as SKIP at this layer: the caller (ConflictResolver) is expected to
        // pick a fresh target name, and if it doesn't, SafeFileOps refuses to clobber.
        byte[] existing = "ORIGINAL".getBytes();
        byte[] payload = randomBytes(600, 99L);
        Path target = tmp.resolve("rename.bin");
        Files.write(target, existing);

        FileSidecarStore store = new FileSidecarStore();
        Sidecar sidecar = createSidecarWithPayload(store, target, payload);
        Path partial = sidecar.partial();
        Path sidecarDir = sidecar.dir();
        store.close(sidecar);

        IOException ex = assertThrows(IOException.class,
            () -> FileFinalizer.finalize(sidecar, target, ConflictPolicy.RENAME, sha256Of(payload)));
        assertTrue(ex instanceof FileAlreadyExistsException
                || ex.getCause() instanceof FileAlreadyExistsException
                || ex.getMessage().contains(target.toString()),
            "expected FileAlreadyExistsException-flavoured failure, got: " + ex);

        assertArrayEquals(existing, Files.readAllBytes(target));
        assertTrue(Files.isRegularFile(partial));
        assertTrue(Files.isDirectory(sidecarDir));
    }

    @Test
    void finalize_renamePolicy_succeedsToFreshTarget(@TempDir Path tmp) throws IOException {
        // Mirror the engine-side flow: caller has already picked a fresh name, so RENAME at this
        // layer is a plain atomic move that must succeed.
        byte[] payload = randomBytes(900, 17L);
        Path freshTarget = tmp.resolve("fresh.bin");

        FileSidecarStore store = new FileSidecarStore();
        Sidecar sidecar = createSidecarWithPayload(store, freshTarget, payload);
        Path sidecarDir = sidecar.dir();
        store.close(sidecar);

        FileFinalizer.finalize(sidecar, freshTarget, ConflictPolicy.RENAME, sha256Of(payload));
        assertArrayEquals(payload, Files.readAllBytes(freshTarget));
        assertFalse(Files.exists(sidecarDir));
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    /**
     * Creates a sidecar via the production {@link FileSidecarStore}, writes {@code payload} into
     * {@code data.partial} as a single chunk and marks that chunk done. The returned sidecar has
     * its file channels still open — caller must invoke {@code store.close(sidecar)} before
     * passing it to {@link FileFinalizer#finalize}.
     */
    private static Sidecar createSidecarWithPayload(FileSidecarStore store,
                                                    Path target,
                                                    byte[] payload) throws IOException {
        long size = payload.length;
        List<SidecarStore.Chunk> plan = size == 0
            ? List.of()
            : List.of(new SidecarStore.Chunk(0, 0L, size));
        SidecarStore.FileMeta source = new SidecarStore.FileMeta(
            target.getFileName().toString(), size, MTIME, null);

        Sidecar sidecar = store.createOrOpen(target, size, plan, source);
        if (size > 0) {
            FileChannel ch = sidecar.channel();
            ByteBuffer buf = ByteBuffer.wrap(payload);
            int pos = 0;
            while (buf.hasRemaining()) {
                int written = ch.write(buf, pos);
                if (written <= 0) {
                    throw new IOException("short write into data.partial: " + written);
                }
                pos += written;
            }
            try {
                store.markChunkDone(sidecar, 0, null);
            } catch (UncheckedIOException e) {
                throw new IOException(e.getMessage(), e.getCause());
            }
        }
        return sidecar;
    }

    /** Mirrors FileFinalizer.hashPartial / Puller.hashFile so the test's "expected" digest
     *  always matches what those methods compute, regardless of the algorithm in use. We
     *  switched from XXH3-128 to SHA-256 in the production code because Xxh3Hasher buffers
     *  every byte and overflows Java's ~2 GiB array limit on multi-GiB files. */
    private static byte[] sha256Of(byte[] data) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            return md.digest(data);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] randomBytes(int n, long seed) {
        byte[] out = new byte[n];
        new Random(seed).nextBytes(out);
        return out;
    }
}
