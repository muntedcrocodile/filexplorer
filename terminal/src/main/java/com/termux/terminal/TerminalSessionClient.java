// Modified by FileXplorer from termux-app v0.118.0 (Apache-2.0): reduced to an emulator-only interface without logging.
package com.termux.terminal;

/** FileXplorer adaptation: emulator-only client; no Termux process/session or logging.
 * Deliberately discard diagnostic strings which may include terminal content. */
public interface TerminalSessionClient {
    default void onTerminalCursorStateChange(boolean state) {}
    default Integer getTerminalCursorStyle() { return null; }
    default void logError(String tag, String message) {}
    default void logWarn(String tag, String message) {}
}
