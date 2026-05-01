package dev.netcopy.state;

import java.util.List;

/**
 * Persisted shape of {@code <target>.netcopy/meta.json}. Written exactly once at sidecar
 * creation; on reopen the size + sourceMtime fields are compared against the producer-side
 * source identity to detect that the file has changed.
 *
 * <p>The {@code schemaVersion} field declares the on-disk format generation. Readers MUST
 * refuse a meta whose schemaVersion exceeds {@link #CURRENT_SCHEMA_VERSION}; the file came
 * from a newer NetCopy release that may have changed the layout in incompatible ways.
 * Pre-schema files (v0.3.x and earlier) carry no field — Jackson defaults the int component
 * to {@code 0}, which is treated as schema 1.
 *
 * @param relPath         logical path of the source file inside its share root
 * @param size            total size in bytes of the source file
 * @param sourceMtime     producer-side mtime in seconds-since-epoch (matches manifest)
 * @param chunkCount      number of chunks in the plan (must equal {@code plan.size()})
 * @param plan            ordered chunk plan; {@link SidecarStore.Chunk#idx} is dense in [0, chunkCount)
 * @param expectedHash    full-file xxh3-128 hash if known at planning time, else {@code null}
 * @param schemaVersion   on-disk format generation; {@link #CURRENT_SCHEMA_VERSION} for new
 *                        writes, 0 for legacy files (treated as schema 1 on read)
 */
public record SidecarMeta(
    String relPath,
    long size,
    long sourceMtime,
    int chunkCount,
    List<SidecarStore.Chunk> plan,
    byte[] expectedHash,
    int schemaVersion
) {
    /** Bump together with any breaking change to the on-disk meta.json shape. */
    public static final int CURRENT_SCHEMA_VERSION = 1;
}
