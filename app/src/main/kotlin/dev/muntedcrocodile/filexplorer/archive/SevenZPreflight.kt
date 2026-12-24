// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import org.apache.commons.compress.archivers.sevenz.decodeHeaderStream
import org.tukaani.xz.LZMA2InputStream
import org.tukaani.xz.LZMAInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/** Parse just the 7z StreamsInfo and FilesInfo counts before constructing SevenZFile.
 * The returned table indexes non-empty streams in file order, including solid substreams.
 */
internal class SevenZPreflight(private val budget: ArchiveBudget) {
    class Folder(val encrypted: Boolean) {
        var streams = 1
        var crc = false
    }

    private class Method(val id: ByteArray, val properties: ByteArray, var size: Long = 0)
    private lateinit var data: ByteBuffer
    private fun valid(ok: Boolean) {
        if (!ok) throw FsException(FsError.INVALID, "Invalid or unsupported 7z header layout")
    }
    private fun byte(): Int {
        valid(data.hasRemaining())
        return data.get().toInt() and 255
    }
    private fun bytes(n: Int): ByteArray {
        valid(n in 0..data.remaining())
        return ByteArray(n).also { data.get(it) }
    }
    private fun skip(n: Long) {
        valid(n in 0..data.remaining().toLong())
        data.position(data.position() + n.toInt())
    }

    // The first byte's leading ones give the number of little-endian low bytes.
    private fun number(): Long {
        val first = byte()
        var result = 0L
        for (i in 0..7) {
            val bit = 128 shr i
            if (first and bit == 0) return result or ((first and (bit - 1)).toLong() shl (8 * i))
            result = result or (byte().toLong() shl (8 * i))
        }
        valid(result >= 0)
        return result
    }

    private fun count(limit: Int = budget.maxEntries): Int {
        val n = number()
        budget.requireLimit(n <= limit && n <= 200_000, "7z number of items")
        return n.toInt()
    }

    private fun checksums(count: Int, folders: List<Folder>? = null) {
        val all = byte() != 0
        var mask = 0
        var defined = 0
        repeat(count) { i ->
            if (!all && i % 8 == 0) mask = byte()
            if (all || mask and (128 shr (i % 8)) != 0) {
                defined++
                folders?.get(i)?.crc = true
            }
        }
        skip(4L * defined)
    }

    private var packOffset = 0L
    private var packedLimit = 0L
    private var packSize = 0L
    private val headerMethods = ArrayList<Method>()
    private var encryptedHeader = false

    /** A chain holds all its decoders simultaneously. Account for each dictionary
     * before constructing either the encoded-header chain or a payload folder.
     */
    private fun memoryKiB(id: ByteArray, properties: ByteArray): Int = when {
        id.contentEquals(byteArrayOf(0x21)) -> {
            valid(properties.size == 1)
            val bits = properties[0].toInt() and 255
            budget.requireLimit(bits <= 36, "7z decoder memory")
            val dictionary = (2 or (bits and 1)) shl (bits / 2 + 11)
            LZMA2InputStream.getMemoryUsage(dictionary)
        }
        id.contentEquals(byteArrayOf(3, 1, 1)) -> {
            valid(properties.size == 5)
            val dictionary = ByteBuffer.wrap(properties).order(ByteOrder.LITTLE_ENDIAN).getInt(1)
            budget.requireLimit(dictionary in 0..MEMORY_KIB * 1024, "7z decoder memory")
            LZMAInputStream.getMemoryUsage(dictionary, properties[0])
        }
        id.contentEquals(byteArrayOf(4, 2, 2)) -> 6 * 1024 // BZip2, including the block and inverse transform
        else -> 256 // COPY, filters, deflate and AES have bounded working buffers
    }

