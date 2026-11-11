// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal

import dev.muntedcrocodile.filexplorer.core.*
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

internal data class NativeFrame(val kind: String, val id: Long, val at: NativePosition, val body: String)
internal class NativeProtocol {
    var position: NativePosition? = null
        private set
    fun parse(bytes: ByteArray): NativeFrame {
        checkWire(bytes.size in 1..20000, "Ingress bound")
        val text = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        val fields = text.split('|'); checkWire(fields.size == 4, "Frame")
        val id = number(fields[1], true); val token = fields[2].split(',')
        checkWire(token.size == 6 && token[0].matches(Regex("[0-9a-f]{16}")), "Native token")
        val owner = ShellOwner(SessionId(token[0]), number(token[3]), number(token[4]), OwnerRole.valueOf(token[5]))
        val at = NativePosition(owner, number(token[2]), number(token[1]))
        val previous = position
        checkWire(at.sequence == (previous?.sequence ?: 0) + 1 && (previous == null ||
            at.owner.session == previous.owner.session && at.epoch >= previous.epoch), "Native incarnation/order")
        if (previous == null) checkWire(owner.context == 1L && owner.generation == 1L && owner.role == OwnerRole.ACTIVE, "Initial owner")
        if (previous != null && owner != previous.owner) checkWire(owner.generation == previous.owner.generation + 1 &&
            owner.context != previous.owner.context && fields[0] == "RETAIN_RESULT", "Owner change without operation")
        return NativeFrame(fields[0], id, at, fields[3])
    }
    fun commit(frame: NativeFrame) { position = frame.at }
    companion object {
        fun checkWire(ok: Boolean, message: String) { if (!ok) throw IOException(message) }
        fun number(text: String, zero: Boolean = false): Long {
            checkWire(text.matches(Regex("[0-9]{1,9}")), "Bounded native number")
            return text.toLong().also { checkWire(zero || it > 0, "Positive native number") }
        }
        fun path(hex: String, empty: Boolean = false): String? {
            checkWire(hex.length <= 4096 && hex.length % 2 == 0 && hex.matches(Regex("[0-9a-f]*")), "Native path hex")
            if (empty && hex.isEmpty()) return null
            val bytes = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            checkWire(bytes.isNotEmpty() && bytes[0] == 47.toByte() && bytes.none { it == 0.toByte() }, "Native absolute path")
            return Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        }
        fun hex(text: String): String = strictUtf8(text, 2048).joinToString("") { "%02x".format(it.toInt() and 255) }
        fun mapping(quality: String, logicalHex: String, physicalHex: String, binding: (String) -> ShellBinding): AddressEvidence {
            checkWire(quality in setOf("KNOWN", "PHYSICAL_ONLY", "UNKNOWN", "TOO_LONG", "UNREPRESENTABLE"), "Address quality")
            val logical = path(logicalHex, quality != "KNOWN"); val physical = path(physicalHex, quality != "KNOWN")
            checkWire(quality == "KNOWN" || logical == null, "Unknown logical mapping")
            return if (quality == "KNOWN") AddressEvidence.Known(AbsolutePath(logical!!), AbsolutePath(physical!!), binding(logical))
                else AddressEvidence.Unknown(quality)
        }
    }
}
