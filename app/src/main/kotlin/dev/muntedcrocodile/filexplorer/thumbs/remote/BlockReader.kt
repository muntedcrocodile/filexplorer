// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import android.media.MediaDataSource

/**
 * Random access over a [CappedReader] with a small LRU block cache, for decoders that seek
 * (MediaMetadataRetriever). Never throws from [readAt]: the first error is kept in [failure]
 * and reads return -1, so the caller can rethrow it after the decoder gives up.
 */
class BlockReader(
    private val reader: CappedReader,
    /** File size as the server reported it (the policy guarantees it is known and capped). */
    val size: Long,
    private val blockSize: Int = CappedReader.CHUNK,
    private val maxBlocks: Int = 16,
) {
    private val blocks = object : LinkedHashMap<Long, ByteArray>(maxBlocks, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?) = this.size > maxBlocks
    }

    /** First read error (budget, over-sending server, I/O or cancellation), if any. */
    @Volatile var failure: Throwable? = null
        private set

    @Synchronized
    fun readAt(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
        if (failure != null) return -1
        if (position < 0 || offset < 0 || length < 0 || offset + length > buffer.size) return -1
        if (length == 0) return 0
        if (position >= size) return -1
        return try {
            val want = minOf(length.toLong(), size - position).toInt()
            var written = 0
            var pos = position
            while (written < want) {
                val index = pos / blockSize
                val block = block(index)
                val inBlock = (pos - index * blockSize).toInt()
                if (inBlock >= block.size) break
                val n = minOf(block.size - inBlock, want - written)
                System.arraycopy(block, inBlock, buffer, offset + written, n)
                written += n
                pos += n
            }
            if (written == 0) -1 else written
        } catch (e: Throwable) {
            failure = e
            -1
        }
    }

    private fun block(index: Long): ByteArray =
        blocks[index] ?: reader.read(index * blockSize, blockSize).also { blocks[index] = it }

    /** Rethrows [failure], if any. */
    fun rethrow() {
        failure?.let { throw it }
    }
}

/** Platform adapter so MediaMetadataRetriever reads through [BlockReader]. */
class CappedMediaDataSource(private val blocks: BlockReader) : MediaDataSource() {
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
        blocks.readAt(position, buffer, offset, size)

    override fun getSize(): Long = blocks.size

    override fun close() = Unit
}
