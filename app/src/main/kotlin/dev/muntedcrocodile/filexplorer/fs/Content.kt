// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

import dev.muntedcrocodile.filexplorer.jobs.SignOfLife
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

/** What was read from a file, to compare a copy with its source. */
internal data class Content(val size: Long, val sha256: ByteBuffer)

/**
 * Reads [input] to its end and passes each block to [write]. [check] runs around every read, because
 * that can block for long. The caller closes both sides.
 */
internal fun readContent(
    input: InputStream, check: () -> Unit = {}, write: (ByteArray, Int, Int) -> Unit = { _, _, _ -> },
): Content {
    val source = SignOfLife.reading(input)
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(256 * 1024)
    var size = 0L
    while (true) {
        check()
        val n = source.read(buffer)
        check()
        if (n < 0) return Content(size, ByteBuffer.wrap(digest.digest()))
        digest.update(buffer, 0, n)
        write(buffer, 0, n)
        size += n
    }
}
