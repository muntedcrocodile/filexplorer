// SPDX-License-Identifier: AGPL-3.0-or-later
package com.termux.terminal;

import junit.framework.TestCase;

import java.util.Arrays;
import java.util.Random;

/** FileXplorer: {@link TerminalRow#copyInterval} gives the result of upstream's version, which copied one character at a time. */
public class TerminalRowCopyTest extends TestCase {

	/** Narrow, wide, zero width; each with one and with two java chars. */
	private static final int[] CODE_POINTS = {'a', 'b', ' ', 0x1D11E, 0x679C, 0x679D, 0x2070E, 0x0301, 0x0308, 0xE0100};

	public void testCodePointWidths() {
		int[] widths = {1, 1, 1, 1, 2, 2, 2, 0, 0, 0};
		for (int i = 0; i < CODE_POINTS.length; i++) assertEquals("index=" + i, widths[i], WcWidth.width(CODE_POINTS[i]));
	}

	public void testSameResultAsCopyingCharacterByCharacter() {
		final long seed = 20261226L;
		final Random random = new Random(seed);
		int cutAtSourceStart = 0, cutAtSourceEnd = 0, cutAtDestinationStart = 0, cutAtDestinationEnd = 0, cutAtBothEnds = 0;
		int ontoItself = 0, ontoItselfCut = 0;
		for (int round = 0; round < 3000; round++) {
			final int columns = 4 + random.nextInt(12);
			// The same operations on both. Several copies per round, so that rows with leftovers and grown arrays are used too.
			final TerminalRow[] expected = {new TerminalRow(columns, 1), new TerminalRow(columns, 2)};
			final TerminalRow[] actual = {new TerminalRow(columns, 1), new TerminalRow(columns, 2)};
			for (int step = 0; step < 10; step++) {
				for (int i = random.nextInt(round % 3 == 0 ? 60 : 8); i > 0; i--) {
					int row = random.nextInt(2), column = random.nextInt(columns), style = random.nextInt();
					int codePoint = CODE_POINTS[random.nextInt(round % 5 == 0 ? 3 : CODE_POINTS.length)];
					if (column == columns - 1 && WcWidth.width(codePoint) == 2) continue;
					expected[row].setChar(column, codePoint, style);
					actual[row].setChar(column, codePoint, style);
				}
				if (round % 4 == 1) {
					// Full cells, so that the limit is reached where the marks of two cells meet.
					for (int row = 0; row < 2; row++) {
						int column = random.nextInt(columns);
						for (int i = 0; i < 20; i++) {
							expected[row].setChar(column, 0x0301, row);
							actual[row].setChar(column, 0x0301, row);
						}
					}
				}
				int width = random.nextInt(4) == 0 ? columns : 1 + random.nextInt(columns);
				int from = random.nextInt(columns - width + 1), to = random.nextInt(columns - width + 1);
				int source = random.nextInt(2), destination = random.nextInt(2);

				boolean sourceStart = isSecondHalf(expected[source], from), sourceEnd = isSecondHalf(expected[source], from + width);
				boolean destinationStart = isSecondHalf(expected[destination], to);
				boolean destinationEnd = isSecondHalf(expected[destination], to + width);
				if (sourceStart) cutAtSourceStart++;
				if (sourceEnd) cutAtSourceEnd++;
				if (destinationStart) cutAtDestinationStart++;
				if (destinationEnd) cutAtDestinationEnd++;
				if ((sourceStart || destinationStart) && (sourceEnd || destinationEnd)) cutAtBothEnds++;
				if (source == destination) {
					ontoItself++;
					if (sourceStart || sourceEnd || destinationStart || destinationEnd) ontoItselfCut++;
				}

				String context = "seed=" + seed + ", round=" + round + ", step=" + step + ", columns=" + columns + ", from=" + from
					+ ", width=" + width + ", to=" + to + ", source=" + describe(expected[source])
					+ ", destination=" + (source == destination ? "same row" : describe(expected[destination]));
				copyCharacterByCharacter(expected[destination], expected[source], from, from + width, to);
				try {
					actual[destination].copyInterval(actual[source], from, from + width, to);
				} catch (RuntimeException e) {
					throw new AssertionError(context, e);
				}
				for (int row = 0; row < 2; row++) assertRowsEqual(context, expected[row], actual[row]);
			}
		}
		// The random rows really cover each kind.
		for (int count : new int[]{cutAtSourceStart, cutAtSourceEnd, cutAtDestinationStart, cutAtDestinationEnd, cutAtBothEnds, ontoItself, ontoItselfCut})
			assertTrue("count=" + count, count > 300);
	}

	private static void assertRowsEqual(String context, TerminalRow expected, TerminalRow actual) {
		assertEquals(context, describe(expected), describe(actual));
		assertTrue(context, Arrays.equals(expected.mStyle, actual.mStyle));
		assertEquals(context, expected.mHasNonOneWidthOrSurrogateChars, actual.mHasNonOneWidthOrSurrogateChars);
	}

	/** The characters in use, with everything outside ASCII as an escape. */
	private static String describe(TerminalRow row) {
		StringBuilder result = new StringBuilder("'");
		for (int i = 0; i < row.getSpaceUsed(); i++) {
			char c = row.mText[i];
			if (c < 128) result.append(c);
			else result.append(String.format("\\u%04X", (int) c));
		}
		return result.append("'").toString();
	}

	private static boolean isSecondHalf(TerminalRow row, int column) {
		int current = 0;
		for (int i = 0; i < row.getSpaceUsed() && current < column; i += Character.isHighSurrogate(row.mText[i]) ? 2 : 1)
			current += WcWidth.width(row.mText, i);
		return current > column;
	}

	/** Upstream's copyInterval, unchanged except for the receiver and the check for a second half. */
	private static void copyCharacterByCharacter(TerminalRow row, TerminalRow line, int sourceX1, int sourceX2, int destinationX) {
		row.mHasNonOneWidthOrSurrogateChars |= line.mHasNonOneWidthOrSurrogateChars;
		final int x1 = line.findStartOfColumn(sourceX1);
		final int x2 = line.findStartOfColumn(sourceX2);
		boolean startingFromSecondHalfOfWideChar = isSecondHalf(line, sourceX1);
		final char[] sourceChars = (row == line) ? Arrays.copyOf(line.mText, line.mText.length) : line.mText;
		int latestNonCombiningWidth = 0;
		for (int i = x1; i < x2; i++) {
			char sourceChar = sourceChars[i];
			int codePoint = Character.isHighSurrogate(sourceChar) ? Character.toCodePoint(sourceChar, sourceChars[++i]) : sourceChar;
			if (startingFromSecondHalfOfWideChar) {
				// Just treat copying second half of wide char as copying whitespace.
				codePoint = ' ';
				startingFromSecondHalfOfWideChar = false;
			}
			int w = WcWidth.width(codePoint);
			if (w > 0) {
				destinationX += latestNonCombiningWidth;
				sourceX1 += latestNonCombiningWidth;
				latestNonCombiningWidth = w;
			}
			row.setChar(destinationX, codePoint, line.getStyle(sourceX1));
		}
	}

}
