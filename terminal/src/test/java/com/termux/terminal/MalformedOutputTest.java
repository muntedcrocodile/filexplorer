// SPDX-License-Identifier: AGPL-3.0-or-later
package com.termux.terminal;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/** FileXplorer: output that no well-behaved program sends must neither throw nor disturb what follows it. */
public class MalformedOutputTest extends TerminalTestCase {

	/** Larger than any int once parsed; 2^32 + 1, so an unchecked parser reads it as 1. */
	private static final String WRAPS_TO_ONE = "4294967297";
	private static final String INT_MAX = "2147483647";

	/** Like {@link #withTerminalSized(int, int)}, but with a client, as in the app. */
	private TerminalTestCase withClientAndSize(int columns, int rows) {
		mTerminal = new TerminalEmulator(mOutput, columns, rows, 100, new TerminalSessionClient() {});
		return this;
	}

	public void testResetColorIgnoresIndexesOutsideThePalette() {
		for (String index : new String[]{"999", "259", "-1", INT_MAX, "99999999999"}) {
			withTerminalSized(4, 2).enterString("\033]104;" + index + "\007ok").assertLinesAre("ok  ", "    ");
		}
	}

	public void testResetColorSkipsUnreadableEntries() {
		int[] defaults = TerminalColors.COLOR_SCHEME.mDefaultColors;
		for (String list : new String[]{"x", ";", "1;", ";1", "1;;2", "1;x;2", "1;999;2;", "x;1;2"}) {
			withTerminalSized(4, 2).enterString("\033]4;1;#123456;2;#123456;3;#123456\007");
			enterString("\033]104;" + list + "\033\\ok").assertLinesAre("ok  ", "    ");
			assertColor(1, list.contains("1") ? defaults[1] : 0xFF123456);
			assertColor(2, list.contains("2") ? defaults[2] : 0xFF123456);
			assertColor(3, 0xFF123456);
		}
	}

	/** Already worked: the last palette entry, and the three special colors stored after it. */
	public void testResetColorKeepsAcceptingTheWholePalette() {
		int[] defaults = TerminalColors.COLOR_SCHEME.mDefaultColors;
		withTerminalSized(4, 2).enterString("\033]4;255;#123456\007\033]10;#123456;#123456;#123456\007");
		enterString("\033]104;255;256;257;258\007");
		for (int i = 255; i < TextStyle.NUM_INDEXED_COLORS; i++) assertColor(i, defaults[i]);
	}

	public void testCapabilityRequestIgnoresNamesThatAreNotHex() {
		for (String name : new String[]{"zz", "4g", "4G", "4/", "4:", "4@", "4`", "+1", "-1", "0x", "\uFF11\uFF11"}) {
			withClientAndSize(4, 2);
			assertEnteringStringGivesResponse("\033P+q" + name + "\033\\ok", "");
			assertLinesAre("ok  ", "    ");
		}
		// A valid name after an invalid one is still answered ("Co", 256 colors).
		assertEnteringStringGivesResponse("\033P+qzz;436f\033\\", "\033P1+r436f=323536\033\\");
	}

	/** An empty name has no answer, and thousands fit into one request. */
	public void testCapabilityRequestIgnoresEmptyNames() {
		withClientAndSize(4, 2);
		assertEnteringStringGivesResponse("\033P+q\033\\", "");
		assertEnteringStringGivesResponse("\033P+q;;;436f\033\\", "\033P1+r436f=323536\033\\");
	}

	public void testCursorForwardStopsAtTheRightEdge() {
		for (String count : new String[]{INT_MAX, WRAPS_TO_ONE, "99999999999999999999"}) {
			withTerminalSized(5, 2).enterString("X\033[" + count + "CY").assertLinesAre("X   Y", "     ");
			withTerminalSized(5, 2).enterString("X\033[" + count + "aY").assertLinesAre("X   Y", "     ");
		}
	}

	public void testCursorDownStopsAtTheLastRow() {
		for (String count : new String[]{INT_MAX, WRAPS_TO_ONE}) {
			for (String command : new String[]{"B", "E", "e"}) {
				withTerminalSized(3, 5).enterString("\r\n\033[" + count + command).assertCursorAt(4, 0);
				enterString("Y").assertLinesAre("   ", "   ", "   ", "   ", "Y  ");
			}
		}
	}

