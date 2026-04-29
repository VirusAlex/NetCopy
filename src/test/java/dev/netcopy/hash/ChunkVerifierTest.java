package dev.netcopy.hash;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkVerifierTest {

    private static byte[] hash16(int seed) {
        byte[] h = new byte[16];
        for (int i = 0; i < 16; i++) h[i] = (byte) (seed + i);
        return h;
    }

    @Test
    void equalArraysPass() {
        assertDoesNotThrow(() -> ChunkVerifier.verify(hash16(0), hash16(0)));
    }

    @Test
    void differentContentThrows() {
        HashMismatchException ex = assertThrows(
            HashMismatchException.class,
            () -> ChunkVerifier.verify(hash16(0), hash16(1)));
        // Sanity: message contains both hex digests.
        String msg = ex.getMessage();
        assertTrue(msg.contains("expected="));
        assertTrue(msg.contains("actual="));
    }

    @Test
    void differentLengthThrows() {
        assertThrows(
            HashMismatchException.class,
            () -> ChunkVerifier.verify(new byte[16], new byte[15]));
    }

    @Test
    void nullExpectedThrowsNpe() {
        assertThrows(NullPointerException.class,
            () -> ChunkVerifier.verify(null, new byte[16]));
    }

    @Test
    void nullActualThrowsNpe() {
        assertThrows(NullPointerException.class,
            () -> ChunkVerifier.verify(new byte[16], null));
    }

    @Test
    void emptyArraysPass() {
        assertDoesNotThrow(() -> ChunkVerifier.verify(new byte[0], new byte[0]));
    }
}
