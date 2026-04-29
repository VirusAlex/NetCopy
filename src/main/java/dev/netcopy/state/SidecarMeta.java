package dev.netcopy.state;

import java.util.List;

/**
 * Persisted shape of {@code <target>.netcopy/meta.json}. Written exactly once at sidecar
 * creation; on reopen the size + sourceMtime fields are compared against the producer-side
 * source identity to detect that the file has changed.
 *
 * @param relPath         logical path of the source file inside its share root
 * @param size            total size in bytes of the source file
 * @param sourceMtime     producer-side mtime in seconds-since-epoch (matches manifest)
 * @param chunkCount      number of chunks in the plan (must equal {@code plan.size()})
 * @param plan            ordered chunk plan; {@link SidecarStore.Chunk#idx} is dense in [0, chunkCount)
 * @param expectedHash    full-file xxh3-128 hash if known at planning time, else {@code null}
 */
public record SidecarMeta(
    String relPath,
    long size,
    long sourceMtime,
    int chunkCount,
    List<SidecarStore.Chunk> plan,
    byte[] expectedHash
) {}
