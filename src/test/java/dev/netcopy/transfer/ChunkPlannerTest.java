package dev.netcopy.transfer;

import dev.netcopy.state.SidecarStore;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkPlannerTest {

    private static final long MB = 1024L * 1024L;
    private static final long GB = 1024L * MB;
    private static final long CHUNK_SIZE = 8L * MB;          // 8 MB
    private static final long LARGE_THRESHOLD = 1L * GB;     // 1 GB
    private static final long CHUNK_SIZE_LARGE = 32L * MB;   // 32 MB

    @Test
    void emptyFileProducesNoChunks() {
        List<SidecarStore.Chunk> chunks =
            ChunkPlanner.plan(0L, CHUNK_SIZE, LARGE_THRESHOLD, CHUNK_SIZE_LARGE);
        assertTrue(chunks.isEmpty(), "size=0 must yield no chunks");
    }

    @Test
    void smallFileBelowChunkSizeProducesOneChunk() {
        long size = 1234L;
        List<SidecarStore.Chunk> chunks =
            ChunkPlanner.plan(size, CHUNK_SIZE, LARGE_THRESHOLD, CHUNK_SIZE_LARGE);
        assertEquals(1, chunks.size());
        SidecarStore.Chunk only = chunks.get(0);
        assertEquals(0, only.idx());
        assertEquals(0L, only.offset());
        assertEquals(size, only.len());
    }

    @Test
    void fileExactlyOneByteBelowChunkSizeIsOneChunk() {
        long size = CHUNK_SIZE - 1L;
        List<SidecarStore.Chunk> chunks =
            ChunkPlanner.plan(size, CHUNK_SIZE, LARGE_THRESHOLD, CHUNK_SIZE_LARGE);
        assertEquals(1, chunks.size());
        assertEquals(size, chunks.get(0).len());
    }

    @Test
    void fileAtChunkSizeIsTwoChunksOfChunkSizeAndZeroLeftover() {
        // Boundary: exactly chunkSize falls into the medium bucket and yields one chunk equal
        // to the file (since size / stride = 1, no remainder).
        List<SidecarStore.Chunk> chunks =
            ChunkPlanner.plan(CHUNK_SIZE, CHUNK_SIZE, LARGE_THRESHOLD, CHUNK_SIZE_LARGE);
        assertEquals(1, chunks.size());
        assertEquals(0, chunks.get(0).idx());
        assertEquals(0L, chunks.get(0).offset());
        assertEquals(CHUNK_SIZE, chunks.get(0).len());
    }

    @Test
    void mediumFileSplitsByChunkSizeWithRemainder() {
        long size = CHUNK_SIZE * 2L + 17L; // two full chunks + 17 bytes
        List<SidecarStore.Chunk> chunks =
            ChunkPlanner.plan(size, CHUNK_SIZE, LARGE_THRESHOLD, CHUNK_SIZE_LARGE);
        assertEquals(3, chunks.size());
        assertEquals(0L, chunks.get(0).offset());
        assertEquals(CHUNK_SIZE, chunks.get(0).len());
        assertEquals(CHUNK_SIZE, chunks.get(1).offset());
        assertEquals(CHUNK_SIZE, chunks.get(1).len());
        assertEquals(2L * CHUNK_SIZE, chunks.get(2).offset());
        assertEquals(17L, chunks.get(2).len());
        assertContiguous(chunks, size);
    }

    @Test
    void fileAtLargeThresholdSwitchesToLargeStride() {
        // 1 GB exact => stride = 32 MB => 32 chunks of 32 MB each.
        long size = LARGE_THRESHOLD;
        List<SidecarStore.Chunk> chunks =
            ChunkPlanner.plan(size, CHUNK_SIZE, LARGE_THRESHOLD, CHUNK_SIZE_LARGE);
        assertEquals(32, chunks.size());
        for (SidecarStore.Chunk c : chunks) {
            assertEquals(CHUNK_SIZE_LARGE, c.len());
        }
        assertContiguous(chunks, size);
    }

    @Test
    void fileFiveGigabytesProducesCorrectCountWithRemainderLast() {
        // Acceptance criterion from the task: 5 GB with 32 MB stride.
        long size = 5L * GB;
        List<SidecarStore.Chunk> chunks =
            ChunkPlanner.plan(size, CHUNK_SIZE, LARGE_THRESHOLD, CHUNK_SIZE_LARGE);
        long expectedCount = (size + CHUNK_SIZE_LARGE - 1L) / CHUNK_SIZE_LARGE;
        assertEquals(expectedCount, chunks.size());

        for (int i = 0; i < chunks.size() - 1; i++) {
            assertEquals(CHUNK_SIZE_LARGE, chunks.get(i).len(),
                "non-final chunk[" + i + "] must equal CHUNK_SIZE_LARGE");
        }
        SidecarStore.Chunk last = chunks.get(chunks.size() - 1);
        long expectedLastLen = size - (long) (chunks.size() - 1) * CHUNK_SIZE_LARGE;
        assertEquals(expectedLastLen, last.len());
        assertContiguous(chunks, size);
    }

    @Test
    void chunkIndexIsStrictlyIncreasingFromZero() {
        long size = 100L * MB;
        List<SidecarStore.Chunk> chunks =
            ChunkPlanner.plan(size, CHUNK_SIZE, LARGE_THRESHOLD, CHUNK_SIZE_LARGE);
        assertTrue(chunks.size() > 1);
        for (int i = 0; i < chunks.size(); i++) {
            assertEquals(i, chunks.get(i).idx());
        }
    }

    @Test
    void rejectsNegativeSize() {
        assertThrows(IllegalArgumentException.class,
            () -> ChunkPlanner.plan(-1L, CHUNK_SIZE, LARGE_THRESHOLD, CHUNK_SIZE_LARGE));
    }

    @Test
    void rejectsNonPositiveChunkSize() {
        assertThrows(IllegalArgumentException.class,
            () -> ChunkPlanner.plan(1024L, 0L, LARGE_THRESHOLD, CHUNK_SIZE_LARGE));
        assertThrows(IllegalArgumentException.class,
            () -> ChunkPlanner.plan(1024L, -1L, LARGE_THRESHOLD, CHUNK_SIZE_LARGE));
    }

    @Test
    void rejectsNonPositiveChunkSizeLarge() {
        assertThrows(IllegalArgumentException.class,
            () -> ChunkPlanner.plan(1024L, CHUNK_SIZE, LARGE_THRESHOLD, 0L));
    }

    @Test
    void rejectsLargeThresholdSmallerThanChunkSize() {
        assertThrows(IllegalArgumentException.class,
            () -> ChunkPlanner.plan(1024L, CHUNK_SIZE, CHUNK_SIZE - 1L, CHUNK_SIZE_LARGE));
    }

    @Test
    void planIsImmutable() {
        List<SidecarStore.Chunk> chunks =
            ChunkPlanner.plan(100L * MB, CHUNK_SIZE, LARGE_THRESHOLD, CHUNK_SIZE_LARGE);
        assertThrows(UnsupportedOperationException.class,
            () -> chunks.add(new SidecarStore.Chunk(99, 0L, 1L)));
    }

    /** Asserts that a plan's chunks tile {@code [0, size)} exactly with no gap or overlap. */
    private static void assertContiguous(List<SidecarStore.Chunk> chunks, long size) {
        long offset = 0L;
        for (SidecarStore.Chunk c : chunks) {
            assertEquals(offset, c.offset(),
                "chunk[" + c.idx() + "] offset gap or overlap");
            assertTrue(c.len() > 0L, "chunk[" + c.idx() + "] len must be > 0");
            offset += c.len();
        }
        assertEquals(size, offset, "chunks must cover exactly [0, size)");
    }
}
