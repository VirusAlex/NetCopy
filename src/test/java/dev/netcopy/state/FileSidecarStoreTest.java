package dev.netcopy.state;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileSidecarStoreTest {

    @Test
    void createOrOpen_createsAllSidecarFiles(@TempDir Path tmp) {
        Path target = tmp.resolve("big.mkv");
        long size = 1_048_576L;
        List<SidecarStore.Chunk> plan = List.of(
            new SidecarStore.Chunk(0, 0, 524_288),
            new SidecarStore.Chunk(1, 524_288, 524_288)
        );
        SidecarStore.FileMeta source = new SidecarStore.FileMeta("big.mkv", size, 1714000000L, null);

        FileSidecarStore store = new FileSidecarStore();
        Sidecar s = store.createOrOpen(target, size, plan, source);
        try {
            Path dir = tmp.resolve("big.mkv.netcopy");
            assertTrue(Files.isDirectory(dir), "sidecar dir created");
            assertTrue(Files.isRegularFile(dir.resolve("meta.json")), "meta.json created");
            assertTrue(Files.isRegularFile(dir.resolve("chunks.bitmap")), "chunks.bitmap created");
            assertTrue(Files.isRegularFile(dir.resolve("data.partial")), "data.partial created");
            assertEquals(size, Files.size(dir.resolve("data.partial")), "partial pre-allocated");
            assertEquals(1L, Files.size(dir.resolve("chunks.bitmap")), "bitmap size = ceil(2/8)");
            assertEquals(0, s.bitmap().countDone());
            assertEquals(2, s.bitmap().total());
            assertEquals(2, s.meta().chunkCount());
            assertEquals("big.mkv", s.meta().relPath());
            assertEquals(1714000000L, s.meta().sourceMtime());
            assertSame(target, s.target());
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            store.close(s);
        }
    }

    @Test
    void createOrOpen_isExclusiveOnFreshDir(@TempDir Path tmp) {
        Path target = tmp.resolve("a.bin");
        long size = 100;
        List<SidecarStore.Chunk> plan = List.of(new SidecarStore.Chunk(0, 0, 100));
        SidecarStore.FileMeta source = new SidecarStore.FileMeta("a.bin", size, 1L, null);

        FileSidecarStore store = new FileSidecarStore();
        Sidecar s1 = store.createOrOpen(target, size, plan, source);
        store.close(s1);

        // Reopening with same source must succeed and not throw.
        Sidecar s2 = store.createOrOpen(target, size, plan, source);
        store.close(s2);
    }

    @Test
    void reopen_detectsSizeChange(@TempDir Path tmp) {
        Path target = tmp.resolve("b.bin");
        List<SidecarStore.Chunk> plan = List.of(new SidecarStore.Chunk(0, 0, 200));
        SidecarStore.FileMeta orig = new SidecarStore.FileMeta("b.bin", 200, 100L, null);

        FileSidecarStore store = new FileSidecarStore();
        Sidecar first = store.createOrOpen(target, 200, plan, orig);
        store.close(first);

        SidecarStore.FileMeta changed = new SidecarStore.FileMeta("b.bin", 300, 100L, null);
        List<SidecarStore.Chunk> changedPlan = List.of(new SidecarStore.Chunk(0, 0, 300));
        SourceChangedException ex = assertThrows(SourceChangedException.class,
            () -> store.createOrOpen(target, 300, changedPlan, changed));
        assertTrue(ex.getMessage().toLowerCase().contains("size"),
            "message should mention size: " + ex.getMessage());
    }

    @Test
    void reopen_detectsMtimeChange(@TempDir Path tmp) {
        Path target = tmp.resolve("c.bin");
        List<SidecarStore.Chunk> plan = List.of(new SidecarStore.Chunk(0, 0, 200));
        SidecarStore.FileMeta orig = new SidecarStore.FileMeta("c.bin", 200, 100L, null);

        FileSidecarStore store = new FileSidecarStore();
        Sidecar first = store.createOrOpen(target, 200, plan, orig);
        store.close(first);

        SidecarStore.FileMeta changed = new SidecarStore.FileMeta("c.bin", 200, 200L, null);
        SourceChangedException ex = assertThrows(SourceChangedException.class,
            () -> store.createOrOpen(target, 200, plan, changed));
        assertTrue(ex.getMessage().toLowerCase().contains("mtime"),
            "message should mention mtime: " + ex.getMessage());
    }

    @Test
    void reopen_preservesProgress(@TempDir Path tmp) {
        Path target = tmp.resolve("d.bin");
        List<SidecarStore.Chunk> plan = List.of(
            new SidecarStore.Chunk(0, 0, 4),
            new SidecarStore.Chunk(1, 4, 4),
            new SidecarStore.Chunk(2, 8, 4)
        );
        SidecarStore.FileMeta source = new SidecarStore.FileMeta("d.bin", 12, 99L, null);

        FileSidecarStore store = new FileSidecarStore();
        Sidecar s = store.createOrOpen(target, 12, plan, source);
        try {
            writeAt(s.channel(), 0, new byte[]{1, 2, 3, 4});
            writeAt(s.channel(), 4, new byte[]{5, 6, 7, 8});
            store.markChunkDone(s, 0, null);
            store.markChunkDone(s, 1, null);
            assertEquals(2, s.bitmap().countDone());
            assertFalse(store.isComplete(s));
        } finally {
            store.close(s);
        }

        Sidecar reopened = store.createOrOpen(target, 12, plan, source);
        try {
            assertEquals(2, reopened.bitmap().countDone());
            assertTrue(reopened.bitmap().get(0));
            assertTrue(reopened.bitmap().get(1));
            assertFalse(reopened.bitmap().get(2));
            assertEquals(3, reopened.meta().chunkCount());
            // expectedHash was null on creation; must be null on reopen too.
            assertNull(reopened.meta().expectedHash());
        } finally {
            store.close(reopened);
        }
    }

    @Test
    void markChunkDone_setsBitAndPersists(@TempDir Path tmp) {
        Path target = tmp.resolve("e.bin");
        List<SidecarStore.Chunk> plan = List.of(
            new SidecarStore.Chunk(0, 0, 16),
            new SidecarStore.Chunk(1, 16, 16)
        );
        SidecarStore.FileMeta source = new SidecarStore.FileMeta("e.bin", 32, 1L, null);

        FileSidecarStore store = new FileSidecarStore();
        Sidecar s = store.createOrOpen(target, 32, plan, source);
        try {
            store.markChunkDone(s, 0, new byte[]{0x11, 0x22});
            assertTrue(s.bitmap().get(0));
            assertFalse(s.bitmap().get(1));
            // bitmap file on disk should contain bit 0 set in byte 0.
            byte[] onDisk = Files.readAllBytes(tmp.resolve("e.bin.netcopy/chunks.bitmap"));
            assertEquals(1, onDisk.length);
            assertEquals(0x01, onDisk[0] & 0xFF);

            store.markChunkDone(s, 1, null);
            assertTrue(store.isComplete(s));
            byte[] onDisk2 = Files.readAllBytes(tmp.resolve("e.bin.netcopy/chunks.bitmap"));
            assertEquals(0x03, onDisk2[0] & 0xFF);
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            store.close(s);
        }
    }

    @Test
    void findExisting_returnsEmptyWhenNoSidecar(@TempDir Path tmp) {
        Path target = tmp.resolve("absent.bin");
        FileSidecarStore store = new FileSidecarStore();
        Optional<Sidecar> opt = store.findExisting(target);
        assertTrue(opt.isEmpty());
    }

    @Test
    void findExisting_loadsExistingSidecar(@TempDir Path tmp) {
        Path target = tmp.resolve("f.bin");
        List<SidecarStore.Chunk> plan = List.of(new SidecarStore.Chunk(0, 0, 50));
        SidecarStore.FileMeta source = new SidecarStore.FileMeta("f.bin", 50, 42L, null);

        FileSidecarStore store = new FileSidecarStore();
        Sidecar s = store.createOrOpen(target, 50, plan, source);
        store.markChunkDone(s, 0, null);
        store.close(s);

        Optional<Sidecar> opt = store.findExisting(target);
        assertTrue(opt.isPresent());
        Sidecar reopened = opt.get();
        try {
            assertEquals(1, reopened.meta().chunkCount());
            assertEquals(50, reopened.meta().size());
            assertEquals(42L, reopened.meta().sourceMtime());
            assertTrue(store.isComplete(reopened));
        } finally {
            store.close(reopened);
        }
    }

    @Test
    void meta_expectedHashRoundTripsAsHex(@TempDir Path tmp) {
        Path target = tmp.resolve("g.bin");
        byte[] hash = new byte[]{
            (byte) 0xDE, (byte) 0xAD, (byte) 0xBE, (byte) 0xEF,
            0x00, 0x11, 0x22, 0x33,
            (byte) 0xFF, (byte) 0xEE, (byte) 0xDD, (byte) 0xCC,
            0x44, 0x55, 0x66, 0x77
        };
        List<SidecarStore.Chunk> plan = List.of(new SidecarStore.Chunk(0, 0, 10));
        SidecarStore.FileMeta source = new SidecarStore.FileMeta("g.bin", 10, 7L, hash);

        FileSidecarStore store = new FileSidecarStore();
        Sidecar s = store.createOrOpen(target, 10, plan, source);
        store.close(s);

        // Verify on-disk JSON contains the hex hash.
        Sidecar reopened = store.createOrOpen(target, 10, plan, source);
        try {
            assertNotNull(reopened.meta().expectedHash());
            assertArrayEquals(hash, reopened.meta().expectedHash());
        } finally {
            store.close(reopened);
        }

        // Caller-mutating the source array after creation must not corrupt persisted meta.
        hash[0] = 0;
        Optional<Sidecar> still = store.findExisting(target);
        assertTrue(still.isPresent());
        try {
            Sidecar fresh = still.get();
            assertEquals(0xDE, fresh.meta().expectedHash()[0] & 0xFF);
        } finally {
            still.ifPresent(store::close);
        }
    }

    @Test
    void close_isIdempotent(@TempDir Path tmp) {
        Path target = tmp.resolve("h.bin");
        List<SidecarStore.Chunk> plan = List.of(new SidecarStore.Chunk(0, 0, 4));
        SidecarStore.FileMeta source = new SidecarStore.FileMeta("h.bin", 4, 1L, null);

        FileSidecarStore store = new FileSidecarStore();
        Sidecar s = store.createOrOpen(target, 4, plan, source);
        store.close(s);
        store.close(s); // second close: a no-op, must not throw
    }

    @Test
    void createOrOpen_rejectsNegativeSize(@TempDir Path tmp) {
        FileSidecarStore store = new FileSidecarStore();
        Path target = tmp.resolve("neg.bin");
        SidecarStore.FileMeta source = new SidecarStore.FileMeta("neg.bin", -1, 0L, null);
        assertThrows(IllegalArgumentException.class,
            () -> store.createOrOpen(target, -1, List.of(), source));
    }

    @Test
    void createOrOpen_zeroSizeFile(@TempDir Path tmp) {
        Path target = tmp.resolve("empty.bin");
        FileSidecarStore store = new FileSidecarStore();
        SidecarStore.FileMeta source = new SidecarStore.FileMeta("empty.bin", 0, 0L, null);
        Sidecar s = store.createOrOpen(target, 0, List.of(), source);
        try {
            assertEquals(0, s.bitmap().total());
            assertTrue(store.isComplete(s));
            assertEquals(0L, Files.size(tmp.resolve("empty.bin.netcopy/chunks.bitmap")));
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            store.close(s);
        }
    }

    private static void writeAt(FileChannel ch, long offset, byte[] data) {
        try {
            ByteBuffer buf = ByteBuffer.wrap(data);
            int pos = 0;
            while (buf.hasRemaining()) {
                int n = ch.write(buf, offset + pos);
                if (n < 0) {
                    throw new RuntimeException("short write");
                }
                pos += n;
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
