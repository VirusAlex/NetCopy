package dev.netcopy.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TokenGateTest {

    @Test
    void constructorRejectsNull() {
        assertThrows(NullPointerException.class, () -> new TokenGate(null));
    }

    @Test
    void constructorRejectsEmptyString() {
        // Empty token is meaningless as a shared secret — refuse it loudly rather than silently
        // accept a no-auth configuration.
        assertThrows(IllegalArgumentException.class, () -> new TokenGate(""));
    }

    @Test
    void matchesCorrectTokenReturnsTrue() {
        TokenGate gate = new TokenGate("s3cret");
        assertTrue(gate.matches("s3cret"));
    }

    @Test
    void matchesWrongTokenReturnsFalse() {
        TokenGate gate = new TokenGate("s3cret");
        assertFalse(gate.matches("wrong"));
    }

    @Test
    void matchesIsCaseSensitive() {
        TokenGate gate = new TokenGate("s3cret");
        assertFalse(gate.matches("S3CRET"));
    }

    @Test
    void matchesNullReturnsFalseAndDoesNotThrow() {
        TokenGate gate = new TokenGate("s3cret");
        assertFalse(gate.matches(null));
    }

    @Test
    void matchesEmptyStringReturnsFalse() {
        TokenGate gate = new TokenGate("s3cret");
        assertFalse(gate.matches(""));
    }

    @Test
    void matchesShorterPrefixReturnsFalse() {
        TokenGate gate = new TokenGate("s3cret");
        assertFalse(gate.matches("s3c"));
    }

    @Test
    void matchesLongerStringReturnsFalse() {
        TokenGate gate = new TokenGate("s3cret");
        assertFalse(gate.matches("s3cretXYZ"));
    }

    @Test
    void currentTokenReturnsInitialValue() {
        TokenGate gate = new TokenGate("s3cret");
        assertEquals("s3cret", gate.currentToken());
    }

    @Test
    void currentTokenReflectsRotation() {
        TokenGate gate = new TokenGate("first");
        gate.rotate("second");
        assertEquals("second", gate.currentToken());
    }

    @Test
    void rotateMakesOldTokenInvalidImmediately() {
        TokenGate gate = new TokenGate("first");
        assertTrue(gate.matches("first"));
        gate.rotate("second");
        assertFalse(gate.matches("first"));
    }

    @Test
    void rotateMakesNewTokenValidImmediately() {
        TokenGate gate = new TokenGate("first");
        gate.rotate("second");
        assertTrue(gate.matches("second"));
    }

    @Test
    void rotateRejectsNull() {
        TokenGate gate = new TokenGate("first");
        assertThrows(NullPointerException.class, () -> gate.rotate(null));
        // Original token must still work after a failed rotate.
        assertTrue(gate.matches("first"));
    }

    @Test
    void rotateRejectsEmptyString() {
        TokenGate gate = new TokenGate("first");
        assertThrows(IllegalArgumentException.class, () -> gate.rotate(""));
        assertTrue(gate.matches("first"));
    }

    @Test
    void multipleRotationsKeepOnlyLatestValid() {
        TokenGate gate = new TokenGate("v1");
        gate.rotate("v2");
        gate.rotate("v3");
        assertFalse(gate.matches("v1"));
        assertFalse(gate.matches("v2"));
        assertTrue(gate.matches("v3"));
    }

    @Test
    void nonAsciiTokenIsMatchedAsUtf8() {
        // Cyrillic + emoji round-trips through UTF-8 byte comparison.
        String token = "пароль-🔑";
        TokenGate gate = new TokenGate(token);
        assertTrue(gate.matches(token));
        assertFalse(gate.matches("пароль"));
        assertEquals(token, gate.currentToken());
    }

    /**
     * Note: a real timing-side-channel test is unreliable in a JUnit JVM (JIT, GC, OS scheduler).
     * We document instead that constant-time comparison is delegated to
     * {@link java.security.MessageDigest#isEqual}, which on Java 17+ is constant-time
     * irrespective of input length and the position of the first mismatching byte.
     */
    @Test
    void documentedConstantTimeUsesMessageDigestIsEqual() {
        TokenGate gate = new TokenGate("s3cret");
        // Several mismatches at different positions — all must return false. We do not assert
        // timing here (flaky), only correctness across mismatch positions.
        assertFalse(gate.matches("X3cret"));
        assertFalse(gate.matches("s3creX"));
        assertFalse(gate.matches("s3creT"));
        assertFalse(gate.matches("\0\0\0\0\0\0"));
    }
}
