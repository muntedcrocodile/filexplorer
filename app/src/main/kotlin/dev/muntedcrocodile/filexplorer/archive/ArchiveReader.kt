// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import java.io.Closeable
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import org.apache.commons.compress.MemoryLimitException
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarUtils
import org.apache.commons.compress.archivers.zip.UnsupportedZipFeatureException
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.utils.InputStreamStatistics

/** One member as stored in the archive, before path normalization. */
internal data class RawMember(
    /** Position in archive order; used to reopen exactly this member even when names repeat. */
    val ordinal: Int,
    val rawName: String,
    val type: EntryType,
    val size: Long?,
    val modified: Long?,
    val mode: Int? = null,
    val uid: Int? = null,
    val gid: Int? = null,
    val owner: String? = null,
    val group: String? = null,
    /** Symbolic link target, or for [hardLink] the archive path of the linked member. */
    val linkTarget: String? = null,
    val hardLink: Boolean = false,
    val encrypted: Boolean = false,
    /** Original ZIP spelling, preserved one byte per character for alias detection. */
    val encodedName: String? = null,
)

internal class MemberList(val members: List<RawMember>, val truncated: Boolean)

/**
 * Format-specific access to one archive file. Readers are short-lived: open, use, close.
 * Errors are thrown as [FsException]; password problems carry a [PasswordNeeded] cause.
 */
internal abstract class ArchiveReader(
    protected val file: File,
    val format: ArchiveFormat,
    protected val container: Location,
    protected val password: CharArray?,
) : Closeable {
    /** Members in archive order (metadata only), at most [limit]. */
    abstract fun members(limit: Int): MemberList

    /**
     * Visits members in archive order. The stream passed to [visitor] reads the current member and
     * is valid only during that call. Sequential formats (TAR.GZ, TAR.XZ, solid 7z) are read in one pass.
     */
    abstract suspend fun forEach(visitor: suspend (RawMember, () -> InputStream) -> Unit)

    /** Opens one member's content. The stream is valid while this reader is open. */
    abstract fun open(member: RawMember): InputStream

    /** Counts [members] as kept, one by one. */
    protected fun Sequence<RawMember>.kept(budget: ArchiveBudget): List<RawMember> = onEach(budget::member).toList()

    protected fun tooLarge(e: MemoryLimitException) =
        FsException(FsError.UNSUPPORTED, "${container.name} needs more memory to decompress than this app allows", e)

    companion object {
        /** Bytes read as a link target; longer "links" are treated as unreadable. */
        const val MAX_LINK_TARGET = 4096

        fun open(file: File, format: ArchiveFormat, container: Location, password: CharArray?,
                 budget: ArchiveBudget = ArchiveBudget()): ArchiveReader = when (format) {
            ArchiveFormat.ZIP -> ZipReader(file, container, password, budget)
            ArchiveFormat.SEVEN_Z -> SevenZReader(file, container, password, budget)
            else -> TarStreamReader(file, format, container, password, budget)
        }

        fun typeFromUnixMode(mode: Int): EntryType? = when (mode and 0xF000) {
            0x4000 -> EntryType.DIRECTORY
            0xA000 -> EntryType.SYMLINK
            0x8000 -> EntryType.FILE
            0x1000 -> EntryType.FIFO
            0xC000 -> EntryType.SOCKET
            0x2000 -> EntryType.CHAR_DEVICE
            0x6000 -> EntryType.BLOCK_DEVICE
            0 -> null
            else -> EntryType.OTHER
        }

        fun readSmall(input: InputStream, max: Int): String? {
            val bytes = input.readNBytes(max + 1)
            return if (bytes.size > max) null else String(bytes, Charsets.UTF_8)
        }

        fun damaged(container: Location, e: Throwable) =
            FsException(FsError.IO, "${container.name} could not be read: ${e.message ?: e.javaClass.simpleName}", e)
    }
}

