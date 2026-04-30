package dev.netcopy.transfer;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;
import dev.netcopy.state.SidecarStore;

import java.util.List;
import java.util.UUID;

/**
 * Immutable description of a planned transfer: a set of file/directory/symlink entries discovered
 * under a given shared root, together with their per-file chunk plans.
 *
 * <p>JSON shape (frozen — see {@code tasks/contracts/data-formats.md}, section
 * {@code POST /api/manifest}):
 * <pre>{@code
 * {
 *   "manifestId": "9f6a2c8e-...",
 *   "rootIdx": 0,
 *   "totalBytes": 5500000000,
 *   "totalFiles": 3,
 *   "entries": [
 *     { "id": "f1", "type": "file", "relPath": "...", "size": ..., "mtime": ..., "chunks": [...] },
 *     { "id": "d1", "type": "dir",  "relPath": "movies/" },
 *     { "id": "s1", "type": "symlink", "relPath": "link", "target": "movies/big.mkv" }
 *   ]
 * }
 * }</pre>
 *
 * <p>Field-level rules:
 * <ul>
 *   <li>{@code size}, {@code mtime}, {@code chunks} are populated only for {@link EntryType#FILE}
 *       entries; they are {@code null} (and excluded from JSON via
 *       {@link JsonInclude.Include#NON_NULL}) for directories and symlinks.</li>
 *   <li>{@code target} is populated only for {@link EntryType#SYMLINK} entries.</li>
 * </ul>
 *
 * <p>{@link EntryType} serializes as the lowercase tokens {@code "file" | "dir" | "symlink"}
 * via the {@link JsonValue}-annotated {@link EntryType#wireName()} accessor.
 */
public record Manifest(
    UUID manifestId,
    int rootIdx,
    /**
     * Source-side directory beneath {@code sharedRoots[rootIdx]} that the user navigated
     * into when picking files. Each {@link Entry#relPath()} is RELATIVE TO this subdir
     * (not to the shared root). The data plane resolves a chunk request as
     * {@code sharedRoots[rootIdx] / baseSubdir / entry.relPath()}; the receiver writes to
     * {@code receiveRoots[targetRootIdx] / targetSubdir / entry.relPath()} — note the
     * baseSubdir is NOT prepended on the receiver side, which is what makes "navigated
     * into /share/Media → file lands as /incoming/file.mkv" work as users expect.
     *
     * <p>Empty / null when the user picked at root level (legacy & top-level transfers).
     * Always uses forward slashes regardless of platform.
     */
    String baseSubdir,
    long totalBytes,
    int totalFiles,
    List<Entry> entries
) {

    public Manifest {
        if (manifestId == null) {
            throw new IllegalArgumentException("manifestId must not be null");
        }
        if (entries == null) {
            throw new IllegalArgumentException("entries must not be null");
        }
        if (rootIdx < 0) {
            throw new IllegalArgumentException("rootIdx must be >= 0, got " + rootIdx);
        }
        if (totalBytes < 0L) {
            throw new IllegalArgumentException("totalBytes must be >= 0, got " + totalBytes);
        }
        if (totalFiles < 0) {
            throw new IllegalArgumentException("totalFiles must be >= 0, got " + totalFiles);
        }
        if (baseSubdir == null) baseSubdir = "";
        entries = List.copyOf(entries);
    }

    /** Backward-compat 5-arg constructor used by tests and pre-v0.2.5 callers. */
    public Manifest(UUID manifestId, int rootIdx,
                    long totalBytes, int totalFiles,
                    List<Entry> entries) {
        this(manifestId, rootIdx, "", totalBytes, totalFiles, entries);
    }

    /**
     * Single planned entry in a manifest. Field semantics depend on {@link #type()}:
     * <ul>
     *   <li>{@link EntryType#FILE}: {@code size} {@literal >}= 0, {@code mtime} = epoch-millis of
     *       last modification at scan time, {@code chunks} non-empty (or empty for an empty file
     *       — the planner emits a single zero-length chunk for non-empty files; see
     *       {@link ChunkPlanner}). {@code target} is {@code null}.</li>
     *   <li>{@link EntryType#DIR}: {@code size}/{@code mtime}/{@code chunks} are {@code null};
     *       {@code target} is {@code null}.</li>
     *   <li>{@link EntryType#SYMLINK}: {@code target} is the link's literal target string,
     *       relativized to the shared root when it lies inside it (see
     *       {@link ManifestPlanner}). {@code size}/{@code mtime}/{@code chunks} are {@code null}.</li>
     * </ul>
     *
     * <p>{@code @JsonInclude(NON_NULL)} hides the optional fields from JSON unless they apply.
     * This keeps the wire format clean (no {@code "size": null} on directory entries) and matches
     * the schema in {@code tasks/contracts/data-formats.md}.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Entry(
        String id,
        EntryType type,
        String relPath,
        Long size,
        Long mtime,
        List<SidecarStore.Chunk> chunks,
        String target
    ) {

        public Entry {
            if (id == null || id.isEmpty()) {
                throw new IllegalArgumentException("id must be non-empty");
            }
            if (type == null) {
                throw new IllegalArgumentException("type must not be null");
            }
            if (relPath == null) {
                throw new IllegalArgumentException("relPath must not be null");
            }
            switch (type) {
                case FILE -> {
                    if (size == null || mtime == null || chunks == null) {
                        throw new IllegalArgumentException(
                            "FILE entry requires size, mtime, chunks");
                    }
                    if (target != null) {
                        throw new IllegalArgumentException("FILE entry must not carry target");
                    }
                    chunks = List.copyOf(chunks);
                }
                case DIR -> {
                    if (size != null || mtime != null || chunks != null || target != null) {
                        throw new IllegalArgumentException(
                            "DIR entry must not carry size/mtime/chunks/target");
                    }
                }
                case SYMLINK -> {
                    if (target == null) {
                        throw new IllegalArgumentException("SYMLINK entry requires target");
                    }
                    if (size != null || mtime != null || chunks != null) {
                        throw new IllegalArgumentException(
                            "SYMLINK entry must not carry size/mtime/chunks");
                    }
                }
            }
        }

        /** Convenience factory for a FILE entry. */
        public static Entry file(String id, String relPath, long size, long mtime,
                                 List<SidecarStore.Chunk> chunks) {
            return new Entry(id, EntryType.FILE, relPath, size, mtime, chunks, null);
        }

        /** Convenience factory for a DIR entry. */
        public static Entry dir(String id, String relPath) {
            return new Entry(id, EntryType.DIR, relPath, null, null, null, null);
        }

        /** Convenience factory for a SYMLINK entry. */
        public static Entry symlink(String id, String relPath, String target) {
            return new Entry(id, EntryType.SYMLINK, relPath, null, null, null, target);
        }
    }

    /**
     * Type discriminator for {@link Entry}. Serialized to JSON as one of {@code "file"},
     * {@code "dir"}, {@code "symlink"} via {@link JsonValue} on {@link #wireName()}.
     */
    public enum EntryType {
        FILE("file"),
        DIR("dir"),
        SYMLINK("symlink");

        private final String wireName;

        EntryType(String wireName) {
            this.wireName = wireName;
        }

        /** Lowercase wire token used for JSON encoding. */
        @JsonValue
        public String wireName() {
            return wireName;
        }
    }
}