	/** Already worked: programs find the screen size by moving far beyond it, and set oversized scroll regions. */
	public void testLargeArgumentsOfRealProgramsKeepWorking() {
		withTerminalSized(5, 3).enterString("\033[999;999H").assertCursorAt(2, 4);
		enterString("\033[9999;9999H").assertCursorAt(2, 4);
		assertEnteringStringGivesResponse("\033[6n", "\033[3;5R");
		withTerminalSized(3, 3).enterString("\033[2;9999r\033[3;1Ha\r\nb").assertLinesAre("   ", "a  ", "b  ");
	}

	/** One command fills at most one screen. ncurses never asks for more than a line. */
	public void testRepeatFillsAtMostOneScreen() {
		withTerminalSized(3, 2).enterString("a\033[9999b").assertLinesAre("aaa", "a  ");
		assertEquals(1, mTerminal.getScreen().getActiveTranscriptRows());
		// Already worked: a full line.
		withTerminalSized(5, 2).enterString("-\033[4b").assertLinesAre("-----", "     ");
	}

	/** As in xterm. A combining character would only pile up on the same cell. */
	public void testRepeatIgnoresZeroWidthCharacters() {
		withTerminalSized(4, 2).enterString("a\u0301\033[3b").assertLinesAre("a\u0301   ", "    ");
		enterString("b\033[b").assertLinesAre("a\u0301bb ", "    ");
	}

	/** The lower cap between margins: the same screen as from repeating the character itself, apart from the last row. */
	public void testRepeatBetweenLeftAndRightMargins() {
		final int columns = 8, rows = 6;
		// The whole height or only some rows, with the cursor in, above, below, left and right of the region.
		for (String region : new String[]{"\033[8;8s", "\033[1;1s", "\033[4;5s", "\033[2;7s", "\033[7;8s\033[3;5r", "\033[4;4s\033[3;5r"}) {
			for (String cursor : new String[]{"\033[1;1H", "\033[4;4H", "\033[6;8H", "\033[2;8H"}) {
				for (String character : new String[]{"x", "枝"}) {
					String start = "\033[?69h" + region + cursor + character;
					// Up to one row, which is more than programs ask for, nothing changes at all.
					for (int count = 1; count <= columns; count++) {
						String context = (start + count).replace('\033', '^');
						withTerminalSized(columns, rows).enterString(start + repeat(character, count));
						String[] expected = screen();
						int row = mTerminal.getCursorRow(), column = mTerminal.getCursorCol();
						withTerminalSized(columns, rows).enterString(start + "\033[" + count + "b");
						assertEquals(context, Arrays.asList(expected), Arrays.asList(screen()));
						assertEquals(context, row, mTerminal.getCursorRow());
						assertEquals(context, column, mTerminal.getCursorCol());
					}
					String context = (start + "9999").replace('\033', '^');
					withTerminalSized(columns, rows).enterString(start + repeat(character, 500));
					String[] expected = screen();
					int row = mTerminal.getCursorRow();
					withTerminalSized(columns, rows).enterString(start + "\033[9999b");
					String[] actual = screen();
					assertEquals(context, row, mTerminal.getCursorRow());
					expected[row] = actual[row] = "";
					assertEquals(context, Arrays.asList(expected), Arrays.asList(actual));
				}
			}
		}
	}

