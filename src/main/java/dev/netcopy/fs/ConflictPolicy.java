package dev.netcopy.fs;

/**
 * Strategy used by {@link SafeFileOps#atomicRename(java.nio.file.Path, java.nio.file.Path, ConflictPolicy)}
 * when the target path already exists.
 *
 * <p>The enum is intentionally small and frozen as part of the public NetCopy contract — see
 * {@code tasks/contracts/interfaces.md}.
 */
public enum ConflictPolicy {

    /** Existing target file is left untouched; caller MUST ensure the partial is discarded separately. */
    SKIP,

    /** Caller is expected to pick a non-conflicting target name (e.g. {@code foo (1).txt}) before renaming. */
    RENAME,

    /**
     * Atomically replace the existing target. Implemented via {@code Files.move(..., REPLACE_EXISTING,
     * ATOMIC_MOVE)} — the only place in the production code base allowed to use {@code REPLACE_EXISTING}.
     */
    OVERWRITE
}
