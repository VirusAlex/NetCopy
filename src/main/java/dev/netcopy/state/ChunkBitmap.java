package dev.netcopy.state;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Mutable bitmap of completed chunks, persisted as {@code chunks.bitmap} alongside
 * {@code data.partial}. Bit {@code i} is set iff chunk {@code i} has been fully written and
 * fsynced.
 *
 * <p>Layout: a packed byte array of length {@code (chunkCount + 7) / 8}. Bit ordering is
 * little-endian within each byte: bit {@code i} lives in {@code bytes[i/8] & (1 << (i%8))}.
 *
 * <p>{@link #flush()} rewrites the entire file in place via positional
 * {@link FileChannel#write} starting at offset 0, followed by {@link FileChannel#force(boolean)}.
 * No tmp+rename is used: the bitmap is idempotent — if a crash leaves a torn write, any
 * "lost" bit simply causes that chunk to be re-pulled on resume, which is safe.
 *
 * <p>This class is thread-safe: every public mutator and reader synchronises on the same
 * monitor, so concurrent {@code markChunkDone} calls cannot race.
 */
public final class ChunkBitmap {

    private final int chunkCount;
    private final byte[] bytes;
    private final Path file;
    /** Lazily-opened channel for {@link #flush()}; {@code null} if no file is bound. */
    private FileChannel channel;

    /**
     * Creates a fresh, all-zero, in-memory bitmap with no backing file. Calling
     * {@link #flush()} on an instance built this way will throw {@link IllegalStateException}.
     */
    public ChunkBitmap(int chunkCount) {
        this(chunkCount, null);
    }

    /**
     * Package-private constructor used by {@link FileSidecarStore}: creates an in-memory bitmap
     * already bound to {@code file}. The file is not opened until the first {@link #flush()}.
     */
    ChunkBitmap(int chunkCount, Path file) {
        if (chunkCount < 0) {
            throw new IllegalArgumentException("chunkCount must be non-negative, was " + chunkCount);
        }
        this.chunkCount = chunkCount;
        this.bytes = new byte[byteLength(chunkCount)];
        this.file = file;
    }

    /** Bitmap loaded from {@code initial}; ownership of the byte array is transferred. */
    private ChunkBitmap(int chunkCount, Path file, byte[] initial) {
        this.chunkCount = chunkCount;
        this.bytes = initial;
        this.file = file;
    }

    /** Sets bit {@code idx}. Idempotent; thread-safe. */
    public synchronized void set(int idx) {
        checkIdx(idx);
        bytes[idx >>> 3] |= (byte) (1 << (idx & 7));
    }

    /**
     * Clears bit {@code idx}. Used by the post-pull verify path: on full-file hash mismatch
     * the puller wipes every bit so a subsequent Resume re-pulls all chunks. Idempotent;
     * thread-safe. Does NOT flush — the caller is expected to {@link #flush()} once after
     * a batch of mutations to avoid 1 fsync per cleared bit.
     */
    public synchronized void clear(int idx) {
        checkIdx(idx);
        bytes[idx >>> 3] &= (byte) ~(1 << (idx & 7));
    }

    /** Returns whether bit {@code idx} is set. */
    public synchronized boolean get(int idx) {
        checkIdx(idx);
        return (bytes[idx >>> 3] & (1 << (idx & 7))) != 0;
    }

    /** Number of bits currently set. */
    public synchronized int countDone() {
        int total = 0;
        for (byte b : bytes) {
            total += Integer.bitCount(b & 0xFF);
        }
        return total;
    }

    /** Total chunk count this bitmap was sized for. */
    public int total() {
        return chunkCount;
    }

    /**
     * Rewrites the entire bitmap file in place and fsyncs.
     *
     * <p>Writes via positional {@link FileChannel#write} at offset 0. The file size is fixed at
     * construction time (it is created at full byte length), so there is no need to truncate or
     * extend on each flush. The channel is left open for subsequent flushes; it is closed only
     * via {@link #closeChannel()}.
     *
     * @throws IllegalStateException if the bitmap was constructed without a backing file
     */
    public synchronized void flush() {
        write();
        force();
    }

    /**
     * Writes the bitmap bytes to disk via positional {@link FileChannel#write} but does NOT
     * fsync. Used by the batched-flush path in {@link FileSidecarStore}: chunks.bitmap is
     * rewritten on every {@code markChunkDone}, but the durability fence is amortised across
     * a batch. {@link #force()} must be called separately for the bytes to survive a crash.
     *
     * @throws IllegalStateException if the bitmap was constructed without a backing file
     */
    public synchronized void write() {
        if (file == null) {
            throw new IllegalStateException(
                "ChunkBitmap has no backing file; write() requires a file-bound instance");
        }
        try {
            if (channel == null || !channel.isOpen()) {
                channel = FileChannel.open(file,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.CREATE);
            }
            ByteBuffer buf = ByteBuffer.wrap(bytes);
            int pos = 0;
            while (buf.hasRemaining()) {
                int written = channel.write(buf, pos);
                if (written <= 0) {
                    throw new IOException("FileChannel.write returned " + written
                        + " for chunks.bitmap at pos=" + pos);
                }
                pos += written;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("failed to write chunks.bitmap to " + file, e);
        }
    }

    /**
     * Fsyncs the bitmap channel without rewriting bytes. No-op if {@link #write()} has never
     * been called (channel still {@code null}); a future {@link #write()} or {@link #flush()}
     * will open the channel as needed.
     *
     * @throws IllegalStateException if the bitmap was constructed without a backing file
     */
    public synchronized void force() {
        if (file == null) {
            throw new IllegalStateException(
                "ChunkBitmap has no backing file; force() requires a file-bound instance");
        }
        if (channel == null || !channel.isOpen()) {
            return;
        }
        try {
            channel.force(false);
        } catch (IOException e) {
            throw new UncheckedIOException("failed to fsync chunks.bitmap " + file, e);
        }
    }

    /**
     * Closes the underlying file channel if one was opened by {@link #flush()}. Safe to call
     * multiple times; safe to call on an unbound bitmap.
     */
    synchronized void closeChannel() {
        if (channel != null && channel.isOpen()) {
            try {
                channel.close();
            } catch (IOException e) {
                throw new UncheckedIOException("failed to close chunks.bitmap channel", e);
            }
        }
        channel = null;
    }

    /**
     * Reads {@code bitmapFile} from disk and returns a bitmap bound to that path. The on-disk
     * length must equal {@code (expectedCount + 7) / 8}; mismatches throw
     * {@link IllegalStateException}.
     */
    public static ChunkBitmap load(Path bitmapFile, int expectedCount) {
        if (expectedCount < 0) {
            throw new IllegalArgumentException("expectedCount must be non-negative");
        }
        int needed = byteLength(expectedCount);
        byte[] buf = new byte[needed];
        try (FileChannel ch = FileChannel.open(bitmapFile, StandardOpenOption.READ)) {
            long size = ch.size();
            if (size != needed) {
                throw new IllegalStateException(
                    "chunks.bitmap at " + bitmapFile + " has size " + size
                        + " but expected " + needed + " (chunkCount=" + expectedCount + ")");
            }
            ByteBuffer bb = ByteBuffer.wrap(buf);
            int pos = 0;
            while (bb.hasRemaining()) {
                int read = ch.read(bb, pos);
                if (read <= 0) {
                    throw new IOException(
                        "unexpected EOF reading chunks.bitmap at pos=" + pos
                            + " (read=" + read + ")");
                }
                pos += read;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("failed to read chunks.bitmap from " + bitmapFile, e);
        }
        return new ChunkBitmap(expectedCount, bitmapFile, buf);
    }

    private void checkIdx(int idx) {
        if (idx < 0 || idx >= chunkCount) {
            throw new IndexOutOfBoundsException(
                "idx " + idx + " out of range [0," + chunkCount + ")");
        }
    }

    private static int byteLength(int chunkCount) {
        return (chunkCount + 7) >>> 3;
    }
}