	/**
	 * Between margins, repeating a character gives the same as sending it that often, however large the count is.
	 * Not compared, because each scroll used to change more of them: characters with marks and wide characters from
	 * before that a wide character or the edge of the region cuts, and the style under the second half of a wide one.
	 * Nor is a repeated wide character across the left edge of the region, which leaves a blank in another color there.
	 */
	public void testRepeatBetweenMarginsIsTheSameAsSendingEachCharacter() {
		final long seed = 20261225L;
		final Random random = new Random(seed);
		for (int round = 0; round < 6000; round++) {
			final int columns = 4 + random.nextInt(9), rows = 3 + random.nextInt(6);
			final int left = 1 + random.nextInt(columns), right = left + random.nextInt(columns - left + 1);
			final int top = 1 + random.nextInt(rows), bottom = top + random.nextInt(rows - top + 1);
			final boolean wide = random.nextInt(3) == 0;
			final String character = wide ? "枝" : "x";
			StringBuilder start = new StringBuilder();
			// A wide character in a region of one column stays where it is, and only the rows above it would still move.
			for (int i = wide && left == right ? 0 : columns * rows; i > 0; i--) {
				start.append("\033[3").append(random.nextInt(8)).append('m').append((char) ('a' + random.nextInt(26)));
				if (!wide && random.nextInt(4) == 0) start.append('\u0301');
			}
			start.append("\033[35m\033[?69h\033[").append(left).append(';').append(right).append("s\033[").append(top).append(';').append(bottom).append('r');
			if (random.nextInt(4) == 0) start.append("\033[?7l");
			if (random.nextInt(3) == 0) start.append("\033[4h");
			final int row = 1 + random.nextInt(rows);
			int column = 1 + random.nextInt(columns);
			// The left margin is the second to last column at most. No wide character may start right before the region.
			final int regionLeft = Math.min(left, columns - 1);
			if (wide && column < regionLeft && (regionLeft - column) % 2 == 1) column++;
			start.append("\033[").append(row).append(';').append(column).append('H').append(character);
			// Margins at the edges of the screen are the same as none, and there REP stops after one screen.
			final int most = left == 1 && right == columns ? columns * rows : 3 * columns * rows;
			final int count = 1 + random.nextInt(random.nextBoolean() ? Math.min(2 * columns, most) : most);
			final String context = "seed=" + seed + ", round=" + round + ", " + columns + "x" + rows + ", count=" + count + ", "
				+ start.toString().replace('\033', '^');

			List<String> expected = new ArrayList<>(), actual = new ArrayList<>();
			withTerminalSized(columns, rows).enterString(start + repeat(character, count));
			addState(expected);
			withTerminalSized(columns, rows).enterString(start + "\033[" + count + "b");
			addState(actual);
			assertEquals(context, String.join("\n", expected), String.join("\n", actual));
		}
	}

	/** Also what the next character does, which depends on whether the cursor is about to wrap. */
	private void addState(List<String> state) {
		for (int i = 0; i < 2; i++) {
			state.addAll(Arrays.asList(screen()));
			for (int y = 0; y < mTerminal.mRows; y++) {
				TerminalRow row = mTerminal.getScreen().allocateFullLineIfNecessary(mTerminal.getScreen().externalToInternalRow(y));
				StringBuilder line = new StringBuilder(row.mLineWrap ? "wrap" : "");
				for (int x = 0; x < mTerminal.mColumns; x += Math.max(1, WcWidth.width(row.mText, row.findStartOfColumn(x))))
					line.append(' ').append(Long.toHexString(row.getStyle(x)));
				state.add(line.toString());
			}
			state.add("cursor " + mTerminal.getCursorRow() + "," + mTerminal.getCursorCol() + " scrolled " + mTerminal.getScrollCounter());
			enterString("y");
		}
	}

	private static String repeat(String s, int count) {
		StringBuilder result = new StringBuilder();
		for (int i = 0; i < count; i++) result.append(s);
		return result.toString();
	}

	private String[] screen() {
		String[] result = new String[mTerminal.mRows];
		for (int i = 0; i < result.length; i++) {
			TerminalRow row = mTerminal.getScreen().allocateFullLineIfNecessary(mTerminal.getScreen().externalToInternalRow(i));
			result[i] = new String(row.mText, 0, row.getSpaceUsed());
		}
		return result;
	}

	/** As in xterm, scrolling by more than the region is the same as scrolling it all away. */
	public void testScrollUpStopsWhenTheRegionIsEmpty() {
		withTerminalSized(3, 4).enterString("1\r\n2\r\n3\r\nhi\033[9999S").assertLinesAre("   ", "   ", "   ", "   ");
		assertHistoryStartsWith("hi ", "3  ", "2  ", "1  ");
		assertEquals(4, mTerminal.getScreen().getActiveTranscriptRows());
		// Rows outside the region stay.
		withTerminalSized(3, 4).enterString("1\r\n2\r\n3\r\nhi\033[2;3r\033[9999S").assertLinesAre("1  ", "   ", "   ", "hi ");
		assertEquals(2, mTerminal.getScreen().getActiveTranscriptRows());
	}