/** An InputStream that maps read errors and closes extra resources with the stream. */
internal class GuardedStream(
    input: InputStream,
    private val mapError: (IOException) -> Throwable,
    private val onClose: () -> Unit = {},
) : FilterInputStream(input) {
    private var closed = false
    override fun read(): Int = try { super.read() } catch (e: IOException) { throw mapError(e) }
    override fun read(b: ByteArray, off: Int, len: Int): Int = try { super.read(b, off, len) } catch (e: IOException) { throw mapError(e) }
    override fun skip(n: Long): Long = try { super.skip(n) } catch (e: IOException) { throw mapError(e) }
    override fun close() {
        if (closed) return
        closed = true
        try { super.close() } finally { onClose() }
    }
}

/** Libraries that are given an open file leave it open when they refuse it. */
private inline fun <C : Closeable, T> C.closedOnFailure(block: (C) -> T): T =
    try { block(this) } catch (e: Throwable) { close(); throw e }

// --- ZIP --------------------------------------------------------------------

private class ZipReader(file: File, container: Location, password: CharArray?, private val budget: ArchiveBudget) :
    ArchiveReader(file, ArchiveFormat.ZIP, container, password) {
    private val before = budget.metadata
    private val zip: ZipFile = try {
        budget.beforeOpen()
        budget.decode { budget.zip(file) }
        budget.beforeOpen()
        @Suppress("DEPRECATION")
        // A one-to-one byte mapping for unflagged names, before applying CP437 below.
        budget.decode { budget.channel(file).closedOnFailure { ZipFile(it, file.name, "ISO-8859-1", true) } }
    } catch (e: IOException) {
        throw damaged(container, e)
    }
    private val entries: List<ZipArchiveEntry> = try {
        zip.entriesInPhysicalOrder.asSequence().onEach {
            budget.path(it.name)
            budget.declare(it.size, it.compressedSize)
        }.toList()
    } catch (e: Throwable) {
        zip.close()
        throw e
    }
    private var tables = budget.metadata - before
    private var zip4j: net.lingala.zip4j.model.ZipModel? = null
    private var headers: Map<Long, net.lingala.zip4j.model.FileHeader>? = null

    /** The ZIP default is CP437. It is not one of Android's guaranteed charsets. Commons
     * handles UTF-8 flags and validated Unicode path extra fields before this fallback.
     */
    private fun name(e: ZipArchiveEntry): String {
        if (e.nameSource != ZipArchiveEntry.NameSource.NAME || e.generalPurposeBit.usesUTF8ForNames()) return e.name
        val upper = "ÇüéâäàåçêëèïîìÄÅÉæÆôöòûùÿÖÜ¢£¥₧ƒáíóúñÑªº¿⌐¬½¼¡«»░▒▓│┤╡╢╖╕╣║╗╝╜╛┐" +
            "└┴┬├─┼╞╟╚╔╩╦╠═╬╧╨╤╥╙╘╒╓╫╪┘┌█▄▌▐▀αßΓπΣσµτΦΘΩδ∞φε∩≡±≥≤⌠⌡÷≈°∙·√ⁿ²■\u00a0"
        return buildString { for (c in e.name) append(if (c.code < 128) c else upper[c.code - 128]) }
    }

    private fun encrypted(e: ZipArchiveEntry) = e.generalPurposeBit.usesEncryption()

    private fun convert(i: Int, e: ZipArchiveEntry): RawMember {
        val unixMode = if (e.platform == ZipArchiveEntry.PLATFORM_UNIX) e.unixMode.takeIf { it != 0 } else null
        val type = when {
            e.isDirectory -> EntryType.DIRECTORY
            unixMode != null -> typeFromUnixMode(unixMode) ?: EntryType.FILE
            else -> EntryType.FILE
        }
        val target = if (type == EntryType.SYMLINK && e.size in 0..MAX_LINK_TARGET.toLong()) {
            if (encrypted(e) && password == null) null else open(e).use { readSmall(it, MAX_LINK_TARGET) }
        } else null
        val modified = runCatching { e.lastModifiedTime?.toMillis() }.getOrNull() ?: e.time.takeIf { it > 0 }
        // Mirror ZipArchiveEntry.setName so each decoded component is paired with
        // its own original bytes, even for DOS archives with backslash separators.
        val name = name(e)
        // Most names are the same in both spellings. Keep one string for them.
        val wire = String(e.rawName, Charsets.ISO_8859_1).let { if (it == name) name else it }
        return RawMember(
            ordinal = i, rawName = name, type = type,
            encodedName = if (e.platform == ZipArchiveEntry.PLATFORM_FAT && '/' !in wire) wire.replace('\\', '/') else wire,
            size = if (type == EntryType.DIRECTORY) null else e.size.takeIf { it >= 0 },
            modified = modified, mode = unixMode?.and(0xfff), linkTarget = target, encrypted = encrypted(e),
        )
    }

    override fun members(limit: Int): MemberList =
        MemberList(entries.asSequence().take(limit).mapIndexed { i, e -> convert(i, e) }.kept(budget), entries.size > limit)

    override suspend fun forEach(visitor: suspend (RawMember, () -> InputStream) -> Unit) {
        entries.forEachIndexed { i, e -> visitor(convert(i, e)) { open(e) } }
    }

    override fun open(member: RawMember): InputStream {
        val e = entries.getOrNull(member.ordinal)?.takeIf { name(it) == member.rawName }
            ?: throw FsException(FsError.NOT_FOUND, "${member.rawName} is no longer in ${container.name}")
        return open(e)
    }

    private fun open(e: ZipArchiveEntry): InputStream {
        val input = if (encrypted(e)) openEncrypted(e) else openPlain(e)
        return budget.stream(input, { e.compressedSize }, e.size)
    }

    private fun openPlain(e: ZipArchiveEntry): InputStream {
        return try {
            val raw = GuardedStream(budget.decode { zip.getInputStream(e) }, { damaged(container, it) })
            object : FilterInputStream(raw) {
                private val crc = java.util.zip.CRC32()
                private var bytes = 0L
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val n = super.read(b, off, len)
                    if (n > 0) {
                        crc.update(b, off, n)
                        bytes += n
                    } else if (n < 0 && (bytes != e.size || crc.value != e.crc)) {
                        throw FsException(FsError.IO, "ZIP size or CRC mismatch for " + e.name)
                    }
                    return n
                }
            }
        } catch (x: UnsupportedZipFeatureException) {
            throw FsException(FsError.UNSUPPORTED, "${e.name} uses a ZIP feature that is not supported (${x.feature ?: x.message})", x)
        } catch (x: IOException) {
            throw damaged(container, x)
        }
    }

    private fun openEncrypted(e: ZipArchiveEntry): InputStream {
        val pw = password ?: throw ArchiveErrors.needPassword(container, wrong = false)
        budget.beforeOpen()
        try {
            // ZipFile.getInputStream retains closed decoders. Keep only one directory
            // and let each caller own the lifetime of its entry stream.
            val z = zip4j ?: budget.decode {
                budget.randomAccess(file).use { input ->
                    val config = net.lingala.zip4j.model.Zip4jConfig(null, 4096, true)
                    net.lingala.zip4j.headers.HeaderReader().readAllHeaders(input, config).apply { zipFile = file }
                }
            }.also { zip4j = it }
            val byOffset = headers ?: budget.decode { z.centralDirectory.fileHeaders.associateBy { it.offsetLocalHeader } }.also {
                budget.requireLimit(it.size == entries.size, "distinct ZIP member offsets")
                headers = it
            }
            val header = byOffset[e.localHeaderOffset]
                ?: throw FsException(FsError.NOT_FOUND, "${e.name} could not be found for decryption")
            budget.requireLimit(header.compressedSize == e.compressedSize && header.uncompressedSize == e.size,
                "matching encrypted ZIP member sizes")
            budget.beforeOpen()
            val raw = budget.decode { net.lingala.zip4j.util.UnzipUtil.createZipInputStream(z, header, pw) }
            return GuardedStream(raw, { mapZip4j(it) })
        } catch (x: IOException) {
            throw mapZip4j(x)
        }
    }

    private fun mapZip4j(x: IOException): Throwable {
        val z = x as? net.lingala.zip4j.exception.ZipException
        val text = x.message.orEmpty().lowercase()
        return when {
            z?.type == net.lingala.zip4j.exception.ZipException.Type.WRONG_PASSWORD ||
                z?.type == net.lingala.zip4j.exception.ZipException.Type.CHECKSUM_MISMATCH ||
                "password" in text || "verification failed" in text -> ArchiveErrors.needPassword(container, wrong = true)
            z?.type == net.lingala.zip4j.exception.ZipException.Type.UNSUPPORTED_ENCRYPTION ->
                FsException(FsError.UNSUPPORTED, "This ZIP uses an encryption method that is not supported", x)
            else -> damaged(container, x)
        }
    }

    override fun close() {
        budget.release(tables)
        tables = 0
        zip.close()
    }
}

