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
		TerminalEmulator terminal = new TerminalEmulator(new TerminalTestCase.MockTerminalOutput(), 80, 24, 5000,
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

}
