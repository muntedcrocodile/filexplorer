// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal

import java.nio.charset.CodingErrorAction

/** Only the owner holds these handles. No fd/PID reattachment or general kill API. */
internal object NativeShell {
    init { System.loadLibrary("filexplorer_pty") }
    @JvmStatic external fun open(executable: ByteArray, home: ByteArray, cwd: ByteArray, terminfo: ByteArray, rows: Int, columns: Int): Long
    @JvmStatic external fun pid(handle: Long): Int
    @JvmStatic external fun write(handle: Long, bytes: ByteArray, control: Boolean): Int
    @JvmStatic external fun read(handle: Long, control: Boolean, timeoutMs: Int): ByteArray?
    @JvmStatic external fun waitNoHang(handle: Long): Int
    @JvmStatic external fun resize(handle: Long, rows: Int, columns: Int, width: Int, height: Int)
    @JvmStatic external fun disconnectControl(handle: Long)
}

internal fun strictUtf8(text: String, maxBytes: Int): ByteArray {
    require(text.length <= maxBytes && '\u0000' !in text) { "Bounded NUL-free UTF8 required" }
    val encoded = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(text))
    require(encoded.remaining() <= maxBytes) { "UTF8 byte bound" }
    return ByteArray(encoded.remaining()).also { encoded.get(it) }
}
