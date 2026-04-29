package dev.netcopy.hash;

import net.openhft.hashing.LongTupleHashFunction;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;

/**
 * XXH3-128 implementation of {@link Hasher}.
 *
 * <p>The {@code zero-allocation-hashing} library does not expose an incremental XXH3 API — only
 * one-shot {@code hashBytes}. NetCopy hashes individual chunks (≤ 32 MiB by design), so a single
 * chunk's bytes fit comfortably in heap; the hasher buffers all updates in a
 * {@link ByteArrayOutputStream} and computes the digest in one shot.
 *
 * <p>Output is the canonical XXH3-128 byte layout: bytes 0..7 are the high 64 bits big-endian,
 * bytes 8..15 are the low 64 bits big-endian. This matches what the reference C implementation
 * produces via {@code XXH128_canonicalFromHash}, and is the encoding used on the wire (see
 * {@code DataHead.xxh3} in the TCP framing contract).
 */
public final class Xxh3Hasher implements Hasher {

    private static final LongTupleHashFunction XX128 = LongTupleHashFunction.xx128();

    private ByteArrayOutputStream buf = new ByteArrayOutputStream();

    public Xxh3Hasher() {
    }

    @Override
    public void update(ByteBuffer src) {
        Objects.requireNonNull(src, "src");
        ensureOpen();
        int remaining = src.remaining();
        if (remaining == 0) return;
        if (src.hasArray()) {
            byte[] arr = src.array();
            int off = src.arrayOffset() + src.position();
            buf.write(arr, off, remaining);
            src.position(src.position() + remaining);
        } else {
            byte[] tmp = new byte[remaining];
            src.get(tmp);
            buf.write(tmp, 0, tmp.length);
        }
    }

    @Override
    public void update(byte[] arr, int off, int len) {
        Objects.requireNonNull(arr, "arr");
        if (off < 0 || len < 0 || off > arr.length - len) {
            throw new IndexOutOfBoundsException(
                "off=" + off + " len=" + len + " arr.length=" + arr.length);
        }
        ensureOpen();
        if (len == 0) return;
        buf.write(arr, off, len);
    }

    @Override
    public byte[] digest() {
        ensureOpen();
        byte[] all = buf.toByteArray();
        // Free the accumulator and prevent reuse.
        buf = null;

        long[] lo_hi = XX128.hashBytes(all);
        // zero-allocation-hashing 0.16: lo_hi[0] = low 64 bits, lo_hi[1] = high 64 bits.
        // Canonical XXH3-128 byte order is high half first, low half second (big-endian).
        return ByteBuffer.allocate(16)
            .order(ByteOrder.BIG_ENDIAN)
            .putLong(lo_hi[1])
            .putLong(lo_hi[0])
            .array();
    }

    private void ensureOpen() {
        if (buf == null) {
            throw new IllegalStateException("Hasher already finalized via digest()");
        }
    }
}