// --- 7z ---------------------------------------------------------------------

private class SevenZReader(file: File, container: Location, password: CharArray?, private val budget: ArchiveBudget) :
    ArchiveReader(file, ArchiveFormat.SEVEN_Z, container, password) {
    private val before = budget.metadata
    private val folders: List<SevenZPreflight.Folder>
    private val sz: SevenZFile = try {
        budget.beforeOpen()
        folders = budget.decode { SevenZPreflight(budget).inspect(file, password) }
        budget.beforeOpen()
        budget.decode {
            budget.channel(file).closedOnFailure {
                SevenZFile.builder().setSeekableByteChannel(it).setDefaultName(file.name)
                    .setMaxMemoryLimitKiB(SevenZPreflight.MEMORY_KIB)
                    .apply { if (password != null) setPassword(password) }.get()
            }
        }
    } catch (e: PasswordRequiredException) {
        throw ArchiveErrors.needPassword(container, wrong = false)
    } catch (e: MemoryLimitException) {
        throw tooLarge(e)
    } catch (e: IOException) {
        // With a password, unreadable (encrypted) headers almost always mean the password is wrong.
        if (password != null) throw ArchiveErrors.needPassword(container, wrong = true)
        throw damaged(container, e)
    }
    private val entries: List<SevenZArchiveEntry> = try {
        var total = 0L
        sz.entries.asSequence().onEach {
            budget.entry()
            budget.path(it.name.orEmpty())
            budget.metadata(ArchiveBudget.text(it.name))
            budget.declare(it.size)
            total += it.size
            budget.ratio(total, file.length())
        }.toList()
    } catch (e: Throwable) {
        sz.close()
        throw e
    }

    private var tables = budget.releaseHeaders().let { budget.metadata - before }
    private val folderByEntry = run {
        var stream = 0
        entries.map { if (it.hasStream()) folders.getOrNull(stream++) else null }
    }
    private var cursor = -1
    private val discard = ByteArray(64 * 1024)

    private fun next(): InputStream {
        val i = ++cursor
        val encrypted = folderByEntry[i]?.encrypted == true
        val e = try { budget.decode { sz.nextEntry } } catch (x: IOException) { throw mapRead(x, encrypted) }
            ?: throw FsException(FsError.IO, "Incomplete 7z stream")
        val stream = object : InputStream() {
            override fun read(): Int = sz.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = sz.read(b, off, len)
        }
        return budget.stream(GuardedStream(stream, { mapRead(it, encrypted) }), memberSize = e.size)
    }

    private fun drain(input: InputStream) {
        while (input.read(discard) >= 0) { }
    }

    private fun convert(i: Int, e: SevenZArchiveEntry, readLink: Boolean): RawMember {
        // p7zip stores POSIX mode bits in the high 16 bits with the 0x8000 extension flag.
        val attrs = if (e.hasWindowsAttributes) e.windowsAttributes else 0
        val unixMode = if (attrs and 0x8000 != 0) (attrs ushr 16).takeIf { it != 0 } else null
        val type = when {
            e.isDirectory -> EntryType.DIRECTORY
            unixMode != null -> typeFromUnixMode(unixMode) ?: EntryType.FILE
            else -> EntryType.FILE
        }
        val enc = folderByEntry[i]?.encrypted == true
        val target = if (readLink && type == EntryType.SYMLINK && e.size in 0..MAX_LINK_TARGET.toLong() && (!enc || password != null)) {
            try {
                openAt(i).use { readSmall(it, MAX_LINK_TARGET) }
            } catch (x: IOException) { throw mapRead(x, enc) }
        } else null
        return RawMember(
            ordinal = i, rawName = e.name, type = type,
            size = if (type == EntryType.DIRECTORY) null else e.size,
            modified = if (e.hasLastModifiedDate) e.lastModifiedTime.toMillis() else null,
            mode = unixMode?.and(0xfff), linkTarget = target, encrypted = enc,
        )
    }

    override fun members(limit: Int): MemberList = MemberList(
        entries.asSequence().take(limit).withIndex().filter { !it.value.isAntiItem }.map { convert(it.index, it.value, readLink = true) }.kept(budget),
        entries.size > limit,
    )

    override suspend fun forEach(visitor: suspend (RawMember, () -> InputStream) -> Unit) {
        for ((i, e) in entries.withIndex()) {
            val counted = next()
            if (!e.isAntiItem) {
                val member = convert(i, e, readLink = false)
                val linked = if (member.type == EntryType.SYMLINK && e.size in 0..MAX_LINK_TARGET.toLong() &&
                    (!member.encrypted || password != null)) {
                    member.copy(linkTarget = readSmall(counted, MAX_LINK_TARGET))
                } else member
                visitor(linked) { counted }
            }
            // Never let Commons silently drain a skipped solid member on the next read.
            if (e.hasStream() && (folderByEntry[i]?.encrypted != true || password != null)) drain(counted)
        }
    }

    private fun openAt(index: Int): InputStream {
        val target = folderByEntry[index]
        if (cursor >= index) throw FsException(FsError.INVALID, "Reopen the archive for an earlier member")
        while (cursor < index - 1) {
            val preceding = next()
            if (target != null && folderByEntry[cursor] === target) drain(preceding)
        }
        return next()
    }

    override fun open(member: RawMember): InputStream {
        if (entries.getOrNull(member.ordinal)?.name != member.rawName) {
            throw FsException(FsError.NOT_FOUND, "Member no longer in archive")
        }
        return openAt(member.ordinal)
    }

    private fun mapRead(x: IOException, encrypted: Boolean): Throwable = when {
        x is PasswordRequiredException -> ArchiveErrors.needPassword(container, wrong = false)
        x is MemoryLimitException -> tooLarge(x)
        encrypted && password != null -> ArchiveErrors.needPassword(container, wrong = true)
        else -> damaged(container, x)
    }

    override fun close() {
        budget.release(tables)
        tables = 0
        sz.close()
    }
}

