package dev.netcopy.util;

import java.util.Locale;

/**
 * Parses human-friendly byte-size strings such as {@code "8MB"} or {@code "1GB"} into longs.
 *
 * <p>Accepts an optional unit suffix (case-insensitive): {@code B} (bytes), {@code KB}/{@code K},
 * {@code MB}/{@code M}, {@code GB}/{@code G}, {@code TB}/{@code T}. No suffix means bytes. The
 * factor is power-of-two (KB = 1024, MB = 1024², ...). Whitespace between number and unit is
 * tolerated.
 */
public final class ByteUnits {

    private ByteUnits() {}

    /**
     * Parses {@code text} into a non-negative byte count.
     *
     * @throws IllegalArgumentException if the text is null, empty, or has an unrecognised suffix
     */
    public static long parse(String text) {
        if (text == null) {
            throw new IllegalArgumentException("byte-size string is null");
        }
        String s = text.trim().toUpperCase(Locale.ROOT);
        if (s.isEmpty()) {
            throw new IllegalArgumentException("byte-size string is empty");
        }
        int splitAt = s.length();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!(Character.isDigit(c) || c == '.' || c == '+' || c == '-')) {
                splitAt = i;
                break;
            }
        }
        String numberPart = s.substring(0, splitAt).trim();
        String unitPart = s.substring(splitAt).trim();
        if (numberPart.isEmpty()) {
            throw new IllegalArgumentException("byte-size '" + text + "' has no numeric prefix");
        }
        long factor = factorFor(unitPart, text);
        try {
            double n = Double.parseDouble(numberPart);
            if (n < 0) {
                throw new IllegalArgumentException("byte-size '" + text + "' is negative");
            }
            return Math.round(n * factor);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("byte-size '" + text + "' is not a number", e);
        }
    }

    private static long factorFor(String unit, String original) {
        return switch (unit) {
            case "", "B" -> 1L;
            case "K", "KB" -> 1024L;
            case "M", "MB" -> 1024L * 1024L;
            case "G", "GB" -> 1024L * 1024L * 1024L;
            case "T", "TB" -> 1024L * 1024L * 1024L * 1024L;
            default -> throw new IllegalArgumentException(
                "byte-size '" + original + "' has unrecognised unit '" + unit + "'");
        };
    }
}
