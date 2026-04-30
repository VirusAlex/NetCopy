package dev.netcopy.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ByteUnitsTest {

    @Test
    void parsesPlainNumbers() {
        assertEquals(0L, ByteUnits.parse("0"));
        assertEquals(42L, ByteUnits.parse("42"));
        assertEquals(42L, ByteUnits.parse("42B"));
    }

    @Test
    void parsesPowerOfTwoSuffixes() {
        assertEquals(1024L, ByteUnits.parse("1K"));
        assertEquals(1024L, ByteUnits.parse("1KB"));
        assertEquals(8L * 1024L * 1024L, ByteUnits.parse("8MB"));
        assertEquals(1024L * 1024L * 1024L, ByteUnits.parse("1GB"));
        assertEquals(1024L * 1024L * 1024L * 1024L, ByteUnits.parse("1TB"));
    }

    @Test
    void caseAndWhitespaceTolerant() {
        assertEquals(8L * 1024L * 1024L, ByteUnits.parse(" 8mb "));
        assertEquals(8L * 1024L * 1024L, ByteUnits.parse("8 mb"));
        assertEquals(8L * 1024L * 1024L, ByteUnits.parse("8Mb"));
    }

    @Test
    void supportsFractionalSizes() {
        assertEquals(1536L, ByteUnits.parse("1.5K"));
    }

    @Test
    void rejectsNullAndEmpty() {
        assertThrows(IllegalArgumentException.class, () -> ByteUnits.parse(null));
        assertThrows(IllegalArgumentException.class, () -> ByteUnits.parse(""));
        assertThrows(IllegalArgumentException.class, () -> ByteUnits.parse("   "));
    }

    @Test
    void rejectsUnknownUnits() {
        assertThrows(IllegalArgumentException.class, () -> ByteUnits.parse("8XB"));
        assertThrows(IllegalArgumentException.class, () -> ByteUnits.parse("8MiB"));
    }

    @Test
    void rejectsNegativeAndNonNumeric() {
        assertThrows(IllegalArgumentException.class, () -> ByteUnits.parse("-1MB"));
        assertThrows(IllegalArgumentException.class, () -> ByteUnits.parse("MB"));
        assertThrows(IllegalArgumentException.class, () -> ByteUnits.parse("abc"));
    }
}
