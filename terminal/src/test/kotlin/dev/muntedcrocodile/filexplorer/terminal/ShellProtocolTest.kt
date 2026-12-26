// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import dev.muntedcrocodile.filexplorer.terminal.ShellProtocol.Message
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellProtocolTest {
    @Test fun readyMayNameTheProcess() {
        fun ready(vararg more: String) = ShellProtocol.parse(listOf("ready", "1", *more))
        assertEquals(Message.Ready("1"), ready())
        assertEquals(Message.Ready("1", 4711), ready("4711"))
        assertEquals(Message.Ready("1"), ready("x"))
    }

    private fun bytes(s: String) = s.toByteArray(Charsets.UTF_8)

    @Test fun encodesCdRequestWithPathVerbatim() {
        val path = "/sdcard/a\tb\nc ü \$(x) 'q'"
        assertArrayEquals(bytes("cd\u000042\u0000$path\u0000\u0000"), ShellProtocol.encodeCd(42, path))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsRelativePath() { ShellProtocol.encodeCd(1, "relative/dir") }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNul() { ShellProtocol.encodeCd(1, "/a\u0000b") }

    @Test fun decodesAllMessageKinds() {
        val stream = bytes(
            "ready\u00001\u0000\u0000cwd\u0000/a b\u0000\u0000cdok\u00007\u0000/x\u0000\u0000" +
                "cderr\u00008\u0000/y\u0000missing\u0000\u0000cdskip\u00009\u0000\u0000idle\u0000\u0000busy\u0000\u0000",
        )
        assertEquals(
            listOf(
                Message.Ready("1"), Message.Cwd("/a b"), Message.CdOk(7, "/x"),
                Message.CdError(8, "/y", "missing"), Message.CdSkipped(9), Message.Idle, Message.Busy,
            ),
            ShellProtocol.Decoder().feed(stream),
        )
    }

    @Test fun decodesAcrossArbitraryChunkBoundaries() {
        val path = "/storage/emulated/0/Ünïcödé\ttab\nnewline"
        val stream = bytes("cwd\u0000$path\u0000\u0000cdok\u000012\u0000$path\u0000\u0000")
        for (split in 1 until stream.size) {
            val d = ShellProtocol.Decoder()
            val out = d.feed(stream, 0, split) + d.feed(stream, split, stream.size - split)
            assertEquals("split at $split", listOf(Message.Cwd(path), Message.CdOk(12, path)), out)
        }
        // One byte at a time.
        val d = ShellProtocol.Decoder()
        val out = stream.indices.flatMap { d.feed(stream, it, 1) }
        assertEquals(listOf(Message.Cwd(path), Message.CdOk(12, path)), out)
    }

    @Test fun unknownAndMalformedRecordsAreTolerated() {
        val out = ShellProtocol.Decoder().feed(bytes("future\u0000x\u0000\u0000cdok\u0000notanumber\u0000/p\u0000\u0000cwd\u0000\u0000"))
        assertEquals(Message.Unknown(listOf("future", "x")), out[0])
        assertTrue(out[1] is Message.Unknown)
        assertEquals(Message.Unknown(listOf("cwd")), out[2])
    }

    @Test fun invalidUtf8BecomesReplacementCharacters() {
        val raw = byteArrayOf(*bytes("cwd\u0000/a"), 0xff.toByte(), 0xfe.toByte(), 0, 0)
        assertEquals(listOf(Message.Cwd("/a��")), ShellProtocol.Decoder().feed(raw))
    }

    @Test fun oversizedRecordIsDroppedAndStreamResynchronises() {
        val d = ShellProtocol.Decoder(maxField = 8)
        val out = d.feed(bytes("cwd\u0000/very/long/path\u0000\u0000cwd\u0000/ok\u0000\u0000"))
        assertEquals(listOf(Message.Cwd("/ok")), out)
    }

    @Test fun roundTripsEncodedRecords() {
        val rec = ShellProtocol.encodeRecord(listOf("cderr", "5", "/p q", "denied"))
        assertEquals(listOf(Message.CdError(5, "/p q", "denied")), ShellProtocol.Decoder().feed(rec))
    }
}