// --- TAR --------------------------------------------------------------------

private fun tarMember(i: Int, e: TarArchiveEntry): RawMember {
    val type = when {
        e.isDirectory -> EntryType.DIRECTORY
        e.isSymbolicLink -> EntryType.SYMLINK
        e.isLink -> EntryType.FILE
        e.isCharacterDevice -> EntryType.CHAR_DEVICE
        e.isBlockDevice -> EntryType.BLOCK_DEVICE
        e.isFIFO -> EntryType.FIFO
        e.isFile -> EntryType.FILE
        else -> EntryType.OTHER
    }
    return RawMember(
        ordinal = i, rawName = e.name, type = type,
        size = when {
            type == EntryType.DIRECTORY || e.isLink -> null
            e.isSparse -> e.realSize
            else -> e.size
        },
        modified = runCatching { e.lastModifiedTime?.toMillis() }.getOrNull() ?: e.modTime?.time,
        mode = e.mode and 0xfff,
        uid = e.longUserId.toInt(), gid = e.longGroupId.toInt(),
        owner = e.userName?.takeIf { it.isNotEmpty() }, group = e.groupName?.takeIf { it.isNotEmpty() },
        linkTarget = if (e.isSymbolicLink || e.isLink) e.linkName else null,
        hardLink = e.isLink,
    )
}

