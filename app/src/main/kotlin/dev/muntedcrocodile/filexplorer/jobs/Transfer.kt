// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** Byte copy loop shared by jobs: honours pause/cancel and reports progress. */
object Transfer {
    const val BUFFER = 256 * 1024

    /**
     * Copies [input] to [output], calling [onBytes] with the running total. Returns bytes copied.
     * [digest] (optional) is updated with every byte written.
     */
    suspend fun copy(
        input: InputStream, output: OutputStream, ctx: JobContext,
        digest: MessageDigest? = null, onBytes: (Long) -> Unit = {},
    ): Long {
        val buf = ByteArray(BUFFER)
        var total = 0L
        var sinceCheck = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            output.write(buf, 0, n)
            digest?.update(buf, 0, n)
            total += n
            onBytes(total)
            sinceCheck += n
            if (sinceCheck >= 4 * 1024 * 1024) { sinceCheck = 0; ctx.checkpoint() }
        }
        output.flush()
        return total
    }

    /** Hashes a whole stream, honouring pause/cancel. */
    suspend fun hash(input: InputStream, algorithm: String, ctx: JobContext?, onBytes: (Long) -> Unit = {}): ByteArray {
        val md = MessageDigest.getInstance(algorithm)
        val buf = ByteArray(BUFFER)
        var total = 0L
        var sinceCheck = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
            total += n
            onBytes(total)
            sinceCheck += n
            if (ctx != null && sinceCheck >= 4 * 1024 * 1024) { sinceCheck = 0; ctx.checkpoint() }
        }
        return md.digest()
    }

    fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
