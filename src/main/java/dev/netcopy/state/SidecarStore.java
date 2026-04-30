package dev.netcopy.state;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * File-level resumable transfer state.
 *
 * <p>For each in-flight target file there is a sidecar directory {@code <target>.netcopy/}
 * that holds:
 * <ul>
 *   <li>{@code data.partial} — sparse file pre-allocated to the final size, written into via
 *       positional {@link java.nio.channels.FileChannel#write(java.nio.ByteBuffer, long)};</li>
 *   <li>{@code meta.json} — immutable description of the transfer (relPath, size, sourceMtime,
 *       chunk plan). Used on reopen to detect that the source has changed;</li>
 *   <li>{@code chunks.bitmap} — per-chunk done-bits, persisted after each chunk is fsynced.</li>
 * </ul>
 *
 * <p>The sidecar directory itself is created with {@link java.nio.file.Files#createDirectory},
 * giving O_EXCL semantics so two transfers cannot accidentally share state.
 */
public interface SidecarStore {

    /**
     * Creates a new sidecar directory for {@code target} or reopens the existing one.
     *
     * <p>If a sidecar already exists, its {@code meta.json} is verified against {@code source}:
     * the persisted {@code size} and {@code sourceMtime} must match. If they do not, the source
     * has changed since the previous attempt and a {@link SourceChangedException} is raised so
     * the caller can decide what to do (e.g. reset and start over).
     */
    Sidecar createOrOpen(Path target, long size, List<Chunk> plan, FileMeta source);

    /** Returns the existing sidecar for {@code target} if one is present, else empty. */
    Optional<Sidecar> findExisting(Path target);

    /**
     * Marks {@code chunkIdx} as completed: forces the chunk's byte range in {@code data.partial}
     * and persists the updated {@code chunks.bitmap}. The {@code chunkHash} is currently advisory
     * (it will be persisted alongside the chunk plan in a future task).
     */
    void markChunkDone(Sidecar s, int chunkIdx, byte[] chunkHash);

    /** Closes the file channels held by {@code s}. Does NOT remove the sidecar directory. */
    void close(Sidecar s);

    /**
     * Reads the persisted XXH3-128 digest for {@code chunkIdx} as recorded by
     * {@link #markChunkDone}. Returns empty when the digest can't be recovered — the
     * sidecar is from a build (≤ v0.2.4) that didn't persist per-chunk hashes, the
     * hashes file is unreadable, or the slot for this index hasn't been written yet
     * (still all-zero from creation). Used by the post-pull selective re-verify path
     * to identify which chunks have gone bad without re-pulling the whole file.
     */
    default java.util.Optional<byte[]> chunkHash(Sidecar s, int chunkIdx) {
        return java.util.Optional.empty();
    }

    /** True iff every chunk in the plan is marked done. */
    boolean isComplete(Sidecar s);

    /** A single chunk in the transfer plan: contiguous byte range {@code [offset, offset+len)}. */
    record Chunk(int idx, long offset, long len) {}

    /**
     * Identity of the source file as seen by the producer at planning time. Used for
     * compatibility checks on resume.
     */
    record FileMeta(String relPath, long size, long mtime, byte[] expectedHash) {}
}
