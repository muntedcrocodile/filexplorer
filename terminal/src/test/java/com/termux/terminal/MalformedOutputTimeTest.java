// SPDX-License-Identifier: AGPL-3.0-or-later
package com.termux.terminal;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

/**
 * FileXplorer: the emulator runs on the main thread, so no single sequence may keep it busy.
 * JUnit 4, because the upstream JUnit 3 test case has no timeouts.
 */
public class MalformedOutputTimeTest {

	private static void enter(String output) {
		enter(80, 24, output);
	}

	private static void enter(int columns, int rows, String output) {
		TerminalEmulator terminal = new TerminalEmulator(new TerminalTestCase.MockTerminalOutput(), columns, rows, 5000,
			new TerminalSessionClient() {});
		byte[] bytes = output.getBytes(StandardCharsets.UTF_8);
		terminal.append(bytes, bytes.length);
	}

	@Test(timeout = 5000)
	public void hugeRepeatCountEnds() {
		enter("X\033[2147483647b");
	}

	@Test(timeout = 5000)
	public void hugeScrollCountEnds() {
		enter("X\033[2147483647S");
	}

	/** Each mark made the next one slower to add, until the row's length overflowed. */
	@Test(timeout = 5000)
	public void manyCombiningCharactersEnd() {
		StringBuilder marks = new StringBuilder("a");
		for (int i = 0; i < 40000; i++) marks.append('\u0301');
		enter(marks.toString());
	}

	private static String repeat(String s, int count) {
		StringBuilder result = new StringBuilder();
		for (int i = 0; i < count; i++) result.append(s);
		return result.toString();
	}

	/** Copying a row took time proportional to the square of its length. */
	@Test(timeout = 10000)
	public void copyingAScreenFullOfCombiningCharactersEnds() {
		String screen = "\033[H" + repeat("a" + repeat("\u0301", 15), 50 * 40);
		enter(50, 40, screen + repeat("\033[$v\033[2$v", 400));
	}

	/** The same with a wide character across the edge of the copied columns. Copies to other rows, so that it stays there. */
	@Test(timeout = 10000)
	public void copyingRowsThatCutAWideCharacterEnds() {
		String screen = "\033[H" + repeat("枝" + repeat("a" + repeat("\u0301", 15), 48), 40);
		enter(50, 40, screen + repeat("\033[1;2;20;;1;21;1$v", 600));
	}

	/** Every ignored mark still looked for its cell from the start of the row. */
	@Test(timeout = 10000)
	public void repeatingACombiningCharacterEnds() {
		String row = repeat("a" + repeat("\u0301", 15), 50);
		enter(50, 40, row + "\u0301" + repeat("\033[9999b", 1000));
	}

	/** Every character scrolled the region by a line. */
	@Test(timeout = 10000)
	public void repeatingInAOneColumnRegionEnds() {
		String screen = "\033[H" + repeat("a" + repeat("\u0301", 15), 50 * 40);
		enter(50, 40, screen + "\033[?69h\033[49;49s\033[40;49Hx" + repeat("\033[9999b", 300));
	}

	/** Every character was written to the last cell of the row again. */
	@Test(timeout = 10000)
	public void repeatingInTheLastColumnWithoutAutowrapEnds() {
		String row = "\033[H" + repeat("a" + repeat("\u0301", 15), 50);
		enter(50, 40, row + "\033[?7lx" + repeat("\033[9999b", 1000));
	}

	/** Each of the rows was copied once per scrolled line. */
	@Test(timeout = 10000)
	public void scrollingBetweenLeftAndRightMarginsEnds() {
		String screen = "\033[H" + repeat("枝" + repeat(" ", 148), 60);
		enter(150, 60, screen + "\033[?69h\033[2;999s" + repeat("\033[99S", 200));
	}

}
