// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystems
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.sameValidator
import dev.muntedcrocodile.filexplorer.fs.validateName
import dev.muntedcrocodile.filexplorer.jobs.ConflictChoice
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.JobKind
import dev.muntedcrocodile.filexplorer.jobs.JobManager
import dev.muntedcrocodile.filexplorer.jobs.Transfer
import dev.muntedcrocodile.filexplorer.remote.signInGivenUp
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.attribute.FileTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.archivers.zip.Zip64Mode
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * Creates a ZIP, TAR, TAR.GZ or TAR.XZ archive from files and directories (recursively, links
 * stored as links, not followed). The archive is written under a temporary name in the destination
 * and renamed when complete; a cancelled or failed run removes the partial file. A restarted run
 * starts the archive again from the beginning.
 *
 * Links: TAR stores them natively; ZIP stores them the Info-ZIP way (Unix link mode, target as
 * content), including encrypted ZIP. Device, FIFO and socket files, links whose target cannot be
 * read and a second selected item with the same name are left out and reported as failed.
 * Times: TAR and plain ZIP keep exact seconds (ZIP via the extended-timestamp field); encrypted
 * ZIP (zip4j) only has the 2-second DOS time.
 */
object CreateJob : JobKind {
    override val kind = "archive.create"

    private const val CHOSEN_SKIP = "Already exists; not created"

    /** [passwordRef] (ZIP only) comes from [ArchivePasswords.remember]; the password is never stored. */
    fun spec(sources: List<Location>, destinationDir: Location, name: String, format: ArchiveFormat, passwordRef: String?): JSONObject {
        require(format.canCreate) { "Cannot create ${format.label}" }
        require(passwordRef == null || format == ArchiveFormat.ZIP) { "Only ZIP archives can be encrypted" }
        return JSONObject()
            .put("sources", JSONArray().apply { sources.forEach { put(it.toJson()) } })
            .put("destination", destinationDir.toJson()).put("name", name).put("format", format.name)
            .apply { if (passwordRef != null) put("passwordRef", passwordRef) }
    }

    /** [tabId] is the tab the sources were chosen in. */
    suspend fun submit(spec: JSONObject, tabId: String? = null): String = ArchiveAccess.start(tabId, sources(spec), spec) { id ->
        JobManager.submit(kind, "Create archive ${spec.getString("name")}", spec, id)
    }

    private fun sources(spec: JSONObject) = spec.getJSONArray("sources").let { a ->
        (0 until a.length()).map { Location.fromJson(a.getJSONObject(it)) }
    }

    private class Item(val location: Location, val path: String, val entry: Entry)

    override suspend fun run(spec: JSONObject, ctx: JobContext) = remoteArchiveJob(ctx) { createOrRecover(spec, ctx) }

    private suspend fun createOrRecover(spec: JSONObject, ctx: JobContext) {
        val ref = spec.optString("passwordRef").takeIf { it.isNotEmpty() }
        val dest = ArchiveDestination(Location.fromJson(spec.getJSONObject("destination")), ctx)
        val publication = ArchivePublication(dest, ctx)
        val receipt = ctx.state.optJSONObject("output")
        if (receipt != null) {
            val entry = dest.existing("", receipt.getString("name"))
            if (entry == null || !publication.proves(receipt, entry)) conflict("Cannot verify the previously created archive")
            correctEarlierSkips(ctx)
            finish(entry, ctx, publication)
            return
        }
        publication.recover()?.let {
            correctEarlierSkips(ctx)
            finish(it, ctx, publication)
            return
        }
        (ref?.let { ArchivePasswords.byRef(it) }).usePassword { password ->
            if (ref != null && password == null) throw FsException(
                FsError.AUTH, "Archive password expired or the app restarted. Create the archive again.",
            )
            ArchiveAccess.reading(spec, ctx, sources(spec)) { create(spec, ctx, password, dest, publication) }
        }
    }

    override fun onEnded(id: String) = ArchiveAccess.release(id)

    override fun onTerminal(spec: JSONObject) {
        spec.optString("passwordRef").takeIf { it.isNotEmpty() }?.let(ArchivePasswords::forgetRef)
    }

