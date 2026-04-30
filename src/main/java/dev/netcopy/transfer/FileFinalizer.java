package dev.netcopy.transfer;

import dev.netcopy.fs.ConflictPolicy;
import dev.netcopy.fs.SafeFileOps;
import dev.netcopy.hash.ChunkVerifier;
import dev.netcopy.hash.HashMismatchException;
import dev.netcopy.state.Sidecar;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Final stage of a per-file transfer.
 *
 * <p>Given a fully-pulled {@link Sidecar} (every chunk written and fsynced into
 * {@code data.partial}), this class verifies that the on-disk bytes hash to the expected
 * full-file SHA-256 digest, atomically renames {@code data.partial} into its final target via
 * {@link SafeFileOps#atomicRename(Path, Path, ConflictPolicy)}, and then deletes the sidecar
 * directory and its contents.
 *
 * <p>Algorithm note: per-chunk verification on the wire uses XXH3-128 (fast, allocates a small
 * buffer per chunk). Full-file finalization uses SHA-256 because the project's streaming-XXH3
 * helper buffers all bytes into a {@code ByteArrayOutputStream} (designed for &lt;= 32 MiB
 * chunks) and overflows Java's array-size limit on multi-GiB files. The
 * {@code FinalizeResult.hashHex} field is therefore a 64-char SHA-256 hex string despite its
 * historic name — the name was kept for wire-format stability in the v0.x line.
 *
 * <p>Whitelisting: this class is one of the few production classes allowed to call
 * {@link Files#delete(Path)} (see {@code dev.netcopy.ArchitectureTest.FILE_MUTATION_WHITELIST}).
 * The deletion is deliberately scoped to the three files inside {@code <target>.netcopy/} plus
 * the directory itself; nothing user-facing is ever removed.
 *
 * <p>This class does <strong>not</strong> close the {@link Sidecar}'s file channels. The caller
 * (typically the transfer engine) owns the {@code Sidecar} lifecycle and must call
 * {@code SidecarStore.close(sidecar)} before invoking {@link #finalize}, otherwise the partial's
 * channel may still be open at rename time. On Windows in particular this would make the
 * atomic-move fail; on POSIX the rename succeeds but the channel keeps a stale inode reference.
 */
public final class FileFinalizer {

    /** Heap buffer size used when streaming the partial through the verifier. */
    private static final int READ_BUFFER_SIZE = 256 * 1024;

    /** Names of the files inside {@code <target>.netcopy/} — mirrors {@code FileSidecarStore}.
     *  When new sidecar artefacts are introduced this list must be kept in sync, otherwise
     *  {@link Files#delete(Path)} on the sidecar directory throws DirectoryNotEmptyException. */
    private static final String META_FILE = "meta.json";
    private static final String BITMAP_FILE = "chunks.bitmap";
    /** Per-chunk XXH3 file added in v0.2.5 for selective re-verify on hash mismatch. */
    private static final String HASHES_FILE = "chunks.hashes";

    private FileFinalizer() {}

    /**
     * Verifies, renames and cleans up.
     *
     * <ol>
     *   <li>Streams every byte of {@code sidecar.partial()} through a fresh SHA-256 digest in
     *       256 KiB chunks.</li>
     *   <li>Compares the result to {@code expectedFileHash} via
     *       {@link ChunkVerifier#verify(byte[], byte[])} (constant-time). On mismatch a
     *       {@link HashMismatchException} is raised; the partial and the sidecar directory are
     *       left intact so the caller can retry / re-pull without losing prior work.</li>
     *   <li>Atomically renames the partial onto {@code target} via
     *       {@link SafeFileOps#atomicRename(Path, Path, ConflictPolicy)}.</li>
     *   <li>Deletes {@code meta.json}, {@code chunks.bitmap} and the sidecar directory itself.
     *       Any of these may legitimately be missing already (for instance after a partial cleanup
     *       from a previous run) — {@link Files#deleteIfExists(Path)} keeps the operation
     *       idempotent.</li>
     * </ol>
     *
     * @param sidecar          fully-completed sidecar; its channels must already be closed by the
     *                         caller.
     * @param target           final destination path. For {@link ConflictPolicy#SKIP} and
     *                         {@link ConflictPolicy#RENAME} the caller is responsible for having
     *                         already resolved any name collision (e.g. via
     *                         {@link dev.netcopy.fs.ConflictResolver}); otherwise the rename will
     *                         fail with {@link java.nio.file.FileAlreadyExistsException}.
     * @param policy           conflict policy applied to the final rename only.
     * @param expectedFileHash the SHA-256 digest the partial is expected to produce, 32 bytes.
     *                         (Despite the historic XXH3-128 contract docs, the implementation has
     *                         used SHA-256 since v0.2.x — see the class javadoc.)
     * @throws HashMismatchException if the on-disk hash does not match {@code expectedFileHash}.
     * @throws IOException           for I/O errors while reading the partial or cleaning up.
     */
    public static FinalizeResult finalize(Sidecar sidecar,
                                          Path target,
                                          ConflictPolicy policy,
                                          byte[] expectedFileHash) throws IOException {
        Objects.requireNonNull(sidecar, "sidecar");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(expectedFileHash, "expectedFileHash");

        Path partial = sidecar.partial();
        long size = sidecar.meta().size();

        // 1. Stream-hash data.partial. Use a dedicated read-only channel so we never collide with
        //    a writer left open by mistake; the caller's contract is to have closed the sidecar's
        //    own channels already.
        byte[] actualHash = hashPartial(partial);

        // 2. Constant-time compare. ChunkVerifier throws HashMismatchException on mismatch, which
        //    propagates out of finalize() with the partial untouched.
        ChunkVerifier.verify(expectedFileHash, actualHash);

        // 3. Atomic rename. SafeFileOps wraps IOException as UncheckedIOException; unwrap so we
        //    expose the contract-level checked IOException to callers.
        try {
            SafeFileOps.atomicRename(partial, target, policy);
        } catch (UncheckedIOException e) {
            IOException cause = e.getCause();
            if (cause != null) {
                throw cause;
            }
            // SafeFileOps.atomicRename never wraps anything but IOException, but stay defensive.
            throw new IOException(e.getMessage(), e);
        }

        // 4. Cleanup the sidecar directory. Each delete is whitelisted for FileFinalizer in the
        //    architecture rules; nothing else inside this class deletes anything.
        Path dir = sidecar.dir();
        Files.deleteIfExists(dir.resolve(META_FILE));
        Files.deleteIfExists(dir.resolve(BITMAP_FILE));
        Files.deleteIfExists(dir.resolve(HASHES_FILE));
        // Defense-in-depth: if some other auxiliary file ever appears under the sidecar dir, the
        // directory delete will fail loudly with DirectoryNotEmptyException rather than silently
        // succeeding. That's the desired behaviour — it surfaces a contract drift.
        Files.delete(dir);

        return new FinalizeResult(HexFormat.of().formatHex(actualHash), size, target);
    }

    /**
     * Streams the full partial through SHA-256 and returns the 32-byte digest. Must mirror
     * {@code Puller.hashFile} exactly — same algorithm, same buffer size, same loop — because
     * the two outputs are compared by {@link ChunkVerifier#verify} and any divergence would
     * fail every transfer. SHA-256 was picked over XXH3-128 because the project's
     * {@code Xxh3Hasher} buffers all bytes into a {@code ByteArrayOutputStream} (it's designed
     * for ≤ 32 MiB chunks) and overflows Java's array-size limit on multi-GB files.
     */
    private static byte[] hashPartial(Path partial) throws IOException {
        java.security.MessageDigest md;
        try {
            md = java.security.MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 missing from JDK", e);
        }
        try (FileChannel ch = FileChannel.open(partial, StandardOpenOption.READ)) {
            ByteBuffer buf = ByteBuffer.allocate(READ_BUFFER_SIZE);
            while (true) {
                buf.clear();
                int read = ch.read(buf);
                if (read < 0) {
                    break;
                }
                if (read == 0) {
                    // FileChannel.read on a regular file should never return 0 unless we asked for
                    // 0 bytes. Defensive guard against an infinite loop on a degenerate FS.
                    continue;
                }
                buf.flip();
                md.update(buf);
            }
        }
        return md.digest();
    }

    /**
     * Outcome of a successful {@link #finalize}.
     *
     * @param hashHex  lower-case hex of the verified SHA-256 digest (64 chars). The field name
     *                 retains its original "hashHex" identifier for wire-format stability in
     *                 the v0.x JSON contract; consumers should treat it as opaque or, if they
     *                 care about algorithm, see the class javadoc.
     * @param size     file size in bytes — copied from {@code sidecar.meta().size()}.
     * @param target   final on-disk path the partial was renamed onto.
     */
    public record FinalizeResult(String hashHex, long size, Path target) {
        public FinalizeResult {
            Objects.requireNonNull(hashHex, "hashHex");
            Objects.requireNonNull(target, "target");
        }
    }
}
