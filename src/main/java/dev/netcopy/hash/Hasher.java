package dev.netcopy.hash;

import java.nio.ByteBuffer;

/**
 * Streaming hash function (XXH3-128).
 *
 * <p>An instance accumulates bytes via {@link #update(ByteBuffer)} or
 * {@link #update(byte[], int, int)} and produces a 16-byte digest with {@link #digest()}.
 * After {@code digest()} the instance is closed and must not be reused — calling
 * {@code update} or {@code digest} again throws {@link IllegalStateException}.
 *
 * <p>Implementations are not thread-safe.
 *
 * <p>The set of permitted implementations is frozen ({@link Xxh3Hasher}); see
 * {@code tasks/contracts/interfaces.md} for the contract.
 */
public sealed interface Hasher permits Xxh3Hasher {

    /**
     * Appends the bytes between {@code buf.position()} and {@code buf.limit()} to the digest input.
     * Advances the buffer's position to its limit on success. The buffer's mark/order are
     * not modified.
     *
     * @param buf source buffer; must not be {@code null}.
     */
    void update(ByteBuffer buf);

    /**
     * Appends {@code len} bytes from {@code arr} starting at {@code off} to the digest input.
     *
     * @param arr source array; must not be {@code null}.
     * @param off offset in {@code arr}; must satisfy {@code 0 <= off <= arr.length}.
     * @param len number of bytes; must satisfy {@code 0 <= len && off + len <= arr.length}.
     */
    void update(byte[] arr, int off, int len);

    /**
     * Returns the 16-byte XXH3-128 digest of all bytes fed via {@code update}. After this call
     * the hasher is closed; further {@code update}/{@code digest} calls throw.
     *
     * @return a fresh 16-byte array (callers may freely mutate it).
     */
    byte[] digest();

    /**
     * Convenience: lower-case hex (32 chars) of {@link #digest()}.
     */
    default String hexDigest() {
        return java.util.HexFormat.of().formatHex(digest());
    }
}
