package dev.netcopy.config;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Objects;

/**
 * Holds the active shared-secret token and validates supplied tokens in constant time.
 *
 * <p>Used by both the HTTP/WS layer (header {@code X-NetCopy-Token}) and the TCP HELLO
 * frame validator. The token is stored as a {@code volatile byte[]} so {@link #rotate}
 * is observable across threads without locking; comparisons run on a local snapshot of
 * the reference, so a concurrent rotation cannot corrupt an in-flight match.</p>
 *
 * <p>All comparisons go through {@link MessageDigest#isEqual(byte[], byte[])}, which on
 * Java 17+ is constant-time independent of the position of the first differing byte
 * (and of the inputs' lengths). This avoids leaking token bytes through timing
 * side-channels.</p>
 */
public final class TokenGate {

    private volatile byte[] currentTokenBytes;

    /**
     * @param initialToken the initial token; must be non-null and non-empty
     * @throws NullPointerException     if {@code initialToken} is null
     * @throws IllegalArgumentException if {@code initialToken} is empty
     */
    public TokenGate(String initialToken) {
        this.currentTokenBytes = encode(initialToken);
    }

    /**
     * Constant-time comparison of {@code supplied} against the currently active token.
     *
     * @param supplied the token presented by the client; may be null
     * @return {@code true} iff {@code supplied} is non-null and matches the active token
     */
    public boolean matches(String supplied) {
        if (supplied == null) {
            return false;
        }
        byte[] suppliedBytes = supplied.getBytes(StandardCharsets.UTF_8);
        // Snapshot the volatile reference once; a concurrent rotate() will not affect this call.
        byte[] active = this.currentTokenBytes;
        return MessageDigest.isEqual(active, suppliedBytes);
    }

    /**
     * @return the currently active token, decoded as UTF-8
     */
    public String currentToken() {
        return new String(this.currentTokenBytes, StandardCharsets.UTF_8);
    }

    /**
     * Atomically replaces the active token. Subsequent {@link #matches} calls compare
     * against the new value; the previous token is discarded.
     *
     * @param newToken the replacement token; must be non-null and non-empty
     * @throws NullPointerException     if {@code newToken} is null
     * @throws IllegalArgumentException if {@code newToken} is empty
     */
    public void rotate(String newToken) {
        this.currentTokenBytes = encode(newToken);
    }

    private static byte[] encode(String token) {
        Objects.requireNonNull(token, "token");
        if (token.isEmpty()) {
            throw new IllegalArgumentException("token must not be empty");
        }
        // Defensive copy: getBytes already returns a fresh array, so this is implicitly defensive.
        return token.getBytes(StandardCharsets.UTF_8);
    }
}
