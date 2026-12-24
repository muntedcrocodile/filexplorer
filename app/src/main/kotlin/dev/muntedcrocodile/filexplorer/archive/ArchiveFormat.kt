// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.utils.InputStreamStatistics
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream

enum class ArchiveFormat(val label: String, val extension: String, val canCreate: Boolean) {
    ZIP("ZIP", ".zip", true),
    SEVEN_Z("7z", ".7z", false),
    TAR("TAR", ".tar", true),
    TAR_GZ("TAR.GZ", ".tar.gz", true),
    TAR_XZ("TAR.XZ", ".tar.xz", true),
    TAR_BZ2("TAR.BZ2", ".tar.bz2", false);

    val isTar get() = this == TAR || this == TAR_GZ || this == TAR_XZ || this == TAR_BZ2

    companion object {
        /** Formats offered when creating an archive. */
        val creatable = entries.filter { it.canCreate }

        private val suffixes = listOf(
            ".tar.gz" to TAR_GZ, ".tgz" to TAR_GZ, ".tar.xz" to TAR_XZ, ".txz" to TAR_XZ,
            ".tar.bz2" to TAR_BZ2, ".tbz2" to TAR_BZ2, ".tbz" to TAR_BZ2,
            ".tar" to TAR, ".zip" to ZIP, ".7z" to SEVEN_Z,
        )

        /** Format implied by the file name, or null. */
        fun byName(name: String): ArchiveFormat? {
            val lower = name.lowercase()
            return suffixes.firstOrNull { lower.endsWith(it.first) && lower.length > it.first.length }?.second
        }

        /** Name without its archive extension ("photos.tar.gz" -> "photos"). */
        fun baseName(name: String): String {
            val lower = name.lowercase()
            val suffix = suffixes.firstOrNull { lower.endsWith(it.first) && lower.length > it.first.length }?.first
            return if (suffix != null) name.substring(0, name.length - suffix.length) else name.substringBeforeLast('.', name).ifEmpty { name }
        }

        /** Memory ceiling for LZMA/XZ decoders, so a crafted header cannot exhaust the heap. */
        const val DECODER_MEMORY_KIB = 256 * 1024

        /**
         * Detects the format from the first bytes of [file], falling back to the name for
         * formats without a reliable signature. Throws UNSUPPORTED for anything else.
         */
        fun detect(file: File, name: String): ArchiveFormat = detect(file, name, ArchiveBudget())

        internal fun detect(file: File, name: String, budget: ArchiveBudget): ArchiveFormat {
            val head = ByteArray(512)
            val n = file.inputStream().use { readFully(it, head) }
            fun at(offset: Int, vararg bytes: Int) = n >= offset + bytes.size && bytes.indices.all { head[offset + it].toInt() and 0xff == bytes[it] }
            when {
                at(0, 0x50, 0x4b, 0x03, 0x04) || at(0, 0x50, 0x4b, 0x05, 0x06) || at(0, 0x50, 0x4b, 0x07, 0x08) -> return ZIP
                at(0, 0x37, 0x7a, 0xbc, 0xaf, 0x27, 0x1c) -> return SEVEN_Z
                at(0, 0x1f, 0x8b) -> return requireTar(file, TAR_GZ, name, budget)
                at(0, 0xfd, 0x37, 0x7a, 0x58, 0x5a, 0x00) -> return requireTar(file, TAR_XZ, name, budget)
                at(0, 0x42, 0x5a, 0x68) -> return requireTar(file, TAR_BZ2, name, budget)
                n == 512 && looksLikeTar(head) -> return TAR
            }
            // A PK signature can follow a self-extractor stub; trust the name only for ZIP.
            if (byName(name) == ZIP) return ZIP
            if (n == 0) throw FsException(FsError.UNSUPPORTED, "The file is empty")
            throw FsException(FsError.UNSUPPORTED, "Not a supported archive (ZIP, 7z, TAR, TAR.GZ, TAR.XZ)")
        }

        private fun requireTar(file: File, format: ArchiveFormat, name: String, budget: ArchiveBudget): ArchiveFormat {
            val head = ByteArray(512)
            val n = try {
                file.inputStream().use { raw ->
                    budget.decode { decompressor(format, raw, budget).use { readFully(it, head) } }
                }
            } catch (e: FsException) {
                throw e
            } catch (e: Exception) {
                throw FsException(FsError.IO, "The compressed data is damaged: ${e.message}", e)
            }
            if ((n == 512 && looksLikeTar(head)) || (n == 0 && byName(name) == format)) return format
            throw FsException(FsError.UNSUPPORTED, "This is a single compressed file, not an archive of files")
        }

        /** Wraps a raw container stream with the decompressor a TAR variant needs. */
        internal fun decompressor(format: ArchiveFormat, raw: InputStream, budget: ArchiveBudget): InputStream = when (format) {
            TAR -> raw
            TAR_GZ -> gzip(raw)
            TAR_XZ -> XZCompressorInputStream(budget.compressed(raw), true, DECODER_MEMORY_KIB)
            TAR_BZ2 -> BZip2CompressorInputStream(budget.compressed(raw), true)
            else -> throw IllegalArgumentException("Not a TAR variant")
        }

        /** GZIP names/comments are zero terminated. Bound the bytes the decoder can consume
         * without returning data, including its constructor and concatenated member headers.
         */
        private fun gzip(raw: InputStream): InputStream {
            val source = object : FilterInputStream(raw) {
                var consumed = 0
                private fun count(n: Int) {
                    if (n > 0) consumed += n
                    if (consumed > 1 shl 20) throw FsException(FsError.INVALID, "GZIP header or padding exceeds the limit")
                }
                override fun read(): Int = super.read().also { if (it >= 0) count(1) }
                override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also(::count)
            }
            val decoded = GzipCompressorInputStream(source.buffered(), true)
            return object : FilterInputStream(decoded), InputStreamStatistics by decoded {
                override fun read(): Int = super.read().also { source.consumed = 0 }
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    super.read(b, off, len).also { source.consumed = 0 }
            }
        }

        /** A TAR header has "ustar" at 257 or at least a valid header checksum. */
        fun looksLikeTar(h: ByteArray): Boolean {
            if (h.size < 512) return false
            if (h[257] == 'u'.code.toByte() && h[258] == 's'.code.toByte() && h[259] == 't'.code.toByte() &&
                h[260] == 'a'.code.toByte() && h[261] == 'r'.code.toByte()) return true
            val stored = String(h, 148, 8, Charsets.ISO_8859_1).trim { it <= ' ' || it == '\u0000' }
            val expected = stored.toLongOrNull(8) ?: return false
            var sum = 0L
            for (i in 0 until 512) sum += if (i in 148 until 156) 32 else (h[i].toInt() and 0xff)
            return sum == expected && h[0] != 0.toByte()
        }

        private fun readFully(input: InputStream, buf: ByteArray): Int {
            var off = 0
            while (off < buf.size) {
                val r = input.read(buf, off, buf.size - off)
                if (r < 0) break
                off += r
            }
            return off
        }
    }
}
