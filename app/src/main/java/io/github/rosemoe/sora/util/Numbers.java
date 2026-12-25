// SPDX-License-Identifier: LGPL-2.1-or-later
package io.github.rosemoe.sora.util;

/**
 * Replaces the class of the same name in Sora Editor 0.23.6. FileXplorer made this change on
 * 25 December 2026. The class was written from a description of what it must do, without the
 * original source or bytecode. The build removes the original from the library, so Sora's
 * compiled code calls this one.
 *
 * <p>Sora draws line numbers with {@link #stringSize} and {@link #getChars} on every frame, so
 * nothing here allocates.
 */
public class Numbers {
    /** Tells this class from the original. The build and tools/ci/verify_sora_numbers.py look for the name. */
    static final boolean FILEXPLORER_REPLACEMENT = true;

    private Numbers() {}

    /** The length of {@code value} in decimal, including any minus sign. */
    public static int stringSize(int value) {
        int size = value < 0 ? 2 : 1;
        for (int rest = value / 10; rest != 0; rest /= 10) {
            size++;
        }
        return size;
    }

    /**
     * Writes {@code value} in decimal so that its last character is at {@code end - 1}.
     *
     * @throws ArrayIndexOutOfBoundsException if the text does not fit before {@code end}, or
     *     {@code end} is beyond the buffer
     */
    public static void getChars(int value, int end, char[] buffer) {
        int position = end;
        int rest = value;
        do {
            // The remainder has the sign of the value. Negating the value first would overflow for MIN_VALUE.
            buffer[--position] = (char) ('0' + Math.abs(rest % 10));
            rest /= 10;
        } while (rest != 0);
        if (value < 0) {
            buffer[--position] = '-';
        }
    }

    /** {@code flags} with {@code flag} switched off. */
    public static int clearBit(int flags, int flag) {
        return flags & ~flag;
    }

    /** {@code value} limited to {@code min..max}. Returns {@code min} if the range is empty. */
    public static int coerceIn(int value, int min, int max) {
        return Math.max(min, Math.min(value, max));
    }
}
