package dev.netcopy.hash;

import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * Compares an expected hash against an actually-computed one.
 *
 * <p>Comparison goes through {@link MessageDigest#isEqual(byte[], byte[])}, which is documented
 * as constant-time. Although NetCopy operates inside a trusted LAN and a timing oracle on a
 * file-content hash mismatch is not part of the threat model, constant-time compare is cheap
 * and removes a class of footguns from future code that may reuse this verifier.
 */
public final class ChunkVerifier {

    private ChunkVerifier() {}

    /**
     * Verifies that {@code actual} equals {@code expected}.
     *
     * @throws HashMismatchException if the two arrays differ in length or content.
     * @throws NullPointerException  if either argument is {@code null}.
     */
    public static void verify(byte[] expected, byte[] actual) {
        if (expected == null) throw new NullPointerException("expected");
        if (actual == null) throw new NullPointerException("actual");
        if (expected.length != actual.length || !MessageDigest.isEqual(expected, actual)) {
            throw new HashMismatchException(
                "chunk hash mismatch: expected="
                    + HexFormat.of().formatHex(expected)
                    + " actual="
                    + HexFormat.of().formatHex(actual));
        }
    }
}