    /** Version 0.2.0 recorded what it left out of a finished archive as skipped. A job it started can resume here. */
    private fun correctEarlierSkips(ctx: JobContext) {
        val results = ctx.previousResults.toList()
        for (result in results) {
            if (result.outcome != ItemOutcome.SKIPPED || result.message == CHOSEN_SKIP) continue
            val corrected = result.copy(outcome = ItemOutcome.FAILED)
            if (corrected !in results) ctx.result(corrected)
        }
    }

    private fun finish(entry: Entry, ctx: JobContext, publication: ArchivePublication) {
        val result = ItemResult(entry.location.display, ItemOutcome.DONE, ctx.state.getString("summary"))
        if (result !in ctx.previousResults) ctx.result(result)
        ctx.state.put("output", publication.receipt(entry)).remove("pending")
        ctx.saveState()
    }

    private suspend fun create(
        spec: JSONObject, ctx: JobContext, password: CharArray?, dest: ArchiveDestination, publication: ArchivePublication,
    ) {
        val format = ArchiveFormat.valueOf(spec.getString("format"))
        if (password != null && format != ArchiveFormat.ZIP) throw FsException(FsError.UNSUPPORTED, "Only ZIP archives can be encrypted")
        var name = spec.getString("name")
        validateName(name)
        val destDir = dest.directory("")
        val fs = dest.fs

        val sources = sources(spec)
        ArchiveAccess.unlock(ctx, sources)
        val reportedBefore = ctx.previousResults.toHashSet()
        fun report(path: String, outcome: ItemOutcome, reason: String) {
            val result = ItemResult(path, outcome, reason)
            if (result !in reportedBefore) ctx.result(result)
        }

        // 1. Collect everything first so progress has a total and the new file is never included.
        val items = ArrayList<Item>()
        val topNames = HashSet<String>()
        for (src in sources) {
            ctx.checkpoint()
            val e = FileSystems.of(src).stat(src)
            if (!topNames.add(e.name)) { report(e.name, ItemOutcome.FAILED, "Another selected item has the same name"); continue }
            collect(src, e.name, e, items, ctx, ::report)
        }
        val totalBytes = items.sumOf { if (it.entry.type == EntryType.FILE) it.entry.size ?: 0 else 0 }

        // 2. Name clash with the final archive.
        var replace: Entry? = null
        dest.existing("", name)?.let { existing ->
            val decision = ctx.resolveConflict(existing, name, null)
            when (decision.choice) {
                ConflictChoice.SKIP -> { report(name, ItemOutcome.SKIPPED, CHOSEN_SKIP); return }
                ConflictChoice.KEEP_BOTH -> name = DestinationOps.freeName(fs, destDir, name)
                ConflictChoice.REPLACE -> {
                    if (existing.isDirectory) throw FsException(FsError.IS_DIRECTORY, "A directory named $name exists")
                    replace = existing
                }
                ConflictChoice.CANCEL -> throw CancellationException("Cancelled at conflict")
            }
        }

        var done = 0L
        var count = 0
        var stored = 0
        val leftOut = HashSet<Item>()
        val watch = PauseWatch(ctx)
        suspend fun write(retry: Boolean) = publication.file("", name, replace, 0) { raw ->
            done = 0L
            count = 0
            stored = 0
            val buffered = raw.buffered(Transfer.BUFFER)
            val writer = Writer.open(format, buffered, password)
            for (item in items) {
                watch.checkpoint()
                ctx.progress(done, totalBytes, count, items.size, item.path)
                val e = item.entry
                var problem: String? = null
                if (item !in leftOut && e.type != EntryType.DIRECTORY) {
                    problem = writer.refusal(item.path)?.also { leftOut.add(item) }
                }
                // What the first attempt reported as left out stays out.
                if (item !in leftOut) when (e.type) {
                    EntryType.DIRECTORY -> { writer.directory(item.path, e); stored++ }
                    EntryType.SYMLINK -> {
                        val target = e.linkTarget
                        if (target == null) {
                            leftOut.add(item)
                            problem = "The link target could not be read"
                        } else {
                            if (retry) requireUnchanged(item)
                            writer.symlink(item.path, e, target)
                            stored++
                        }
                    }
                    EntryType.FILE -> {
                        if (retry) requireUnchanged(item)
                        val input = try {
                            FileSystems.of(item.location).openInput(item.location)
                        } catch (x: FsException) {
                            // The first attempt may have stored it. Don't finish an archive that lost it.
                            if (retry || x.signInGivenUp()) throw x
                            leftOut.add(item)
                            problem = x.userMessage; null
                        }
                        val before = watch.pauses
                        input?.use { writer.file(item.path, e, it, watch) { n -> ctx.progress(done + n, totalBytes, count, items.size, item.path) } }
                            ?.let { done += it; stored++ }
                        // Otherwise the file could be part old and part new.
                        if (input != null && watch.pauses > before) requireUnchanged(item)
                    }
                    else -> Unit // collect() has already left out and reported special files.
                }
                count++
                ctx.progress(done, totalBytes, count, items.size, item.path)
                problem?.let { report(item.path, ItemOutcome.FAILED, it) }
            }
            writer.finish()
            buffered.flush()
            val again = ArchiveBudget.canOpen(format, items.asSequence().filter { it !in leftOut }.map { it.path })
            ctx.state.put("summary", "$stored items, " + formatBytes(done) + " before compression" +
                if (again) "" else ". This app may be unable to open it again, because it has very many items or long paths. Other apps can.")
        }
        val final = retryAfterPause(watch, publication, ::write)
        ctx.progress(done, totalBytes, count, items.size, null)
        finish(final, ctx, publication)
    }