	/** Already worked: scrolling by several lines at once between left and right margins. */
	public void testScrollUpBetweenLeftAndRightMargins() {
		for (String scroll : new String[]{"\033[2S", "\033[S\033[S"}) {
			withTerminalSized(5, 4).enterString("ABCDEFGHIJKLMNOPQRST\033[?69h\033[2;4s" + scroll);
			assertLinesAre("ALMNE", "FQRSJ", "K   O", "P   T");
			assertEquals(2, mTerminal.getScrollCounter());
			assertEquals(0, mTerminal.getScreen().getActiveTranscriptRows());
		}
		withTerminalSized(5, 4).enterString("ABCDEFGHIJKLMNOPQRST\033[?69h\033[2;4s\033[2;3r\033[99S");
		assertLinesAre("ABCDE", "F   J", "K   O", "PQRST");
	}

	/** With left and right margins on, the cursor can stand left of the left margin. */
	public void testBackspaceStopsAtTheScreenEdgeOutsideTheMargins() {
		withTerminalSized(10, 2).enterString("\033[?69h\033[5;8s").assertCursorAt(0, 0);
		enterString("\b").assertCursorAt(0, 0);
		enterString("X").assertLinesAre("X         ", "          ");
	}

	public void testWideCharacterInTheLastColumnBeyondTheRightMargin() {
		withTerminalSized(6, 3).enterString("\033[?69h\033[1;3s\033[1;6H枝");
		assertLinesAre("      ", "枝    ", "      ");
		// Without autowrap it is dropped, as at the right margin.
		withTerminalSized(6, 3).enterString("\033[?7l\033[?69h\033[1;3s\033[1;6H枝");
		assertLinesAre("      ", "      ", "      ");
	}

	/** DECDC cleared from the cursor row's number instead of its column. */
	public void testDeleteColumnsOnALowerRow() {
		withTerminalSized(5, 3).enterString("ABCDEFGHIJKLMNO\033[3;1H\033['~").assertLinesAre("BCDE ", "GHIJ ", "LMNO ");
		withTerminalSized(5, 3).enterString("ABCDEFGHIJKLMNO\033[1;3H\033[2'~").assertLinesAre("ABE  ", "FGJ  ", "KLO  ");
	}

	public void testChangeAttributesStaysInsideTheMargins() {
		final int bold = TextStyle.CHARACTER_ATTRIBUTE_BOLD;
		for (char command : new char[]{'r', 't'}) {
			withTerminalSized(5, 6).enterString("\033[2*x\033[?6h\033[?69h\033[3;5s\033[3;6r\033[1;1;99;99;1$" + command);
			for (int row = 0; row < 6; row++)
				for (int column = 0; column < 5; column++)
					assertEquals("row=" + row + ", column=" + column, row >= 2 && column >= 2 ? bold : 0,
						TextStyle.decodeEffect(getStyleAt(row, column)) & bold);
		}
	}

	/** Unlimited, they overflow the row's length and make every write to the row slower. */
	public void testCombiningCharactersPerCellAreLimited() {
		StringBuilder marks = new StringBuilder();
		for (int i = 0; i < 100; i++) marks.append('\u0301');
		withTerminalSized(4, 2).enterString("a" + marks + "b");
		TerminalRow row = mTerminal.getScreen().allocateFullLineIfNecessary(mTerminal.getScreen().externalToInternalRow(0));
		assertEquals("four cells and 15 marks", 4 + 15, row.getSpaceUsed());
		// Already worked: a few marks on one cell, more than any script needs.
		withTerminalSized(4, 2).enterString("a" + marks.substring(0, 10) + "b").assertLineIs(0, "a" + marks.substring(0, 10) + "b  ");
	}

	/** 2^32 + 2 is not "set title", and 2^32 + 5 is not color 5. */
	public void testOperatingSystemCommandNumbersDoNotWrapAround() {
		withTerminalSized(4, 2).enterString("\033]4294967298;title\007");
		assertNull(mTerminal.getTitle());
		enterString("\033]4;4294967301;#123456\007").assertColor(5, TerminalColors.COLOR_SCHEME.mDefaultColors[5]);
		enterString("ok").assertLinesAre("ok  ", "    ");
	}

