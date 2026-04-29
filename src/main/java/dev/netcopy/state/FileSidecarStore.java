package dev.netcopy.state;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Default {@link SidecarStore} that materialises sidecars under {@code <target>.netcopy/}.
 *
 * <p>Atomicity discipline:
 * <ul>
 *   <li>The sidecar directory is created with {@link Files#createDirectory} (singular), giving
 *       O_EXCL semantics — concurrent creators are detected and one of them fails.</li>
 *   <li>{@code meta.json} is written exactly once with {@link StandardOpenOption#CREATE_NEW}
 *       and fsynced before {@code createOrOpen} returns.</li>
 *   <li>{@code data.partial} is created sparse via {@link RandomAccessFile#setLength(long)}.</li>
 *   <li>{@code chunks.bitmap} is rewritten in place (positional write at offset 0) on every
 *       {@code markChunkDone}, then fsynced. No tmp+rename is used — the bitmap is idempotent
 *       (a torn write at most loses bits, causing chunks to be re-pulled on resume).</li>
 *   <li>For each chunk, the partial-channel byte range is fsynced first, and only then is the
 *       bitmap bit set + flushed. So a crash between fsync(partial) and flush(bitmap) at worst
 *       wastes a chunk re-download; it cannot mark a chunk done without its bytes on disk.</li>
 * </ul>
 *
 * <p>This class is stateless aside from the Jackson mapper; instances are safe to share.
 */
public final class FileSidecarStore implements SidecarStore {

    static final String SIDECAR_SUFFIX = ".netcopy";
    static final String META_FILE = "meta.json";
    static final String BITMAP_FILE = "chunks.bitmap";
    static final String PARTIAL_FILE = "data.partial";

    private final ObjectMapper mapper;

    public FileSidecarStore() {
        this.mapper = new ObjectMapper()
            .setSerializationInclusion(JsonInclude.Include.ALWAYS)
            .enable(SerializationFeature.INDENT_OUTPUT);
    }

    @Override
    public Sidecar createOrOpen(Path target, long size, List<Chunk> plan, FileMeta source) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(source, "source");
        if (size < 0) {
            throw new IllegalArgumentException("size must be non-negative, was " + size);
        }
        if (size != source.size()) {
            throw new IllegalArgumentException(
                "size " + size + " does not match source.size() " + source.size());
        }

        Path dir = sidecarDirFor(target);
        try {
            Files.createDirectory(dir);
            return createFresh(target, dir, size, plan, source);
        } catch (FileAlreadyExistsException existing) {
            return reopenExisting(target, dir, size, source);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to create sidecar dir " + dir, e);
        }
    }

    @Override
    public Optional<Sidecar> findExisting(Path target) {
        Objects.requireNonNull(target, "target");
        Path dir = sidecarDirFor(target);
        if (!Files.isDirectory(dir)) {
            return Optional.empty();
        }
        Path metaPath = dir.resolve(META_FILE);
        if (!Files.isRegularFile(metaPath)) {
            return Optional.empty();
        }
        try {
            SidecarMeta meta = readMeta(metaPath);
            return Optional.of(openWithMeta(target, dir, meta));
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException e) {
            throw new UncheckedIOException("failed to read sidecar at " + dir, e);
        }
    }

    @Override
    public void markChunkDone(Sidecar s, int chunkIdx, byte[] chunkHash) {
        Objects.requireNonNull(s, "sidecar");
        // chunkHash is currently advisory; a future task will persist per-chunk hashes.
        Chunk chunk = findChunk(s.meta(), chunkIdx);
        try {
            // Fsync the chunk byte range first so the bitmap never references absent bytes.
            // FileChannel.force() is whole-file on most OSes; that's acceptable here and is the
            // simplest portable way to guarantee the chunk's bytes are durable before we mark
            // the bit.
            s.channel().force(false);
        } catch (IOException e) {
            throw new UncheckedIOException(
                "failed to fsync data.partial for chunk " + chunkIdx + " (offset="
                    + chunk.offset() + ", len=" + chunk.len() + ")", e);
        }
        s.bitmap().set(chunkIdx);
        s.bitmap().flush();
    }

    @Override
    public void close(Sidecar s) {
        Objects.requireNonNull(s, "sidecar");
        IOException pending = null;
        try {
            if (s.channel().isOpen()) {
                s.channel().close();
            }
        } catch (IOException e) {
            pending = e;
        }
        try {
            s.bitmap().closeChannel();
        } catch (RuntimeException e) {
            if (pending != null) {
                e.addSuppressed(pending);
            }
            throw e;
        }
        if (pending != null) {
            throw new UncheckedIOException("failed to close sidecar partial channel", pending);
        }
    }

    @Override
    public boolean isComplete(Sidecar s) {
        Objects.requireNonNull(s, "sidecar");
        ChunkBitmap b = s.bitmap();
        return b.countDone() == b.total();
    }

    // ---- internals --------------------------------------------------------

    private Sidecar createFresh(Path target, Path dir, long size, List<Chunk> plan, FileMeta source) {
        Path partial = dir.resolve(PARTIAL_FILE);
        Path metaPath = dir.resolve(META_FILE);
        Path bitmapPath = dir.resolve(BITMAP_FILE);

        // 1. Sparse partial.
        try (RandomAccessFile raf = new RandomAccessFile(partial.toFile(), "rw")) {
            raf.setLength(size);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to create sparse partial " + partial, e);
        }

        // 2. meta.json (CREATE_NEW + fsync).
        SidecarMeta meta = new SidecarMeta(
            source.relPath(),
            size,
            source.mtime(),
            plan.size(),
            List.copyOf(plan),
            source.expectedHash() == null ? null : source.expectedHash().clone()
        );
        writeMetaFresh(metaPath, meta);

        // 3. chunks.bitmap: zero-filled, size = ceil(chunkCount/8).
        ChunkBitmap bitmap = new ChunkBitmap(plan.size(), bitmapPath);
        try {
            int byteLen = (plan.size() + 7) >>> 3;
            try (FileChannel ch = FileChannel.open(bitmapPath,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE)) {
                if (byteLen > 0) {
                    java.nio.ByteBuffer zeros = java.nio.ByteBuffer.allocate(byteLen);
                    while (zeros.hasRemaining()) {
                        ch.write(zeros);
                    }
                }
                ch.force(false);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("failed to create chunks.bitmap " + bitmapPath, e);
        }

        // 4. Open partial channel for writes.
        FileChannel partialChannel = openPartial(partial);
        return new Sidecar(dir, target, partial, partialChannel, bitmap, meta);
    }

    private Sidecar reopenExisting(Path target, Path dir, long size, FileMeta source) {
        Path metaPath = dir.resolve(META_FILE);
        SidecarMeta meta;
        try {
            meta = readMeta(metaPath);
        } catch (IOException e) {
            throw new UncheckedIOException(
                "sidecar dir " + dir + " exists but meta.json is unreadable", e);
        }
        if (meta.size() != size || meta.size() != source.size()) {
            throw new SourceChangedException(
                "size mismatch for " + target + ": meta=" + meta.size()
                    + ", caller=" + size + ", source=" + source.size());
        }
        if (meta.sourceMtime() != source.mtime()) {
            throw new SourceChangedException(
                "sourceMtime mismatch for " + target + ": meta=" + meta.sourceMtime()
                    + ", source=" + source.mtime());
        }
        return openWithMeta(target, dir, meta);
    }

    private Sidecar openWithMeta(Path target, Path dir, SidecarMeta meta) {
        Path partial = dir.resolve(PARTIAL_FILE);
        Path bitmapPath = dir.resolve(BITMAP_FILE);
        ChunkBitmap bitmap = ChunkBitmap.load(bitmapPath, meta.chunkCount());
        FileChannel partialChannel = openPartial(partial);
        return new Sidecar(dir, target, partial, partialChannel, bitmap, meta);
    }

    private static FileChannel openPartial(Path partial) {
        try {
            return FileChannel.open(partial,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to open " + partial, e);
        }
    }

    private void writeMetaFresh(Path metaPath, SidecarMeta meta) {
        MetaJson dto = MetaJson.from(meta);
        byte[] payload;
        try {
            payload = mapper.writeValueAsBytes(dto);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to serialise meta.json for " + metaPath, e);
        }
        try (FileChannel ch = FileChannel.open(metaPath,
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE)) {
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(payload);
            while (buf.hasRemaining()) {
                ch.write(buf);
            }
            ch.force(false);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to write meta.json at " + metaPath, e);
        }
    }

    private SidecarMeta readMeta(Path metaPath) throws IOException {
        try (var in = Files.newInputStream(metaPath, StandardOpenOption.READ)) {
            MetaJson dto = mapper.readValue(in, MetaJson.class);
            return dto.toMeta();
        }
    }

    private static Chunk findChunk(SidecarMeta meta, int idx) {
        // The plan is dense (idx 0..chunkCount-1) but not necessarily sorted by idx, so look it up.
        if (idx < 0 || idx >= meta.chunkCount()) {
            throw new IndexOutOfBoundsException(
                "chunkIdx " + idx + " out of range [0," + meta.chunkCount() + ")");
        }
        for (Chunk c : meta.plan()) {
            if (c.idx() == idx) {
                return c;
            }
        }
        throw new IllegalStateException("plan does not contain chunk idx " + idx);
    }

    static Path sidecarDirFor(Path target) {
        Path parent = target.toAbsolutePath().getParent();
        if (parent == null) {
            throw new IllegalArgumentException("target has no parent: " + target);
        }
        return parent.resolve(target.getFileName().toString() + SIDECAR_SUFFIX);
    }

    /**
     * Jackson DTO mirroring the {@code meta.json} schema (see data-formats.md). Kept separate
     * from {@link SidecarMeta} so the public record stays decoupled from JSON binding details
     * (in particular: the on-disk hash field is hex-encoded, not base64).
     */
    private static final class MetaJson {
        public String relPath;
        public long size;
        public long sourceMtime;
        public int chunkCount;
        public List<ChunkJson> plan;
        public String expectedHashHex;

        static MetaJson from(SidecarMeta m) {
            MetaJson j = new MetaJson();
            j.relPath = m.relPath();
            j.size = m.size();
            j.sourceMtime = m.sourceMtime();
            j.chunkCount = m.chunkCount();
            j.plan = m.plan().stream().map(ChunkJson::from).toList();
            j.expectedHashHex = m.expectedHash() == null
                ? null
                : HexFormat.of().formatHex(m.expectedHash());
            return j;
        }

        SidecarMeta toMeta() {
            List<Chunk> chunks = plan == null
                ? List.of()
                : plan.stream().map(ChunkJson::toChunk).toList();
            byte[] hash = expectedHashHex == null
                ? null
                : HexFormat.of().parseHex(expectedHashHex);
            return new SidecarMeta(relPath, size, sourceMtime, chunkCount, chunks, hash);
        }
    }

    private static final class ChunkJson {
        public int idx;
        public long offset;
        public long len;

        static ChunkJson from(Chunk c) {
            ChunkJson j = new ChunkJson();
            j.idx = c.idx();
            j.offset = c.offset();
            j.len = c.len();
            return j;
        }

        Chunk toChunk() {
            return new Chunk(idx, offset, len);
        }
    }
}
