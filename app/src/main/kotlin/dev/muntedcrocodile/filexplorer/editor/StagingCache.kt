// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import kotlin.coroutines.coroutineContext

/**
 * One coordinator per cache root. Only metadata operations hold the monitor. A generation
 * is reserved before copying and through chooser launch, including multi-file requests.
 * Android has no receiver-finished callback. Keep handed-off generations for one hour from launch,
 * including across process restarts. Already-open descriptors survive later unlinking.
 */
internal class StagingCache(
    private val root: File,
    private val quota: Long = 512L shl 20,
    private val maxFiles: Int = 1024,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Copy(val dir: File) {
        val ready = CompletableDeferred<File>()
        var users = 0
        var launchedAt: Long? = null
        var bytes = 0L
    }

    private val active = mutableMapOf<String, Copy>()
    private var retained: Long? = null

    inner class Batch {
        private val held = mutableListOf<String>()

        /** Run on IO. Cancellation while switching back to Main still leaves a releasable pin. */
        suspend fun stage(
            key: String?, name: String, expected: Long?,
            verify: (InputStream) -> Unit = {},
            open: () -> InputStream,
        ): File {
            val id = key ?: UUID.randomUUID().toString()
            val copy: Copy
            val leader: Boolean
            synchronized(this@StagingCache) {
                val current = active[id]
                leader = current == null
                copy = current ?: run {
                    sweep()
                    // Include retained generations from previous processes. Even
                    // an empty payload reserves a directory and a file inode.
                    if ((root.list()?.size ?: 0) >= maxFiles) throw full()
                    if (expected != null && (expected < 0 || expected > available())) throw full()
                    val dir = File(root, UUID.randomUUID().toString())
                    if (!dir.mkdirs()) throw IOException("Could not create staging directory")
                    Copy(dir).also { active[id] = it }
                }
                copy.users++
                held.add(id)
            }
            if (leader) {
                try {
                    copy.ready.complete(write(copy, name, expected, verify, open))
                } catch (e: Throwable) {
                    copy.ready.completeExceptionally(e)
                    throw e
                }
            }
            return copy.ready.await()
        }

        fun finish(handedOff: Boolean) = synchronized(this@StagingCache) {
            for (key in held) {
                val copy = active.getValue(key)
                if (handedOff) copy.launchedAt = now()
                if (--copy.users == 0) {
                    active.remove(key)
                    val launchedAt = copy.launchedAt
                    if (launchedAt != null) {
                        copy.dir.setLastModified(launchedAt)
                        retained = retained?.plus(copy.bytes)
                    } else {
                        copy.dir.deleteRecursively()
                        retained = null
                    }
                }
            }
            held.clear()
        }
    }

    private suspend fun write(
        copy: Copy, name: String, expected: Long?, verify: (InputStream) -> Unit, open: () -> InputStream,
    ): File {
        val target = File(copy.dir, safeName(name))
        val part = File.createTempFile("copy-", ".part", copy.dir)
        try {
            open().use { input ->
                verify(input)
                part.outputStream().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        // Read at most one probe byte beyond the disclosed size or quota.
                        val room = synchronized(this) {
                            minOf(available(), expected?.minus(copy.bytes) ?: Long.MAX_VALUE)
                        }
                        val count = input.read(buffer, 0, minOf(buffer.size.toLong(), room.coerceAtLeast(0) + 1).toInt())
                        if (count < 0) break
                        synchronized(this) {
                            if (expected != null && count > expected - copy.bytes) throw changed()
                            if (count > available()) throw full()
                            copy.bytes += count
                        }
                        output.write(buffer, 0, count)
                    }
                }
                verify(input)
            }
            if (expected != null && copy.bytes != expected) throw changed()
            coroutineContext.ensureActive()
            if (!part.renameTo(target)) throw IOException("Could not finish the local copy")
            return target
        } finally {
            part.delete()
        }
    }

    private fun available(): Long {
        if (retained == null) measureRetained()
        return quota - retained!! - active.values.sumOf { it.bytes }
    }

    private fun measureRetained() {
        val pinned = active.values.mapTo(hashSetOf()) { it.dir }
        retained = root.listFiles().orEmpty().filterNot { it in pinned }.sumOf { it.bytesOnDisk() }
    }

    @Synchronized fun size(): Long = root.bytesOnDisk()

    /** A clear never races a writer or a pending handoff. Expired/abandoned copies are
     * also swept at the next stage, without relying on an explicit Clear. */
    @Synchronized fun sweep(): Long {
        val pinned = active.values.mapTo(hashSetOf()) { it.dir }
        val cutoff = now() - GRACE_MS
        var freed = 0L
        root.listFiles().orEmpty().forEach { dir ->
            if (dir !in pinned && dir.lastModified() <= cutoff) {
                val bytes = dir.bytesOnDisk()
                if (dir.deleteRecursively()) freed += bytes
            }
        }
        measureRetained()
        return freed
    }

    private fun File.bytesOnDisk() = walkBottomUp().filter { it.isFile }.sumOf { it.length() }
    private fun full() = IOException("Not enough space in the staging cache. Try again after active shares expire.")
    private fun changed() = IOException("The file size changed during copying. Try again.")

    companion object {
        const val GRACE_MS = 60 * 60 * 1000L

        private const val MAX_NAME_BYTES = 255
        private const val MAX_EXTENSION_BYTES = 64

        /** File systems limit a name's UTF-8 bytes. Shorten the part before the extension, because
         * receiving apps read the file type from it. A very long "extension" is just part of the name. */
        private fun safeName(name: String): String {
            val safe = name.map { if (it == '/' || it.isISOControl()) '_' else it }.joinToString("")
            if (safe.isEmpty() || safe == "." || safe == "..") return "file"
            if (safe.toByteArray().size <= MAX_NAME_BYTES) return safe
            val dot = safe.lastIndexOf('.')
            val extension = if (dot > 0) safe.substring(dot) else ""
            val size = extension.toByteArray().size
            return if (size > MAX_EXTENSION_BYTES) safe.takeBytes(MAX_NAME_BYTES)
                else safe.removeSuffix(extension).takeBytes(MAX_NAME_BYTES - size) + extension
        }

        /** The longest start of this text within [limit] UTF-8 bytes. Never splits a code point. */
        private fun String.takeBytes(limit: Int): String {
            var bytes = 0
            var end = 0
            while (end < length) {
                val code = codePointAt(end)
                bytes += when { code < 0x80 -> 1; code < 0x800 -> 2; code < 0x10000 -> 3; else -> 4 }
                if (bytes > limit) break
                end += Character.charCount(code)
            }
            return substring(0, end)
        }
    }
}