    /**
     * Runs [write] again when a stream breaks after a pause. Each further attempt needs another pause,
     * and the partial file of the last one must be gone.
     */
    private suspend fun retryAfterPause(
        watch: PauseWatch, publication: ArchivePublication, write: suspend (retry: Boolean) -> Entry,
    ): Entry {
        var retry = false
        while (true) {
            val before = watch.pauses
            try {
                return write(retry)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!watch.explains(e, before) || publication.pending != null || publication.stageMayAppear) throw e
            }
            watch.checkpoint()
            retry = true
        }
    }

    /** Compares only what both looks report, because a folder's listing can say less than a look at one file. */
    private fun requireUnchanged(item: Item) {
        fun <T> same(a: T?, b: T?) = a == null || b == null || a == b
        val then = item.entry
        val now = try {
            FileSystems.of(item.location).stat(item.location)
        } catch (e: FsException) {
            if (e.error != FsError.NOT_FOUND) throw e
            null
        }
        if (now == null || now.type != then.type || !same(then.size, now.size) || !same(then.modified, now.modified) ||
            !same(then.inode, now.inode) || !same(then.device, now.device) || !same(then.linkTarget, now.linkTarget) ||
            (then.etag != null && now.etag != null && !sameValidator(then, now))) {
            throw FsException(FsError.INVALID,
                "${item.path} was changed or removed while the job was paused. No archive was created. Start again.")
        }
    }

    private suspend fun collect(
        loc: Location, path: String, e: Entry, out: MutableList<Item>, ctx: JobContext,
        report: (String, ItemOutcome, String) -> Unit,
    ) {
        when (e.type) {
            EntryType.FILE, EntryType.SYMLINK -> out.add(Item(loc, path, e))
            EntryType.DIRECTORY -> {
                out.add(Item(loc, path, e))
                val fs = FileSystems.of(loc)
                val listing = fs.list(loc)
                if (!listing.complete) report(path, ItemOutcome.FAILED, listing.note ?: "Some entries could not be read")
                for (child in listing.entries.sortedBy { it.name }) {
                    ctx.checkpoint()
                    collect(child.location, "$path/${child.name}", child, out, ctx, report)
                }
            }
            else -> report(path, ItemOutcome.FAILED, "Special files (devices, FIFOs, sockets) are not stored")
        }
    }

    /** Format-specific archive writing. */
    private abstract class Writer {
        /** Why a file or link cannot be stored under this name, or null. Asked before any of it is read or written. */
        open fun refusal(path: String): String? = null
        abstract fun directory(path: String, e: Entry)
        abstract fun symlink(path: String, e: Entry, target: String)
        /** Writes the file; returns bytes stored. */
        abstract suspend fun file(path: String, e: Entry, input: InputStream, ctx: JobContext, onBytes: (Long) -> Unit): Long
        abstract fun finish()

        /** Neither ZIP library notices when a source ends early or runs past its [size]. */
        protected suspend fun copyChecked(
            input: InputStream, out: OutputStream, size: Long?, ctx: JobContext, onBytes: (Long) -> Unit, path: String,
        ): Long {
            val n = Transfer.copy(input, out, ctx) {
                if (size != null && it > size) throw FsException(FsError.IO, "$path grew while it was being archived")
                onBytes(it)
            }
            if (size != null && n < size) throw FsException(FsError.IO, "$path became shorter while it was being archived")
            return n
        }

        companion object {
            fun open(format: ArchiveFormat, out: OutputStream, password: CharArray?): Writer = when {
                format == ArchiveFormat.ZIP && password != null -> EncryptedZipWriter(out, password)
                format == ArchiveFormat.ZIP -> ZipWriter(out)
                format.isTar -> TarWriter(format, out)
                else -> throw FsException(FsError.UNSUPPORTED, "Cannot create ${format.label} archives")
            }

            fun fileMode(e: Entry) = e.mode?.and(0xfff) ?: 0x1a4 // 0644
            fun dirMode(e: Entry) = e.mode?.and(0xfff) ?: 0x1ed // 0755
        }
    }

    private class ZipWriter(out: OutputStream) : Writer() {
        private val zip = ZipArchiveOutputStream(out).apply { setUseZip64(Zip64Mode.AsNeeded) }

        /** A new entry has DOS rules for its name until it has a Unix mode, so the name is set again after that. */
        private class NamedEntry(name: String, unixMode: Int) : ZipArchiveEntry(name) {
            init { setUnixMode(unixMode); setName(name) }
        }

        private fun entry(name: String, e: Entry, unixMode: Int) = NamedEntry(name, unixMode).apply {
            e.modified?.let { setLastModifiedTime(FileTime.fromMillis(it)) }
        }

        override fun directory(path: String, e: Entry) {
            zip.putArchiveEntry(entry("$path/", e, 0x4000 or dirMode(e)))
            zip.closeArchiveEntry()
        }

        override fun symlink(path: String, e: Entry, target: String) {
            val bytes = target.toByteArray(Charsets.UTF_8)
            zip.putArchiveEntry(entry(path, e, 0xA000 or 0x1ff).apply { size = bytes.size.toLong() })
            zip.write(bytes)
            zip.closeArchiveEntry()
        }

        override suspend fun file(path: String, e: Entry, input: InputStream, ctx: JobContext, onBytes: (Long) -> Unit): Long {
            zip.putArchiveEntry(entry(path, e, 0x8000 or fileMode(e)).apply { e.size?.let { size = it } })
            val n = copyChecked(input, zip, e.size, ctx, onBytes, path)
            zip.closeArchiveEntry()
            return n
        }

        override fun finish() = zip.finish()
    }

    /** AES-256 ZIP through zip4j. Names stay readable; contents are encrypted. */
    private class EncryptedZipWriter(out: OutputStream, password: CharArray) : Writer() {
        private val zip = net.lingala.zip4j.io.outputstream.ZipOutputStream(out, password)

        private fun params(name: String, e: Entry, encrypt: Boolean) = ZipParameters().apply {
            fileNameInZip = name
            compressionMethod = CompressionMethod.DEFLATE
            isEncryptFiles = encrypt
            if (encrypt) { encryptionMethod = EncryptionMethod.AES; aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256 }
            lastModifiedFileTime = e.modified ?: System.currentTimeMillis()
        }

        /** Records the Unix mode (and so the file type) the Info-ZIP way in the central directory. */
        private fun unix(header: net.lingala.zip4j.model.FileHeader?, unixMode: Int, dir: Boolean) {
            header ?: return
            val attrs = (unixMode shl 16) or (if (dir) 0x10 else 0)
            header.externalFileAttributes = byteArrayOf(attrs.toByte(), (attrs shr 8).toByte(), (attrs shr 16).toByte(), (attrs shr 24).toByte())
            header.versionMadeBy = (3 shl 8) or 51 // Unix, spec 5.1 (AES)
        }

        /** zip4j takes such a name for a folder. */
        override fun refusal(path: String) =
            if (path.endsWith('\\')) "A ZIP archive with a password cannot hold a file or link whose name ends with a backslash" else null

        override fun directory(path: String, e: Entry) {
            zip.putNextEntry(params("$path/", e, encrypt = false))
            unix(zip.closeEntry(), 0x4000 or dirMode(e), dir = true)
        }

        override fun symlink(path: String, e: Entry, target: String) {
            zip.putNextEntry(params(path, e, encrypt = true))
            zip.write(target.toByteArray(Charsets.UTF_8))
            unix(requireEncrypted(zip.closeEntry(), path), 0xA000 or 0x1ff, dir = false)
        }

        override suspend fun file(path: String, e: Entry, input: InputStream, ctx: JobContext, onBytes: (Long) -> Unit): Long {
            zip.putNextEntry(params(path, e, encrypt = true))
            val n = copyChecked(input, zip, e.size, ctx, onBytes, path)
            unix(requireEncrypted(zip.closeEntry(), path), 0x8000 or fileMode(e), dir = false)
            return n
        }

        override fun finish() = zip.close()
    }

    /** Ends the job, so that no archive is published, unless the entry just written is encrypted. */
    internal fun requireEncrypted(header: net.lingala.zip4j.model.FileHeader?, path: String): net.lingala.zip4j.model.FileHeader {
        if (header == null || !header.isEncrypted || header.encryptionMethod != EncryptionMethod.AES) {
            throw FsException(FsError.IO, "$path could not be encrypted. No archive was created.")
        }
        return header
    }

    private class TarWriter(format: ArchiveFormat, out: OutputStream) : Writer() {
        private val compressed: OutputStream = when (format) {
            ArchiveFormat.TAR -> out
            ArchiveFormat.TAR_GZ -> GzipCompressorOutputStream(out)
            ArchiveFormat.TAR_XZ -> XZCompressorOutputStream(out, 6)
            else -> throw FsException(FsError.UNSUPPORTED, "Cannot create ${format.label} archives")
        }
        private val tar = TarArchiveOutputStream(compressed).apply {
            setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
            setAddPaxHeadersForNonAsciiNames(true)
        }

        private fun TarArchiveEntry.owner(e: Entry) = apply {
            e.modified?.let { setModTime(FileTime.fromMillis(it)) }
            e.uid?.let { setUserId(it.toLong()) }
            e.gid?.let { setGroupId(it.toLong()) }
            e.owner?.let { userName = it }
            e.group?.let { groupName = it }
        }

        override fun directory(path: String, e: Entry) {
            tar.putArchiveEntry(TarArchiveEntry("$path/").owner(e).apply { mode = 0x4000 or dirMode(e) })
            tar.closeArchiveEntry()
        }

        override fun symlink(path: String, e: Entry, target: String) {
            tar.putArchiveEntry(TarArchiveEntry(path, TarConstants.LF_SYMLINK).owner(e).apply { linkName = target; mode = 0xA000 or 0x1ff })
            tar.closeArchiveEntry()
        }

        override suspend fun file(path: String, e: Entry, input: InputStream, ctx: JobContext, onBytes: (Long) -> Unit): Long {
            // TAR headers carry the size up front; sources that do not report one are buffered first.
            var spool: File? = null
            var source = input
            var size = e.size
            try {
                if (size == null) {
                    spool = ArchiveStaging.spool(input) { ctx.checkpoint() }
                    size = spool.length()
                    source = spool.inputStream()
                }
                tar.putArchiveEntry(TarArchiveEntry(path).owner(e).apply { this.size = size; mode = 0x8000 or fileMode(e) })
                val n = source.use { copyExactly(it, size, ctx, onBytes, path) }
                tar.closeArchiveEntry()
                return n
            } finally {
                spool?.let(ArchiveStaging::discard)
            }
        }

        private suspend fun copyExactly(input: InputStream, size: Long, ctx: JobContext, onBytes: (Long) -> Unit, path: String): Long {
            val buf = ByteArray(Transfer.BUFFER)
            var total = 0L
            var sinceCheck = 0L
            while (total < size) {
                // Pause waits for 4 MB, because a server can drop an upload that stands still. Cancel doesn't.
                currentCoroutineContext().ensureActive()
                val n = input.read(buf, 0, minOf(buf.size.toLong(), size - total).toInt())
                if (n < 0) throw FsException(FsError.IO, "$path became shorter while it was being archived")
                tar.write(buf, 0, n)
                total += n
                onBytes(total)
                sinceCheck += n
                if (sinceCheck >= 4L shl 20) { sinceCheck = 0; ctx.checkpoint() }
            }
            if (input.read() >= 0) throw FsException(FsError.IO, "$path grew while it was being archived")
            return total
        }

        override fun finish() {
            tar.finish()
            if (compressed is GzipCompressorOutputStream) compressed.finish()
            if (compressed is XZCompressorOutputStream) compressed.finish()
        }
    }
}