	/** Already worked: four-byte sequences beyond the last code point become a replacement character. */
	public void testCodePointsBeyondUnicode() {
		withTerminalSized(4, 2);
		mTerminal.append(new byte[]{(byte) 0xF7, (byte) 0xBF, (byte) 0xBF, (byte) 0xBF, 'o', 'k'}, 6);
		assertLinesAre("\uFFFDok ", "    ");
	}

	/** Mostly valid pieces in random order and states. The fixed seed makes a failure repeatable. */
	public void testRandomSequences() {
		final long seed = 20261225L;
		final Random random = new Random(seed);
		final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
		withClientAndSize(12, 6);
		for (int step = 0; step < 20000; step++) {
			byte[] output = randomOutput(random);
			String context = "seed=" + seed + ", step=" + step + ", terminal=" + mTerminal + ", output=" + Arrays.toString(output);
			try {
				if (random.nextInt(50) == 0) mTerminal.resize(4 + random.nextInt(17), 2 + random.nextInt(9));
				mTerminal.append(output, output.length);
				if (step % 10 == 0) assertInvariants();
			} catch (RuntimeException | AssertionError e) {
				throw new AssertionError(context, e);
			}
			int row = mTerminal.getCursorRow(), column = mTerminal.getCursorCol();
			assertTrue(context, row >= 0 && row < mTerminal.mRows && column >= 0 && column < mTerminal.mColumns);
			assertTrue("Too slow. " + context, System.nanoTime() < deadline);
		}
	}

	private static String pick(Random random, String... choices) {
		return choices[random.nextInt(choices.length)];
	}

	private static byte[] randomOutput(Random random) {
		StringBuilder s = new StringBuilder();
		switch (random.nextInt(10)) {
			case 0:
			case 1: // Text, with wide, combining and supplementary characters.
				for (int i = random.nextInt(20); i >= 0; i--)
					s.append(pick(random, "a", "b", "q", " ", "枝", "\u0301", "\uD83D\uDE00", "é", "\u200B"));
				break;
			case 2: // Controls and two character escapes.
				s.append(pick(random, "\b", "\t", "\r", "\n", "\r\n", "\016", "\017", "\030", "\007", "\0336", "\0337", "\0338",
					"\0339", "\033D", "\033E", "\033F", "\033H", "\033M", "\033c", "\033(0", "\033(B", "\033)0", "\033#8", "\033"));
				break;
			case 3: // Modes, including margins, origin mode, autowrap and the alternate screen.
				s.append("\033[").append(pick(random, "?1", "?3", "?6", "?7", "?47", "?69", "?1048", "?1049", "4"))
					.append(pick(random, "h", "h", "l", "r", "s"));
				break;
			case 4: // Operating system commands and device control strings.
				s.append(pick(random, "\033]", "\033P+q", "\033P$q"));
				for (int i = random.nextInt(8); i >= 0; i--)
					s.append(pick(random, "0", "4", "10", "52", "104", "255", "999", ";", ";", ";", "?", "#123456", "#", "x", "436f", "\"p"));
				s.append(pick(random, "\007", "\033\\", "\033\\", ""));
				break;
			case 5: // Bytes, often not valid UTF-8.
				byte[] bytes = new byte[1 + random.nextInt(12)];
				random.nextBytes(bytes);
				return bytes;
			default: // Any control sequence with any arguments.
				s.append("\033[").append(pick(random, "", "", "", "", "?", ">"));
				for (int i = random.nextInt(6); i > 0; i--)
					s.append(pick(random, "", "0", "1", "2", "3", "4", "5", "7", "10", "38", "88", "9999")).append(i > 1 ? ";" : "");
				s.append(pick(random, "", "", "", "", "", "$", "$", "'", "\"", "*", " ", "!"));
				String finals = "@ABCDEFGHIJKLMPSTXZ`abcdefghlmnpqrstuvxz{}~";
				s.append(finals.charAt(random.nextInt(finals.length())));
		}
		return s.toString().getBytes(StandardCharsets.UTF_8);
	}

}
