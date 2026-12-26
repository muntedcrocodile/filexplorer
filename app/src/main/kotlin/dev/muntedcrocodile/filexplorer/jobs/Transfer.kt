// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** Byte copy loop shared by jobs: honours pause/cancel and reports progress. */
object Transfer {
    const val BUFFER = 256 * 1024
    /** Smaller pieces are collected up to this size before they are written. */
    private const val WRITE_BYTES = 64 * 1024

    /**
     * Copies [input] to [output], calling [onBytes] with the running total. Returns bytes copied.
     * [digest] (optional) is updated with every byte written.
     *
     * An archive can return as little as 512 bytes at a time, and on shared storage every write is a
     * separate call to the system.
     */
    suspend fun copy(
        input: InputStream, output: OutputStream, ctx: JobContext,
        digest: MessageDigest? = null, onBytes: (Long) -> Unit = {},
    ): Long {
        val out = output.buffered(WRITE_BYTES)
        val buf = ByteArray(BUFFER)
        var total = 0L
        while (true) {
            ctx.checkpoint()
            val n = input.read(buf)
            ctx.checkpoint()
            if (n < 0) break
            out.write(buf, 0, n)
            digest?.update(buf, 0, n)
            total += n
            onBytes(total)
        }
        // Not in a finally: the file is complete only if this last write succeeds too.
        out.flush()
        return total
    }

    /** Hashes a whole stream, honouring pause/cancel. */
    suspend fun hash(input: InputStream, algorithm: String, ctx: JobContext?, onBytes: (Long) -> Unit = {}): ByteArray {
        val md = MessageDigest.getInstance(algorithm)
        val buf = ByteArray(BUFFER)
        var total = 0L
        while (true) {
            ctx?.checkpoint()
            val n = input.read(buf)
            ctx?.checkpoint()
            if (n < 0) break
            md.update(buf, 0, n)
            total += n
            onBytes(total)
        }
        return md.digest()
    }

    fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
