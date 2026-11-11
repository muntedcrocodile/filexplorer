// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal

import android.view.KeyEvent
import com.termux.terminal.TextStyle
import dev.muntedcrocodile.filexplorer.core.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

/** Bytes obtained by external ncurses from EXACT compiled authored data, not hand-transcribed
 * expected sequences. Matrix maps every selected capability to pinned source facts. */
class AuthoredCapabilitiesTest {
    private val replies = ByteArrayOutputStream()
    private val vt = TermuxEmulatorAdapter(TerminalSize(80,24,0,0)) { replies.write(it) }
    private val caps = javaClass.getResourceAsStream("/terminfo/capabilities.tsv")!!.bufferedReader().useLines { lines -> lines.associate { line ->
        val (name, hex) = line.split('\t'); name to hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    } }
    private fun cap(name: String) = vt.acceptOutput(caps.getValue(name))
    private fun text(value: String) = vt.acceptOutput(value.toByteArray())
    private fun at(row: Int, col: Int) = assertEquals(row to col, vt.screen.cursorRow to vt.screen.cursorCol)
    private fun row(n: Int) = vt.screen.screen.getSelectedText(0,n,79,n)
    @Test fun defaults() {
        assertEquals(80,vt.screen.mColumns);assertEquals(24,vt.screen.mRows)
        text("X".repeat(80)); at(0,79);text("Y");at(1,1) // am + xenl delayed wrap
        cap("cr");at(1,0);cap("ht");at(1,8);cap("cbt");at(1,0)
    }
    @Test fun basic() { cap("bel");text("ab");cap("cr");at(0,0);cap("ht");at(0,8);cap("ind");at(1,8);cap("ri");at(0,8) }
    @Test fun cursor() {
        cap("ht");cap("cbt");at(0,0)
        cap("cup");at(2,3);cap("sc");cap("home");at(0,0);cap("rc");at(2,3)
        cap("hpa");at(2,2);cap("vpa");at(2,2)
        cap("cuu1");at(1,2);cap("cud1");at(2,2);cap("cub1");at(2,1);cap("cuf1");at(2,2)
        cap("cuu");at(0,2);cap("cud");at(2,2);cap("cub");at(2,0);cap("cuf");at(2,2)
        cap("civis");assertFalse(vt.screen.shouldCursorBeVisible());cap("cnorm");assertTrue(vt.screen.shouldCursorBeVisible())
        cap("csr");cap("cup");cap("ind");cap("ind");at(3,3) // scrolling region 2..3
    }
    @Test fun erase() {
        text("abc\r\nsecond");cap("home");cap("setab");cap("el");assertTrue(row(0).isBlank())
        assertEquals(21,TextStyle.decodeBackColor(vt.screen.screen.getStyleAt(0,0))) // bce
        text("abc");cap("el1");assertTrue(row(0).isBlank())
        cap("home");text("abcdef");cap("home");cap("ech");assertTrue(row(0).startsWith("  cdef"))
        cap("ed");assertTrue(row(0).isBlank());assertTrue(row(1).isBlank());text("abc");cap("clear");at(0,0);assertTrue(row(0).isBlank())
    }
    @Test fun editing() {
        text("abcd");cap("home");cap("ich1");assertTrue(row(0).startsWith(" abcd"));cap("dch1");assertTrue(row(0).startsWith("abcd"))
        cap("ich");assertTrue(row(0).startsWith("  abcd"));cap("dch");assertTrue(row(0).startsWith("abcd"))
        cap("smir");text("X");cap("rmir");text("Y");assertTrue(row(0).startsWith("XYbcd"))
        cap("home");cap("il1");assertTrue(row(0).isBlank());cap("dl1");assertTrue(row(0).startsWith("XYbcd"))
        cap("il");assertTrue(row(1).isBlank());cap("dl");assertTrue(row(0).startsWith("XYbcd"))
    }
    @Test fun attributes() {
        val effects = mapOf("bold" to 1,"dim" to 256,"invis" to 32,"rev" to 16,"smul" to 4,"smso" to 16,"sitm" to 2)
        for ((name,bit) in effects) {cap("sgr0");cap("home");cap(name);text("X");assertEquals(name,bit,TextStyle.decodeEffect(vt.screen.screen.getStyleAt(0,0)))}
        for ((on,off) in listOf("smul" to "rmul","smso" to "rmso","sitm" to "ritm")) {cap("sgr0");cap("home");cap(on);cap(off);text("X");assertEquals(0,TextStyle.decodeEffect(vt.screen.screen.getStyleAt(0,0)))}
        cap("home");cap("sgr");text("q");assertTrue(row(0).startsWith("─"));assertEquals(1+4+16+32+256,TextStyle.decodeEffect(vt.screen.screen.getStyleAt(0,0)))
        cap("sgr0");cap("home");text("q");assertTrue(row(0).startsWith("q"));assertEquals(0,TextStyle.decodeEffect(vt.screen.screen.getStyleAt(0,0)))
    }
    @Test fun indexed_colors() {cap("setaf");cap("setab");text("X");var style=vt.screen.screen.getStyleAt(0,0);assertEquals(196,TextStyle.decodeForeColor(style));assertEquals(21,TextStyle.decodeBackColor(style));cap("op");text("Y");style=vt.screen.screen.getStyleAt(0,1);assertEquals(256,TextStyle.decodeForeColor(style));assertEquals(257,TextStyle.decodeBackColor(style))}
    @Test fun graphics() {
        cap("smacs");val pairs=caps.getValue("acsc").toString(Charsets.US_ASCII).chunked(2);text(pairs.joinToString(""){it[1].toString()});cap("rmacs");text("q")
        assertTrue(row(0).startsWith("◆▒°±┘┐┌└┼⎺⎻─⎼⎽├┤┴┬│≤≥π≠£·q"))
    }
    @Test fun screen_key_modes() {text("MAIN");cap("smcup");assertTrue(vt.screen.isAlternateBufferActive);text("ALT");cap("rmcup");assertFalse(vt.screen.isAlternateBufferActive);assertTrue(row(0).startsWith("MAIN"));cap("smkx");assertTrue(vt.screen.isCursorKeysApplicationMode);assertTrue(vt.screen.isKeypadApplicationMode);cap("rmkx");assertFalse(vt.screen.isCursorKeysApplicationMode);assertFalse(vt.screen.isKeypadApplicationMode)}
    @Test fun keys() {
        cap("smkx")
        val names=mapOf("kcuu1" to TerminalKey.UP,"kcud1" to TerminalKey.DOWN,"kcub1" to TerminalKey.LEFT,"kcuf1" to TerminalKey.RIGHT,"khome" to TerminalKey.HOME,"kend" to TerminalKey.END,"kpp" to TerminalKey.PAGE_UP,"knp" to TerminalKey.PAGE_DOWN,"kdch1" to TerminalKey.DELETE,"kbs" to TerminalKey.BACKSPACE)
        for ((name,key) in names) {val output=ByteArrayOutputStream();vt.handleInput(TerminalInput.Key(key)){output.write(it)};assertArrayEquals(name,caps.getValue(name),output.toByteArray())}
        fun hardware(name:String,code:Int,mods:Modifiers=Modifiers()) {val output=ByteArrayOutputStream();assertTrue(vt.encodeKey(code,mods,{output.write(it)}));assertArrayEquals(name,caps.getValue(name),output.toByteArray())}
        hardware("kich1",KeyEvent.KEYCODE_INSERT);hardware("kcbt",KeyEvent.KEYCODE_TAB,Modifiers(shift=true));hardware("kent",KeyEvent.KEYCODE_NUMPAD_ENTER)
        for(i in 1..12)hardware("kf$i",KeyEvent.KEYCODE_F1+i-1)
    }
    @Test fun cpr() {cap("cup");cap("u7");assertEquals("\u001b[3;4R",replies.toString("UTF-8"));assertEquals("\u001b[%i%d;%dR",caps.getValue("u6").toString(Charsets.US_ASCII))}
}
