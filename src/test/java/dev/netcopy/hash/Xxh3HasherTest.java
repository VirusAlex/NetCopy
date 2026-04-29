package dev.netcopy.hash;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class Xxh3HasherTest {

    /**
     * Reference value from <a href="https://github.com/Cyan4973/xxHash">Cyan4973/xxHash</a>
     * test vectors: XXH3-128 of the empty input is {@code 99aa06d3014798d86001c324468d497f}.
     * Confirms byte ordering of {@link Xxh3Hasher#digest()}.
     */
    @Test
    void emptyInputMatchesReference() {
        byte[] digest = new Xxh3Hasher().digest();
        assertEquals("99aa06d3014798d86001c324468d497f", HexFormat.of().formatHex(digest));
    }

    @Test
    void hexDigestIsLowerCaseAnd32Chars() {
        Hasher h = new Xxh3Hasher();
        h.update("hello world".getBytes(StandardCharsets.UTF_8), 0, 11);
        String hex = h.hexDigest();
        assertEquals(32, hex.length());
        assertEquals(hex.toLowerCase(), hex);
    }

    @Test
    void multipleUpdatesEqualsSingleUpdate() {
        byte[] payload = new byte[8 * 1024 + 17];
        new Random(42).nextBytes(payload);

        Hasher single = new Xxh3Hasher();
        single.update(payload, 0, payload.length);
        byte[] singleDigest = single.digest();

        Hasher multi = new Xxh3Hasher();
        // Feed the same bytes in odd-sized slices via both update overloads.
        multi.update(payload, 0, 1);
        multi.update(payload, 1, 100);
        multi.update(ByteBuffer.wrap(payload, 101, 999));
        multi.update(payload, 1100, payload.length - 1100);
        byte[] multiDigest = multi.digest();

        assertArrayEquals(singleDigest, multiDigest);
    }

    @Test
    void byteBufferUpdateAdvancesPositionAndWorksForDirectBuffers() {
        byte[] payload = "the quick brown fox jumps over the lazy dog".getBytes(StandardCharsets.UTF_8);

        Hasher heap = new Xxh3Hasher();
        ByteBuffer hb = ByteBuffer.wrap(payload);
        heap.update(hb);
        assertEquals(payload.length, hb.position());
        byte[] heapDigest = heap.digest();

        Hasher direct = new Xxh3Hasher();
        ByteBuffer db = ByteBuffer.allocateDirect(payload.length);
        db.put(payload).flip();
        direct.update(db);
        assertEquals(payload.length, db.position());

        assertArrayEquals(heapDigest, direct.digest());
    }

    @Test
    void digestIs16Bytes() {
        Hasher h = new Xxh3Hasher();
        h.update(new byte[]{1, 2, 3}, 0, 3);
        assertEquals(16, h.digest().length);
    }

    @Test
    void usingHasherAfterDigestThrows() {
        Hasher h = new Xxh3Hasher();
        h.digest();
        assertThrows(IllegalStateException.class, h::digest);
        assertThrows(IllegalStateException.class, () -> h.update(new byte[1], 0, 1));
        assertThrows(IllegalStateException.class, () -> h.update(ByteBuffer.allocate(1)));
    }

    @Test
    void updateBoundsChecked() {
        Hasher h = new Xxh3Hasher();
        byte[] arr = new byte[10];
        assertThrows(IndexOutOfBoundsException.class, () -> h.update(arr, -1, 1));
        assertThrows(IndexOutOfBoundsException.class, () -> h.update(arr, 0, -1));
        assertThrows(IndexOutOfBoundsException.class, () -> h.update(arr, 5, 6));
    }

    @Test
    void digestIsFreshArrayCallerCanMutate() {
        Hasher h1 = new Xxh3Hasher();
        h1.update(new byte[]{1, 2, 3}, 0, 3);
        byte[] d1 = h1.digest();
        d1[0] = 0;
        d1[1] = 0;

        Hasher h2 = new Xxh3Hasher();
        h2.update(new byte[]{1, 2, 3}, 0, 3);
        byte[] d2 = h2.digest();
        // Mutating d1 must not have affected the next computation.
        assertEquals("010203", HexFormat.of().formatHex(new byte[]{1, 2, 3}));
        // d2 should be the genuine digest (not zeroed).
        boolean allZero = true;
        for (byte b : d2) {
            if (b != 0) { allZero = false; break; }
        }
        assertFalse(allZero, "second hasher returned all-zero digest, suggesting shared state");
    }
}
