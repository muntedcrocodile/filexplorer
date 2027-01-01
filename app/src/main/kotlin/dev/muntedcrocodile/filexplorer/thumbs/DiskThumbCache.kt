// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import android.graphics.Bitmap
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32
import java.util.zip.CheckedOutputStream

/**
 * Capped LRU of encoded thumbnails in app-private cache storage:
 * `<root>/<sha256(scope)>/<sha256(key)>.<ext>`. No plaintext names or paths reach the disk.
 *
 * Recency is kept in memory during the session and mirrored to each file's modification time
 * (touched on every hit), which orders eviction after a restart. Writes go to a temp file that
 * is renamed into place, without an fsync: power loss can leave a renamed file short, or full
 * length with zeroed blocks, which still decodes to a picture with blank rows. So every file ends
 * in a checksum of its contents ([TRAILER_BYTES]). Files that fail it, that have none (written by
 * an older version) or that cannot be read or decoded are deleted and count as a miss.
 * Every method does blocking I/O; call off the main thread.
 */
class DiskThumbCache(
    private val root: File,
    val capBytes: Long,
    private val codec: ThumbCodec,
    private val now: () -> Long = System::currentTimeMillis,
    /** Allocation unit: the cap counts whole blocks, so small files cost what they take on disk. */
    private val blockBytes: Long = BLOCK_BYTES,
) {
    /** One indexed file: its counted size and the write that produced it. */
    private class Stored(val size: Long, val stamp: Long)

    /** Relative path ("scopeHash/keyHash.ext") -> file, in access order (eldest first). */
    private val index = LinkedHashMap<String, Stored>(256, 0.75f, true)
    private var total = 0L
    /** Bumped for every file indexed, so a reader can tell whether a path still holds the file it read. */
    private var stamps = 0L
    private var loaded = false
    private val tempCounter = AtomicLong()

    fun get(key: ThumbKey): Bitmap? {
        val path = keyPath(key) // hashed before taking the lock
        val (rel, ext, stamp) = synchronized(this) {
            ensureLoaded()
            codec.extensions.firstNotNullOfOrNull { ext ->
                val rel = "$path.$ext"
                index[rel]?.let { Triple(rel, ext, it.stamp) }
            }
        } ?: return null
        val file = File(root, rel)
        val bitmap = runCatching {
            val bytes = file.readBytes()
            val length = payloadLength(bytes)
            if (length > 0) codec.decode(bytes, length, ext) else null
        }.getOrNull()
        synchronized(this) {
            // The cache is this directory's only writer, so an unchanged stamp means the path
            // still holds the file that was read. A file replaced meanwhile is left alone.
            val current = index[rel]
            if (bitmap == null) {
                if (current?.stamp == stamp) drop(rel)
                return null
            }
            if (current == null) return null // cleared while decoding
            file.setLastModified(now())
        }
        return bitmap
    }

    /**
     * Encodes and stores [bitmap] for [key], then evicts least recently used files over the cap.
     * [stillValid] is checked under the cache lock just before the rename, so a concurrent clear
     * wins over an in-flight write. Returns true when the file was stored.
     */
    fun put(key: ThumbKey, bitmap: Bitmap, stillValid: () -> Boolean = { true }): Boolean {
        synchronized(this) { ensureLoaded() } // the first load deletes stray temp files
        val ext = codec.extensionFor(bitmap)
        val path = keyPath(key)
        val rel = "$path.$ext"
        val target = File(root, rel)
        val dir = target.parentFile ?: return false
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) return false
        val temp = File(dir, "${target.name}.tmp${tempCounter.incrementAndGet()}")
        try {
            val encoded = BufferedOutputStream(FileOutputStream(temp)).use { out ->
                val summed = CheckedOutputStream(out, CRC32())
                codec.encode(bitmap, ext, summed).also { out.write(trailer(summed.checksum.value)) }
            }
            val length = temp.length()
            val size = allocated(length)
            if (!encoded || length <= TRAILER_BYTES || size > capBytes) return false
            synchronized(this) {
                ensureLoaded()
                if (!stillValid()) return false
                codec.extensions.forEach { other -> drop("$path.$other") }
                if (!dir.isDirectory) return false // scope cleared while encoding
                if (!moveIntoPlace(temp, target)) return false
                target.setLastModified(now())
                index[rel] = Stored(size, ++stamps)
                total += size
                evict()
                return true
            }
        } catch (_: Exception) {
            return false
        } finally {
            temp.delete()
        }
    }

    /** Bytes the cache occupies on disk, counted in whole blocks. */
    @Synchronized fun usedBytes(): Long {
        ensureLoaded()
        return total
    }

    /** Deletes every cached thumbnail. */
    @Synchronized fun clearAll() {
        root.listFiles().orEmpty().forEach { it.deleteRecursively() }
        index.clear()
        total = 0
        loaded = true
    }

    /** Deletes the thumbnails of one scope (one remote connection, or local/document). Throws when files are left. */
    @Synchronized fun clearScope(scope: String) {
        ensureLoaded()
        clearDirectories(listOf(sha256(scope)))
    }

    /** As [clearScope] for every scope but [kept], including ones that nobody can name any more. */
    @Synchronized fun clearAllBut(kept: Set<String>) {
        ensureLoaded()
        val names = kept.map(::sha256)
        clearDirectories(root.list().orEmpty().filter { it !in names })
    }

    private fun clearDirectories(names: List<String>) {
        index.keys.filter { it.substringBefore('/') in names }.forEach { total -= index.remove(it)?.size ?: 0 }
        val dirs = names.map { File(root, it) }
        dirs.forEach { it.deleteRecursively() }
        if (dirs.any { it.exists() }) throw IOException("Thumbnail cache scope could not be deleted")
    }

    /** Relative paths in eviction order (least recently used first); for tests and diagnostics. */
    @Synchronized fun paths(): List<String> {
        ensureLoaded()
        return index.keys.toList()
    }

    private fun allocated(length: Long): Long = (length + blockBytes - 1) / blockBytes * blockBytes

    private fun drop(rel: String) {
        total -= index.remove(rel)?.size ?: 0
        File(root, rel).delete()
    }

    private fun evict() {
        val it = index.entries.iterator()
        while (total > capBytes && it.hasNext()) {
            val eldest = it.next()
            it.remove()
            total -= eldest.value.size
            File(root, eldest.key).delete()
        }
    }

    private fun moveIntoPlace(temp: File, target: File): Boolean = try {
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        true
    } catch (_: AtomicMoveNotSupportedException) {
        temp.renameTo(target)
    }

    /** Builds the index from disk once, oldest file first; deletes temp leftovers and strangers. */
    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        val found = ArrayList<Triple<String, Long, Long>>()
        root.listFiles().orEmpty().forEach { dir ->
            if (!dir.isDirectory || !HASH.matches(dir.name)) { dir.deleteRecursively(); return@forEach }
            dir.listFiles().orEmpty().forEach { file ->
                val ext = file.name.substringAfter('.', "")
                if (file.isFile && HASH.matches(file.name.substringBefore('.')) && ext in codec.extensions) {
                    found += Triple("${dir.name}/${file.name}", allocated(file.length()), file.lastModified())
                } else file.deleteRecursively()
            }
        }
        found.sortWith(compareBy<Triple<String, Long, Long>> { it.third }.thenBy { it.first })
        found.forEach { (rel, size, _) -> index[rel] = Stored(size, ++stamps); total += size }
        evict()
    }

    companion object {
        /** Total disk budget for thumbnails. */
        const val CAP_BYTES = 64L * 1024 * 1024

        /** Filesystem block size assumed for accounting (ext4/f2fs default). */
        const val BLOCK_BYTES = 4096L

        /** Each file is the encoded picture, then [MAGIC], then the picture's CRC-32 (big endian). */
        const val TRAILER_BYTES = 8

        /** "FXT1" */
        private const val MAGIC = 0x46585431

        private fun trailer(crc: Long): ByteArray =
            ByteBuffer.allocate(TRAILER_BYTES).putInt(MAGIC).putInt(crc.toInt()).array()

        /** Length of the encoded picture in [file], or -1 when the trailer is missing or does not match. */
        private fun payloadLength(file: ByteArray): Int {
            val length = file.size - TRAILER_BYTES
            if (length < 0) return -1
            val crc = CRC32().apply { update(file, 0, length) }.value
            val stored = file.copyOfRange(length, file.size)
            return if (stored.contentEquals(trailer(crc))) length else -1
        }

        private val HASH = Regex("[0-9a-f]{64}")

        fun relPath(key: ThumbKey, ext: String): String = "${keyPath(key)}.$ext"

        /** [relPath] without the extension: the costly part, shared by every extension of a key. */
        private fun keyPath(key: ThumbKey): String = "${sha256(key.scope)}/${sha256(cacheName(key))}"

        /** Unambiguous text form of every key field; only ever stored hashed. */
        fun cacheName(key: ThumbKey): String = buildString {
            fun field(value: String?) { if (value == null) append("-|") else append(value.length).append(':').append(value).append('|') }
            field(key.scope)
            field(key.identity)
            field(key.size?.toString())
            field(key.modified?.toString())
            field(key.version)
            field(key.px.toString())
        }

        fun sha256(text: String): String =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))
    }
}
