package dev.netcopy.transfer;

import dev.netcopy.state.SidecarStore;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Pure function turning a file's byte size into the contiguous chunk plan used by the transfer
 * engine. Has no I/O and no state.
 *
 * <p>Sizing rules (from the task plan):
 * <ul>
 *   <li>{@code size < chunkSize} (the small threshold): one chunk that covers the whole file
 *       (or no chunks at all when {@code size == 0}).</li>
 *   <li>{@code chunkSize <= size < largeThreshold}: chunks of exactly {@code chunkSize}, with
 *       the final chunk holding the remainder.</li>
 *   <li>{@code size >= largeThreshold}: chunks of exactly {@code chunkSizeLarge}, with the
 *       final chunk holding the remainder.</li>
 * </ul>
 *
 * <p>Concretely, with the production defaults of {@code chunkSize = 8 MB},
 * {@code largeThreshold = 1 GB}, {@code chunkSizeLarge = 32 MB}, a 5 GB file produces
 * {@code ceil(5 GB / 32 MB) = 160} chunks where the last chunk is the remainder.
 */
public final class ChunkPlanner {

    private ChunkPlanner() {
        // utility
    }

    /**
     * Computes the chunk plan for a file of {@code size} bytes.
     *
     * @param size           file size in bytes ({@literal >}= 0)
     * @param chunkSize      small/medium chunk size; also acts as the threshold below which the
     *                       file is emitted as a single chunk
     * @param largeThreshold size at which the planner switches to {@code chunkSizeLarge}
     * @param chunkSizeLarge chunk size used for files {@literal >=} {@code largeThreshold}
     * @return immutable list of {@link SidecarStore.Chunk} entries with strictly increasing
     *         {@code idx} starting at 0; {@code offset + len} of each chunk equals {@code size}
     *         for the last chunk, and offsets cover {@code [0, size)} contiguously without gaps
     *         or overlap
     * @throws IllegalArgumentException if any size argument is negative, or if either chunk size
     *                                  is not strictly positive, or if {@code largeThreshold} is
     *                                  not {@literal >=} {@code chunkSize}
     */
    public static List<SidecarStore.Chunk> plan(long size, long chunkSize,
                                                long largeThreshold, long chunkSizeLarge) {
        if (size < 0L) {
            throw new IllegalArgumentException("size must be >= 0, got " + size);
        }
        if (chunkSize <= 0L) {
            throw new IllegalArgumentException("chunkSize must be > 0, got " + chunkSize);
        }
        if (chunkSizeLarge <= 0L) {
            throw new IllegalArgumentException("chunkSizeLarge must be > 0, got " + chunkSizeLarge);
        }
        if (largeThreshold < chunkSize) {
            throw new IllegalArgumentException(
                "largeThreshold (" + largeThreshold + ") must be >= chunkSize (" + chunkSize + ")");
        }

        if (size == 0L) {
            return Collections.emptyList();
        }
        if (size < chunkSize) {
            // Single chunk covering the whole file. The "small threshold" is exactly chunkSize.
            return List.of(new SidecarStore.Chunk(0, 0L, size));
        }

        long stride = (size >= largeThreshold) ? chunkSizeLarge : chunkSize;
        // Number of chunks = ceil(size / stride). Compute without overflow: since size and stride
        // are both >= 1, (size - 1) / stride + 1 is safe.
        long chunkCountLong = (size - 1L) / stride + 1L;
        if (chunkCountLong > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                "chunk count " + chunkCountLong + " exceeds Integer.MAX_VALUE for size=" + size);
        }
        int chunkCount = (int) chunkCountLong;

        List<SidecarStore.Chunk> out = new ArrayList<>(chunkCount);
        long offset = 0L;
        for (int i = 0; i < chunkCount; i++) {
            long remaining = size - offset;
            long len = Math.min(stride, remaining);
            out.add(new SidecarStore.Chunk(i, offset, len));
            offset += len;
        }
        return List.copyOf(out);
    }
}
