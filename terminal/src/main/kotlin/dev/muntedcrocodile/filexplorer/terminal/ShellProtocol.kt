// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import java.io.ByteArrayOutputStream

/**
 * Framing of the shell-integration side channel (a file for requests and a pipe on
 * the shell's fd 4 for reports, see [FishIntegration]). This channel never carries terminal input or output.
 *
 * A record is a list of non-empty fields, each terminated by NUL, and the record is
 * terminated by an empty field (one extra NUL): `kind\0arg1\0arg2\0\0`. NUL is the only
 * byte that cannot appear in a path, so paths travel verbatim (any bytes, including tabs
 * and newlines); fish writes and reads records with builtins.
 *
 * App -> shell:  `cd <id> <absolute path>`
 * Shell -> app:  `ready <protocol version> [<pid>]`  integration active (sent once at startup).
 *                                              A shell that names its process wants SIGURG
 *                                              after a request, see [RequestWaker]
 *                `cwd <path>`                  the shell's directory changed (and at startup)
 *                `cdok <id> <path>`            request applied; path is the resulting $PWD
 *                `cderr <id> <path> <reason>`  request failed: missing, notdir, denied, failed
 *                `cdskip <id>`                 request superseded by a newer one before it ran
 *                `idle` / `busy`               prompt shown / command line accepted
 */
object ShellProtocol {
    const val VERSION = "1"

    sealed interface Message {
        data class Ready(val version: String, val pid: Int? = null) : Message
        data class Cwd(val path: String) : Message
        data class CdOk(val id: Long, val path: String) : Message
        data class CdError(val id: Long, val path: String, val reason: String) : Message
        data class CdSkipped(val id: Long) : Message
        data object Idle : Message
        data object Busy : Message
        /** A record this version does not understand (ignored by consumers). */
        data class Unknown(val fields: List<String>) : Message
    }

    /** Encodes an app -> shell directory change request. [path] must be absolute and NUL-free. */
    fun encodeCd(id: Long, path: String): ByteArray {
        require(path.startsWith("/")) { "path must be absolute" }
        require('\u0000' !in path) { "path contains NUL" }
        return encodeRecord(listOf("cd", id.toString(), path))
    }

    fun encodeRecord(fields: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        for (f in fields) {
            require(f.isNotEmpty() && '\u0000' !in f) { "invalid field" }
            out.write(f.toByteArray(Charsets.UTF_8))
            out.write(0)
        }
        out.write(0)
        return out.toByteArray()
    }

    fun parse(fields: List<String>): Message {
        fun id(i: Int) = fields.getOrNull(i)?.toLongOrNull()
        return when (fields.firstOrNull()) {
            "ready" -> if (fields.size >= 2) Message.Ready(fields[1], fields.getOrNull(2)?.toIntOrNull()) else null
            "cwd" -> if (fields.size >= 2) Message.Cwd(fields[1]) else null
            "cdok" -> id(1)?.let { i -> fields.getOrNull(2)?.let { Message.CdOk(i, it) } }
            "cderr" -> id(1)?.let { i -> fields.getOrNull(2)?.let { Message.CdError(i, it, fields.getOrNull(3) ?: "failed") } }
            "cdskip" -> id(1)?.let { Message.CdSkipped(it) }
            "idle" -> Message.Idle
            "busy" -> Message.Busy
            else -> null
        } ?: Message.Unknown(fields)
    }

    /**
     * Incremental decoder for the shell -> app stream. Fields are decoded as UTF-8
     * (malformed bytes become U+FFFD). Bounded: an oversized field or record is discarded
     * up to the end of its record instead of growing without limit.
     */
    class Decoder(private val maxField: Int = 64 * 1024, private val maxFields: Int = 16) {
        private val field = ByteArrayOutputStream()
        private val fields = ArrayList<String>()
        private var overflow = false

        fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): List<Message> {
            val out = ArrayList<Message>()
            for (i in offset until offset + length) {
                val b = bytes[i]
                if (b != 0.toByte()) {
                    if (field.size() < maxField) field.write(b.toInt()) else overflow = true
                    continue
                }
                if (field.size() == 0) {
                    // Empty field: end of record.
                    if (!overflow && fields.isNotEmpty()) out += parse(fields.toList())
                    fields.clear()
                    overflow = false
                } else {
                    if (fields.size < maxFields) fields += field.toString(Charsets.UTF_8.name()) else overflow = true
                    field.reset()
                }
            }
            return out
        }
    }
}
