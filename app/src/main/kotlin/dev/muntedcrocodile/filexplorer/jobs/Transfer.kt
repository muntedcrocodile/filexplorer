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
    /** Or until the last write is this long ago, because a server can drop an upload that stands still. */
    private const val WRITE_NANOS = 200_000_000L

    /**
     * Copies [input] to [output], calling [onBytes] with the running total. Returns bytes copied.
     * [digest] (optional) is updated with every byte written.
     *
     * An archive can return as little as 512 bytes at a time, and on shared storage every write is a
     * separate call to the system. So small pieces are collected, see [WRITE_BYTES] and [WRITE_NANOS].
     * Nothing can be written while a read blocks. Bytes are only held back if they came within
     * [WRITE_NANOS] of the last write, so a source that stands still makes the output wait at most that
     * much longer than the source. From a slow source each piece is written at once.
     */
    suspend fun copy(
        input: InputStream, output: OutputStream, ctx: JobContext,
        digest: MessageDigest? = null, onBytes: (Long) -> Unit = {},
    ): Long {
        val buf = ByteArray(BUFFER)
        var held = 0
        var written = ctx.nanoTime()
        var total = 0L
        while (true) {
            ctx.checkpoint()
            val n = input.read(buf, held, buf.size - held)
            ctx.checkpoint()
            if (n > 0) {
                digest?.update(buf, held, n)
                held += n
                total += n
            }
            if (held > 0 && (n < 0 || held >= WRITE_BYTES || ctx.nanoTime() - written >= WRITE_NANOS)) {
                output.write(buf, 0, held)
                held = 0
                written = ctx.nanoTime()
            }
            if (n < 0) break
            onBytes(total)
        }
        output.flush()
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
