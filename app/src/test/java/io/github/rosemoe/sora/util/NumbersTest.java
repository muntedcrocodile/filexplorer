// SPDX-License-Identifier: LGPL-2.1-or-later
package io.github.rosemoe.sora.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Collections;
import java.util.Random;
import org.junit.Test;

public class NumbersTest {
    private static final int MIN = Integer.MIN_VALUE;
    private static final int MAX = Integer.MAX_VALUE;

    @Test
    public void onlyTheReplacementIsOnTheClassPath() throws Exception {
        String path = "io/github/rosemoe/sora/util/Numbers.class";
        assertEquals(1, Collections.list(Numbers.class.getClassLoader().getResources(path)).size());
        assertTrue(Numbers.FILEXPLORER_REPLACEMENT);
    }

    @Test
    public void compiledCallersFindEveryMember() throws Exception {
        assertPublicStatic(int.class, "stringSize", int.class);
        assertPublicStatic(void.class, "getChars", int.class, int.class, char[].class);
        assertPublicStatic(int.class, "clearBit", int.class, int.class);
        assertPublicStatic(int.class, "coerceIn", int.class, int.class, int.class);
        assertEquals(Modifier.PUBLIC, Numbers.class.getModifiers());
    }

    private static void assertPublicStatic(Class<?> result, String name, Class<?>... parameters) throws Exception {
        Method method = Numbers.class.getDeclaredMethod(name, parameters);
        assertEquals(name, result, method.getReturnType());
        assertEquals(name, Modifier.PUBLIC | Modifier.STATIC, method.getModifiers());
    }

    @Test
    public void stringSizeCountsDigitsAndSign() {
        int[][] cases = {
            {0, 1}, {7, 1}, {9, 1}, {10, 2}, {99, 2}, {100, 3}, {999, 3}, {1000, 4}, {1234567, 7}, {MAX, 10},
            {-1, 2}, {-9, 2}, {-10, 3}, {-99, 3}, {-100, 4}, {MIN + 1, 11}, {MIN, 11},
        };
        for (int[] c : cases) {
            assertEquals("stringSize(" + c[0] + ")", c[1], Numbers.stringSize(c[0]));
        }
    }

    @Test
    public void getCharsEndsAtThePositionAndLeavesTheRest() {
        assertChars("0###", 0, 1);
        assertChars("42####", 42, 2);
        assertChars("###42#", 42, 5);
        assertChars("####42", 42, 6);
        assertChars("-42###", -42, 3);
        assertChars("12345", 12345, 5);
        assertChars("###12345", 12345, 8);
        assertChars("-2147483648", MIN, 11);
    }

    private static void assertChars(String expected, int value, int end) {
        char[] buffer = new char[expected.length()];
        Arrays.fill(buffer, '#');
        Numbers.getChars(value, end, buffer);
        assertEquals(expected, new String(buffer));
    }

    @Test
    public void getCharsRejectsTextThatDoesNotFit() {
        assertOutOfBounds(12345, 4, 8);
        assertOutOfBounds(-42, 2, 8);
        assertOutOfBounds(7, 0, 4);
        assertOutOfBounds(7, -1, 4);
        assertOutOfBounds(7, 5, 4);
        assertOutOfBounds(12345, 5, 3);
        assertOutOfBounds(1, 1, 0);
        assertThrows(NullPointerException.class, () -> Numbers.getChars(1, 1, null));
    }

    private static void assertOutOfBounds(int value, int end, int length) {
        assertThrows(value + " ending at " + end + " in " + length, ArrayIndexOutOfBoundsException.class,
            () -> Numbers.getChars(value, end, new char[length]));
    }

    @Test
    public void matchesIntegerToStringAtBoundaries() {
        for (long power = 1; power <= 10_000_000_000L; power *= 10) {
            for (long offset = -2; offset <= 2; offset++) {
                assertMatchesToString((int) Math.min(power + offset, MAX));
                assertMatchesToString((int) Math.max(-power + offset, MIN));
            }
        }
        for (int offset = 0; offset <= 1000; offset++) {
            assertMatchesToString(offset);
            assertMatchesToString(-offset);
            assertMatchesToString(MAX - offset);
            assertMatchesToString(MIN + offset);
        }
    }

    @Test
    public void matchesIntegerToStringForRandomValues() {
        Random random = new Random(20261225);
        for (int i = 0; i < 200_000; i++) {
            // The shift gives every length a fair share. Plain random ints are nearly all 9 or 10 digits long.
            assertMatchesToString(random.nextInt() >> random.nextInt(32));
        }
    }

    /** Checks both the start of the buffer, as Sora uses it, and text with old content on each side. */
    private static void assertMatchesToString(int value) {
        String text = Integer.toString(value);
        assertEquals(text, text.length(), Numbers.stringSize(value));
        assertChars(text + "####", value, text.length());
        assertChars("###" + text + "#", value, text.length() + 3);
    }

    @Test
    public void clearBitSwitchesOneFlagOff() {
        int[][] cases = {
            {0, 1, 0}, {5, 4, 1}, {5, 1, 4}, {5, 2, 5}, {5, 0, 5}, {-1, 1, -2}, {-1, MIN, MAX}, {MIN, MIN, 0},
        };
        for (int[] c : cases) {
            assertEquals("clearBit(" + c[0] + ", " + c[1] + ")", c[2], Numbers.clearBit(c[0], c[1]));
        }
    }

    @Test
    public void coerceInLimitsTheValueAndPrefersMin() {
        int[][] cases = {
            {5, 0, 10, 5}, {-1, 0, 10, 0}, {11, 0, 10, 10}, {0, 0, 10, 0}, {10, 0, 10, 10}, {5, 3, 3, 3},
            {MIN, 0, 1, 0}, {MAX, MIN, MAX, MAX},
            // An empty range gives min and does not throw.
            {5, 10, 0, 10}, {-5, 10, 0, 10}, {20, 10, 0, 10}, {5, 0, -1, 0},
        };
        for (int[] c : cases) {
            assertEquals("coerceIn(" + c[0] + ", " + c[1] + ", " + c[2] + ")", c[3], Numbers.coerceIn(c[0], c[1], c[2]));
        }
    }
}