private fun skippableTarEntry(e: TarArchiveEntry) = e.isGlobalPaxHeader || e.isPaxHeader || e.isGNULongNameEntry || e.isGNULongLinkEntry

/** All TAR variants use the same bounded streaming header parser. */
private class TarStreamReader(file: File, format: ArchiveFormat, container: Location, password: CharArray?, private val budget: ArchiveBudget) :
    ArchiveReader(file, format, container, password) {
    private val opened = ArrayList<Closeable>()

    private fun stream(): TarArchiveInputStream {
        budget.beforeOpen()
        val raw = file.inputStream()
        return try {
            val decoded = budget.decode { ArchiveFormat.decompressor(format, raw, budget) }
            val stats = decoded as? InputStreamStatistics
            val counted = budget.stream(decoded, stats?.let { { it.compressedCount } })
            val headers = object : FilterInputStream(counted) {
                var remaining = Long.MAX_VALUE
                private fun charge(n: Long) {
                    if (n > 0) remaining -= n
                    budget.requireLimit(remaining >= 0, "TAR header expansion")
                }
                override fun read(): Int = super.read().also { if (it >= 0) charge(1) }
                override fun read(b: ByteArray, off: Int, len: Int) =
                    super.read(b, off, len).also { charge(it.toLong()) }
                override fun skip(n: Long) = super.skip(minOf(n, remaining.coerceAtMost(1L shl 20) + 1)).also(::charge)
            }
            val peek = PushbackInputStream(headers, 65536)
            object : TarArchiveInputStream(peek) {
                private var extensions = 0
                private var depth = 0
                override fun getNextEntry(): TarArchiveEntry? {
                    // Drain the previous payload separately. PAX sparse maps are consumed
                    // inside nextEntry before the parsed member is visible to the caller.
                    if (depth == 0) {
                        if (currentEntry != null) while (skip(64 * 1024L) > 0) { }
                        headers.remaining = 1L shl 20
                    }
                    depth++
                    return try {
                        budget.decode { super.getNextEntry() }.also {
                            if (it?.isSparse == true) throw FsException(FsError.UNSUPPORTED, "PAX sparse TAR files are not supported")
                        }
                    } finally {
                        if (--depth == 0) headers.remaining = Long.MAX_VALUE
                    }
                }
                override fun readRecord(): ByteArray? {
                    val record = super.readRecord() ?: return null
                    if (isEOFRecord(record)) return record
                    budget.requireLimit(record[156].toInt().toChar() != 'S', "GNU sparse header")
                    // Commons consumes PAX and GNU extensions recursively before returning an entry.
                    if (record[156].toInt().toChar() in "xgXKL") {
                        budget.requireLimit(++extensions <= 16, "TAR extension depth")
                        val size = TarUtils.parseOctalOrBinary(record, 124, 12)
                        budget.requireLimit(size in 0..65536, "TAR extension size")
                        // Only global records outlive the next entry, one object for each small field.
                        if (record[156].toInt().toChar() == 'g') budget.metadata(512 + 24 * size)
                        if (record[156].toInt().toChar() in "xgXL") {
                            // Commons strips leading slashes from extension names and may
                            // parse a sparse map before it returns the corresponding member.
                            val payload = peek.readNBytes(size.toInt())
                            if (payload.size != size.toInt()) malformedPax()
                            if (record[156].toInt().toChar() == 'L') {
                                checkExtensionPath(String(payload, Charsets.UTF_8).trimEnd('\u0000'))
                            } else validatePax(payload)
                            peek.unread(payload)
                        }
                    } else {
                        extensions = 0
                        budget.entry()
                    }
                    return record
                }
            }.also { opened.add(it) }
        } catch (e: FsException) {
            raw.close(); throw e
        } catch (e: MemoryLimitException) {
            raw.close(); throw tooLarge(e)
        } catch (e: IOException) {
            raw.close(); throw damaged(container, e)
        }
    }

    private fun validate(e: TarArchiveEntry) {
        budget.path(e.name)
        budget.path(e.linkName.orEmpty())
        budget.declare(if (e.isSparse) e.realSize else e.size)
    }

    private fun malformedPax(): Nothing = throw FsException(FsError.INVALID, "Malformed PAX record in TAR archive")

    private fun checkExtensionPath(path: String) {
        if (path.startsWith('/')) throw FsException(FsError.INVALID, "Absolute TAR extension path")
    }

    private fun validatePax(payload: ByteArray) {
        val text = String(payload, Charsets.ISO_8859_1) // PAX lengths are in bytes.
        var start = 0
        while (start < text.length) {
            val space = text.indexOf(' ', start)
            if (space <= start) malformedPax()
            val digits = text.substring(start, space)
            if (digits.any { it !in '0'..'9' }) malformedPax()
            val length = digits.toIntOrNull() ?: malformedPax()
            if (length > text.length - start || length < space - start + 4) malformedPax()
            val end = start + length
            if (text[end - 1] != '\n') malformedPax()
            val field = text.substring(space + 1, end - 1)
            val equals = field.indexOf('=')
            if (equals <= 0 || field.take(equals).any { it == '\n' || it == '\u0000' }) malformedPax()
            if (field.startsWith("path=")) checkExtensionPath(field.substring(5))
            if (field.startsWith("GNU.sparse.") || field.startsWith("SCHILY.realsize=") ||
                field.startsWith("SCHILY.filetype=sparse")) {
                throw FsException(FsError.UNSUPPORTED, "PAX sparse TAR files are not supported")
            }
            start += length
        }
    }

    private inline fun walk(tar: TarArchiveInputStream, action: (Int, TarArchiveEntry) -> Boolean) {
        var i = 0
        while (true) {
            val e = try { tar.nextEntry } catch (x: MemoryLimitException) { throw tooLarge(x) } catch (x: IOException) { throw damaged(container, x) } ?: break
            if (skippableTarEntry(e)) continue
            validate(e)
            if (!action(i++, e)) break
        }
    }

    override fun members(limit: Int): MemberList {
        val list = ArrayList<RawMember>()
        var truncated = false
        stream().use { tar ->
            walk(tar) { i, e ->
                if (i >= limit) { truncated = true; false } else { list.add(tarMember(i, e).also(budget::member)); true }
            }
        }
        return MemberList(list, truncated)
    }

    override suspend fun forEach(visitor: suspend (RawMember, () -> InputStream) -> Unit) {
        stream().use { tar ->
            var i = 0
            while (true) {
                val e = try { tar.nextEntry } catch (x: MemoryLimitException) { throw tooLarge(x) } catch (x: IOException) { throw damaged(container, x) } ?: break
                if (skippableTarEntry(e)) continue
                validate(e)
                visitor(tarMember(i++, e)) { GuardedStream(NonClosing(tar), { damaged(container, it) }) }
            }
        }
    }

    override fun open(member: RawMember): InputStream {
        val tar = stream()
        var found = false
        try {
            walk(tar) { i, e ->
                if (i == member.ordinal && e.name == member.rawName) { found = true; false } else i < member.ordinal
            }
        } catch (e: Throwable) {
            tar.close(); throw e
        }
        if (!found) { tar.close(); throw FsException(FsError.NOT_FOUND, "${member.rawName} is no longer in ${container.name}") }
        return GuardedStream(tar, { damaged(container, it) })
    }

    override fun close() { opened.forEach { runCatching { it.close() } } }
}

/** Shields a shared archive stream from being closed by a member consumer. */
private class NonClosing(input: InputStream) : FilterInputStream(input) {
    override fun close() {}
}