    private fun streams(encoded: Boolean): List<Folder> {
        var tag = byte()
        if (tag == 0) return emptyList()
        valid(tag == 6) // PackInfo
        packOffset = number()
        val packs = count(if (encoded) 1 else budget.maxEntries)
        valid(byte() == 9)
        valid(packOffset <= packedLimit)
        var remaining = packedLimit - packOffset
        budget.metadata(8L * packs)
        val packedSizes = LongArray(packs) {
            number().also { valid(it <= remaining); remaining -= it }
        }
        if (encoded) {
            valid(packs == 1)
            packSize = packedSizes.single()
        }
        tag = byte()
        if (tag == 10) { checksums(packs); tag = byte() }
        valid(tag == 0 && byte() == 7 && byte() == 11) // UnpackInfo, Folder
        val n = count(if (encoded) 1 else budget.maxEntries)
        valid(n == packs && byte() == 0)
        budget.metadata(n * 256L)
        val methodCounts = IntArray(n)
        val folders = List(n) { index ->
            val methods = count(16)
            valid(methods > 0)
            budget.metadata(192L * methods)
            methodCounts[index] = methods
            var encrypted = false
            var memory = 0L
            repeat(methods) {
                val flags = byte()
                valid(flags and 0x80 == 0)
                val id = bytes(flags and 15)
                if (flags and 16 != 0) valid(number() == 1L && number() == 1L)
                val properties = if (flags and 32 != 0) bytes(count(65536)) else byteArrayOf()
                memory += memoryKiB(id, properties)
                budget.requireLimit(memory <= MEMORY_KIB, "7z decoder memory")
                if (id.contentEquals(byteArrayOf(6, -15, 7, 1))) {
                    // Commons initializes AES synchronously before a timed stream can intervene.
                    valid(properties.size >= 2)
                    val flagsAndPower = properties[0].toInt() and 255
                    val sizes = properties[1].toInt() and 255
                    val salt = ((flagsAndPower shr 7) and 1) + (sizes shr 4)
                    val iv = ((flagsAndPower shr 6) and 1) + (sizes and 15)
                    valid(properties.size == 2 + salt + iv)
                    val power = flagsAndPower and 63
                    // 63 is the format's direct-key mode with no iteration loop.
                    budget.requireLimit(power <= 20 || power == 63, "7z AES work factor")
                    encrypted = true
                }
                if (encoded) headerMethods.add(Method(id, properties))
            }
            repeat(methods - 1) { i ->
                val input = number()
                val output = number()
                if (encoded) valid(input == i + 1L && output == i.toLong())
            }
            Folder(encrypted)
        }
        valid(byte() == 12) // CodersUnpackSize
        var total = 0L
        for ((folder, methods) in methodCounts.withIndex()) repeat(methods) { i ->
            val size = number()
            budget.ratio(size, packedSizes[folder])
            if (encoded) {
                budget.header(size)
                headerMethods[i].size = size
            } else if (i == methods - 1) {
                budget.requireLimit(size <= budget.maxBytes - total, "7z expanded size")
                total += size
            }
        }
        tag = byte()
        if (tag == 10) { checksums(n, folders); tag = byte() }
        valid(tag == 0)
        tag = byte()
        var streams = n
        if (tag == 8) { // SubStreamsInfo
            tag = byte()
            if (tag == 13) {
                streams = 0
                for (folder in folders) {
                    folder.streams = count(budget.maxEntries - streams)
                    streams += folder.streams
                }
                tag = byte()
            }
            if (tag == 9) {
                for (folder in folders) repeat(maxOf(0, folder.streams - 1)) { number() }
                tag = byte()
            }
            if (tag == 10) {
                checksums(streams - folders.count { it.streams == 1 && it.crc })
                tag = byte()
            }
            valid(tag == 0)
            tag = byte()
        }
        valid(tag == 0)
        budget.metadata(8L * streams)
        return buildList { for (folder in folders) repeat(folder.streams) { add(folder) } }
    }

    private fun unpack(source: RandomAccessFile, password: CharArray?): ByteArray {
        val header = streams(true)
        valid(header.size == 1 && headerMethods.isNotEmpty())
        encryptedHeader = header.single().encrypted
        budget.header(packSize)
        valid(packOffset <= source.length() - 32 - packSize)
        source.seek(32 + packOffset)
        var input: InputStream = ByteArray(packSize.toInt()).also(source::readFully).inputStream()
        val key = password?.let { chars ->
            val buffer = ByteBuffer.allocate(chars.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            chars.forEach(buffer::putChar)
            buffer.array()
        }
        try {
            for (method in headerMethods) {
                input = decodeHeaderStream(input, method.id, method.properties, method.size, key, MEMORY_KIB)
            }
            val expected = headerMethods.last().size.toInt()
            return ByteArray(expected).also { java.io.DataInputStream(input).readFully(it) }
        } finally {
            key?.fill(0)
            input.close()
        }
    }

    fun inspect(file: File, password: CharArray?): List<Folder> = RandomAccessFile(file, "r").use { source ->
        valid(source.length() >= 32)
        val start = ByteArray(32).also(source::readFully)
        val header = ByteBuffer.wrap(start).order(ByteOrder.LITTLE_ENDIAN)
        valid(start.copyOfRange(0, 6).contentEquals(byteArrayOf(55, 122, -68, -81, 39, 28)))
        valid(start[6].toInt() == 0 && CRC32().apply { update(start, 12, 20) }.value.toInt() == header.getInt(8))
        val offset = header.getLong(12)
        val size = header.getLong(20)
        budget.header(size)
        valid(offset in 0..(source.length() - size - 32))
        packedLimit = offset
        source.seek(32 + offset)
        val next = ByteArray(size.toInt()).also(source::readFully)
        valid(CRC32().apply { update(next) }.value.toInt() == header.getInt(28))
        data = ByteBuffer.wrap(next)
        var tag = byte()
        if (tag == 23) {
            data = ByteBuffer.wrap(unpack(source, password))
            tag = byte()
            if (encryptedHeader && tag != 1) throw IOException("Cannot decrypt the 7z header")
        }
        valid(tag == 1)
        tag = byte()
        if (tag == 2) {
            while (byte() != 0) skip(number())
            tag = byte()
        }
        val folders = if (tag == 4) streams(false).also { tag = byte() } else emptyList()
        if (tag == 5) {
            val files = count()
            budget.metadata(files * 1024L)
            valid(folders.size <= files)
        } else valid(tag == 0 && folders.isEmpty())
        folders
    }

    companion object { const val MEMORY_KIB = 64 * 1024 }
}
