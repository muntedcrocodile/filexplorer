// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import com.termux.terminal.TerminalEmulator

/**
 * Works out what a screen reader should say about new terminal output. It exists only while
 * touch exploration is on, and reads nothing but the emulator's screen, so input that the
 * program does not echo is never spoken.
 *
 * It follows the line the cursor is on. Lines the cursor has moved past are finished and are
 * said once; the line it arrives on, usually a prompt, is said as it stands. Rewriting a
 * line or drawing above the cursor says nothing, nor does a full-screen program. If
 * everything above the cursor changed, the lines that were not there before are said.
 */
internal class OutputAnnouncer {
    /** The normal screen at the last look. */
    private var lines: List<ScreenLine> = emptyList()
    private var columns = 0
    private var rows = 0
    /** First row of the cursor's line then, and what has been said of that line. */
    private var cursorRow = 0
    private var heard = ""

    /** Rows scrolled off the screen since the last look. */
    private var scrolled = 0
    /** A full-screen program has been shown since the last look. */
    private var fullScreen = false
    /** The last look found a new screen; a program that keeps doing that is redrawing. */
    private var redrawn = false

    private val pending = ArrayDeque<String>()
    private var skipped = 0

    /** Starts from the current screen, which counts as already read. */
    fun start(emulator: TerminalEmulator) {
        pending.clear()
        skipped = 0
        redrawn = false
        skipToNow(emulator)
    }

    /** Counts the screen as read but keeps what [collect] found, for example around a resize. */
    fun skipToNow(emulator: TerminalEmulator) {
        if (emulator.isAlternateBufferActive) {
            fullScreen = true
            return
        }
        val cursor = emulator.cursorLine()
        remember(emulator, cursor.row, cursor.text)
    }

    /** Called for every batch of output, so it only counts. */
    fun onOutput(emulator: TerminalEmulator, scrolledRows: Int) {
        scrolled += scrolledRows
        if (emulator.isAlternateBufferActive) fullScreen = true
    }

    /** Compares the screen with the last look and queues what is new. */
    fun collect(emulator: TerminalEmulator) {
        if (emulator.isAlternateBufferActive) {
            fullScreen = true
            return
        }
        if (emulator.mColumns != columns || emulator.mRows != rows) {
            // Rows were rearranged, or the normal screen has not been seen yet.
            val returned = fullScreen
            skipToNow(emulator)
            if (returned) say(heard)
            return
        }
        val cursor = emulator.cursorLine()
        if (fullScreen) {
            // Back from a full-screen program, whose scrolling makes the row count useless.
            say(cursor.text)
            remember(emulator, cursor.row, cursor.text)
            return
        }
        val before = cursorRow - scrolled
        val replaced = isReplaced(emulator)
        val redrawing = replaced && redrawn
        redrawn = replaced
        when {
            cursor.row == before && (!replaced || redrawing) -> {
                if (heard.isEmpty()) {
                    say(cursor.text)
                    heard = cursor.text
                }
                remember(emulator, before, heard)
            }
            replaced || cursor.row < before && emulator.isBlank(cursor.end + 1, before) -> {
                // The screen was cleared, at least from the cursor on. Say only what was not there before.
                val known = lines.mapTo(HashSet()) { it.text }
                sayLines(emulator, if (replaced) minOf(-scrolled, cursor.row) else cursor.row, cursor, known = known)
                remember(emulator, cursor.row, cursor.text)
            }
            // Drawing above that line: wait until the cursor moves past it.
            cursor.row < before -> remember(emulator, before, heard)
            else -> {
                sayLines(emulator, before, cursor, heardOfFirst = heard)
                remember(emulator, cursor.row, cursor.text)
            }
        }
    }

    /** The announcement for everything collected: the newest lines that fit, or null if there is nothing to say. */
    fun take(): String? {
        val newest = ArrayDeque<String>()
        var room = MAX_CHARS
        while (pending.isNotEmpty()) {
            val line = pending.removeLast()
            if (line.length > room) {
                if (room >= MIN_PART) newest.addFirst(cut(line, room)) else skipped++
                break
            }
            newest.addFirst(line)
            room -= line.length
        }
        skipped += pending.size
        pending.clear()
        if (skipped > 0) {
            newest.addFirst(if (skipped == 1) "1 earlier line not read" else "$skipped earlier lines not read")
        }
        skipped = 0
        return if (newest.isEmpty()) null else newest.joinToString("\n")
    }

