package dev.netcopy.hash;

/**
 * Thrown when a verifier observes a digest that does not match the expected value
 * (e.g. a corrupted chunk or a peer that violated the protocol).
 *
 * <p>Unchecked: hash mismatches are non-recoverable for the in-flight transfer of that chunk —
 * the caller's strategy is to re-pull and retry, not to catch and continue inline.
 */
public final class HashMismatchException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public HashMismatchException(String message) {
        super(message);
    }

    public HashMismatchException(String message, Throwable cause) {
        super(message, cause);
    }
}
