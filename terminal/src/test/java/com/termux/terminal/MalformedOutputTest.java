// SPDX-License-Identifier: AGPL-3.0-or-later
package com.termux.terminal;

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
		for (String name : new String[]{"zz", "4g", "+1", "-1", "0x", "\uFF11\uFF11"}) {
			withClientAndSize(4, 2);
			assertEnteringStringGivesResponse("\033P+q" + name + "\033\\ok", "");
			assertLinesAre("ok  ", "    ");
		}
		// A valid name after an invalid one is still answered ("Co", 256 colors).
		assertEnteringStringGivesResponse("\033P+qzz;436f\033\\", "\033P1+r436f=323536\033\\");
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

	/** As in xterm, scrolling by more than the region is the same as scrolling it all away. */
	public void testScrollUpStopsWhenTheRegionIsEmpty() {
		withTerminalSized(3, 4).enterString("1\r\n2\r\n3\r\nhi\033[9999S").assertLinesAre("   ", "   ", "   ", "   ");
		assertHistoryStartsWith("hi ", "3  ", "2  ", "1  ");
		assertEquals(4, mTerminal.getScreen().getActiveTranscriptRows());
		// Rows outside the region stay.
		withTerminalSized(3, 4).enterString("1\r\n2\r\n3\r\nhi\033[2;3r\033[9999S").assertLinesAre("1  ", "   ", "   ", "hi ");
		assertEquals(2, mTerminal.getScreen().getActiveTranscriptRows());
	}

}