    private fun remember(emulator: TerminalEmulator, cursorRow: Int, heard: String) {
        this.cursorRow = cursorRow
        this.heard = heard
        columns = emulator.mColumns
        rows = emulator.mRows
        scrolled = 0
        fullScreen = false
        lines = buildList {
            var row = 0
            while (row < rows) {
                val line = emulator.lineAt(row)
                add(line)
                row = line.end + 1
            }
        }
    }

    /** True if nothing above the cursor's old line is where it was, allowing for scrolling. */
    private fun isReplaced(emulator: TerminalEmulator): Boolean {
        val top = -emulator.screen.activeTranscriptRows
        var compared = false
        for (line in lines) {
            if (line.row >= cursorRow) break
            val row = line.row - scrolled
            if (line.text.isEmpty() || row < top) continue
            if (emulator.lineAt(row).text == line.text) return false
            compared = true
        }
        return compared
    }

    /** Queues the lines from row [from] to the cursor's, leaving out [known] ones and [heardOfFirst]. */
    private fun sayLines(
        emulator: TerminalEmulator, from: Int, cursor: ScreenLine,
        heardOfFirst: String = "", known: Set<String> = emptySet(),
    ) {
        val top = -emulator.screen.activeTranscriptRows
        val start = maxOf(from, top, emulator.lineStart(maxOf(cursor.row - MAX_LINES, top)))
        skipped += start - from // rows, which is close enough for lines nobody will hear
        var row = start
        while (row < cursor.row) {
            val line = emulator.lineAt(row, cursor.row - 1)
            if (line.text !in known) say(if (row == from) unheard(heardOfFirst, line.text) else line.text)
            row = line.end + 1
        }
        if (cursor.text !in known) say(cursor.text)
    }

    private fun say(text: String) {
        val line = text.trim().replace(BLANKS, " ")
        if (line.isEmpty() || isRule(line)) return
        pending.addLast(line)
        if (pending.size > MAX_LINES) {
            pending.removeFirst()
            skipped++
        }
    }

    private fun TerminalEmulator.cursorLine() = lineAt(lineStart(getCursorRow()))

    private fun TerminalEmulator.isBlank(from: Int, to: Int): Boolean =
        (from..minOf(to, mRows - 1)).all { lineAt(it, it).text.isEmpty() }

    companion object {
        /** About fifteen seconds of speech. */
        const val MAX_CHARS = 300
        const val MAX_LINES = 50
        private const val MIN_PART = 40
        private val BLANKS = Regex(" {2,}")

        /** Separators and bars such as "-----" or "####" carry nothing worth hearing. */
        private fun isRule(line: String) = line.length > 3 && !line.hasLetterOrDigit()

        /** The rest of a line whose start [heard] was already said, going back to the start of a word. */
        internal fun unheard(heard: String, line: String): String {
            if (heard.isEmpty() || !line.startsWith(heard)) return line
            var start = heard.length
            while (start in 1 until line.length && line[start - 1].inWord() && line[start].inWord()) start--
            return line.substring(start)
        }

        private fun Char.inWord() = isLetterOrDigit() || category == CharCategory.NON_SPACING_MARK

        private fun cut(line: String, length: Int): String {
            val end = if (line[length - 1].isHighSurrogate()) length - 1 else length
            return line.substring(0, end) + "…"
        }
    }
}

/**
 * Spaces announcements out: at most one a second, and after a long one roughly the time it
 * takes to say it, so that fast output does not build up a queue of stale speech.
 */
internal class AnnouncementPacer {
    private var last = 0L
    private var pause = 0L

    /** How long to wait from [now], in milliseconds. Output that arrives together is said together. */
    fun delay(now: Long): Long = maxOf(SETTLE_MS, last + pause - now)

    fun announced(now: Long, chars: Int) {
        last = now
        pause = (chars * MS_PER_CHAR).coerceAtLeast(MIN_PAUSE_MS)
    }

    /** New input makes a long wait pointless. True if this shortened it. */
    fun hurry(): Boolean {
        if (pause <= MIN_PAUSE_MS) return false
        pause = MIN_PAUSE_MS
        return true
    }

    companion object {
        const val SETTLE_MS = 200L
        const val MIN_PAUSE_MS = 1_000L
        const val MS_PER_CHAR = 50L
    }
}
