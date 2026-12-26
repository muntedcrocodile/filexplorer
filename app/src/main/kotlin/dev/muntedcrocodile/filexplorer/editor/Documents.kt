// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import android.content.Context
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.ReservedNames
import java.io.ByteArrayOutputStream
import java.io.InputStream

/** User-adjustable editor settings, stored in the `editor` shared preferences. */
object EditorSettings {
    const val PREFS = "editor"
    const val DEFAULT_EDIT_LIMIT: Long = 16L shl 20
    const val MIN_EDIT_LIMIT: Long = 64L shl 10
    const val MAX_EDIT_LIMIT: Long = 128L shl 20
    private const val KEY_EDIT_LIMIT = "edit_limit_bytes"
    private const val KEY_WRAP = "word_wrap"

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Text files up to this size open in the editor; larger ones open in the read-only viewer. */
    fun editLimit(context: Context): Long =
        prefs(context).getLong(KEY_EDIT_LIMIT, DEFAULT_EDIT_LIMIT).coerceIn(MIN_EDIT_LIMIT, MAX_EDIT_LIMIT)

    fun setEditLimit(context: Context, bytes: Long) =
        prefs(context).edit().putLong(KEY_EDIT_LIMIT, bytes.coerceIn(MIN_EDIT_LIMIT, MAX_EDIT_LIMIT)).apply()

    fun wordWrap(context: Context) = prefs(context).getBoolean(KEY_WRAP, false)
    fun setWordWrap(context: Context, on: Boolean) = prefs(context).edit().putBoolean(KEY_WRAP, on).apply()
}

/** What opening a file produced. */
sealed interface Opened {
    val location: Location

    /** Editable text that decodes (and re-encodes) exactly. */
    class Text(
        override val location: Location,
        val text: String,
        val encoding: TextEncoding,
        val newlines: NewlineInfo,
        val baseline: Baseline,
        /** Opened from a recovery draft independently of the file on disk. */
        val recovered: Boolean = false,
        val draftNewline: NewlineStyle? = null,
    ) : Opened

    /** Text that is not valid in the detected encoding; read-only until the user picks one. */
    class UnknownEncoding(
        override val location: Location,
        val bytes: ByteArray,
        val baseline: Baseline,
        val problem: String,
    ) : Opened

    /** Text above the edit limit: streamed, read-only. */
    class LargeText(override val location: Location, val size: Long?, val encoding: TextEncoding) : Opened

    /** Not text: read-only hex view. */
    class Binary(override val location: Location, val size: Long?) : Opened
}

sealed interface ExternalState {
    data object Unchanged : ExternalState
    data class Changed(val size: Long?, val modified: Long?) : ExternalState
    data object Missing : ExternalState
}

class SaveOutcome(val baseline: Baseline, val atomic: Boolean)

/** Blocking file access for the editor. Call from Dispatchers.IO. */
object Documents {
    const val SNIFF_BYTES = 8192
    private val budget = EditBudget()

    fun open(fs: FileSystem, location: Location, editLimit: Long): Opened {
        val entry = fs.stat(location)
        if (entry.isDirectory) throw FsException(FsError.IS_DIRECTORY, "${location.name} is a folder")
        val size = entry.size
        val limit = minOf(editLimit, budget.maxChars.toLong())
        if (size != null && size > limit) {
            val head = fs.openInput(location).use { readUpTo(it, SNIFF_BYTES.toLong()) }
            return if (TextCodec.isProbablyText(head)) Opened.LargeText(location, size, TextCodec.sniff(head)) else Opened.Binary(location, size)
        }
        val bytes = fs.openInput(location).use { readUpTo(it, limit + 1) }
        val head = bytes.copyOf(minOf(bytes.size, SNIFF_BYTES))
        if (!TextCodec.isProbablyText(head)) return Opened.Binary(location, size ?: bytes.size.toLong().takeIf { it <= limit })
        if (bytes.size > limit) return Opened.LargeText(location, size, TextCodec.sniff(head))
        val baseline = Baseline(bytes.size.toLong(), entry.modified, TextCodec.sha256(bytes), entry)
        return reinterpret(location, bytes, baseline, TextCodec.sniff(bytes))
    }

    /** Decodes bytes already read with an encoding the user chose. */
    fun reinterpret(location: Location, bytes: ByteArray, baseline: Baseline, encoding: TextEncoding): Opened =
        if (bytes.size > budget.maxChars) Opened.LargeText(location, bytes.size.toLong(), encoding)
        else when (val decoded = TextCodec.decode(bytes, encoding)) {
            is DecodeResult.Ok -> if (!budget.permits(decoded.text)) Opened.LargeText(location, bytes.size.toLong(), encoding)
                else Opened.Text(location, decoded.text, decoded.encoding, TextCodec.newlines(decoded.text), baseline)
            is DecodeResult.Invalid -> if (!budget.permits(TextCodec.decodeForDisplay(bytes, TextEncoding.UTF8)))
                Opened.LargeText(location, bytes.size.toLong(), encoding)
                else Opened.UnknownEncoding(location, bytes, baseline, decoded.message)
        }

    /** Re-reads the file and decodes it with [encoding]. */
    fun reopen(fs: FileSystem, location: Location, editLimit: Long, encoding: TextEncoding): Opened {
        val entry = fs.stat(location)
        val limit = minOf(editLimit, budget.maxChars.toLong())
        val bytes = fs.openInput(location).use { readUpTo(it, limit + 1) }
        if (bytes.size > limit) return Opened.LargeText(location, entry.size, encoding)
        return reinterpret(location, bytes, Baseline(bytes.size.toLong(), entry.modified, TextCodec.sha256(bytes), entry), encoding)
    }

    /** The file at the location changed beyond the bytes the editor may read to check it. */
    class BeyondCheckLimit(val size: Long?, val modified: Long?) :
        Exception("The file changed elsewhere and is too large to check")

    /** Stateful charsets such as ISO-2022-JP add escape sequences around a character. The widest
     * installed encoder declares nine bytes per character. The rest covers a byte-order mark. */
    internal val checkCap: Long get() = 10L * budget.maxChars + 16

    /** Capture the precise version a conflict prompt refers to. Coarse timestamps,
     * inode reuse and missing validators all require comparing the actual bytes.
     * [limit] budgets characters, so the version the editor opened or saved
     * ([expectedSize] bytes) stays checkable up to [checkCap]. A size mismatch is
     * hashed within that bound so the caller can offer the conflict prompt. */
    internal fun observe(
        fs: FileSystem, location: Location, expectedSize: Long? = null,
        limit: Long = budget.maxChars.toLong(), checkActive: () -> Unit = {},
    ): Baseline? {
        val entry = fs.statIfPresent(location) ?: return null
        if (entry.type != EntryType.FILE) throw FsException(FsError.UNSUPPORTED, "Only regular files can be replaced")
        val bound = maxOf(limit, expectedSize?.takeIf { it >= 0 } ?: 0L).coerceAtMost(checkCap)
        if (entry.size != null && entry.size > bound) throw BeyondCheckLimit(entry.size, entry.modified)
        val (size, hash) = fs.openInput(location).use { TextCodec.sha256(it, bound, checkActive) }
        if (size > bound) throw BeyondCheckLimit(entry.size, entry.modified)
        if (entry.size != null && size != entry.size || entry.version() != fs.statIfPresent(location)?.version()) {
            throw FsException(FsError.EXISTS, "File changed while checking it")
        }
        return Baseline(size, entry.modified, hash, entry)
    }

    internal fun sameVersion(expected: Baseline, current: Baseline): Boolean =
        current.size == expected.size && current.sha256 == expected.sha256 &&
            (expected.modified == null || current.modified == expected.modified) &&
            (expected.entry == null || expected.entry.version() == current.entry?.version())

    fun checkExternal(fs: FileSystem, location: Location, baseline: Baseline): ExternalState {
        val entry = fs.statIfPresent(location) ?: return ExternalState.Missing
        // A differing size is a change without re-reading.
        if (entry.size != null && entry.size != baseline.size) return ExternalState.Changed(entry.size, entry.modified)
        val observed = try {
            observe(fs, location, baseline.size)
        } catch (e: BeyondCheckLimit) {
            return ExternalState.Changed(e.size, e.modified)
        } catch (e: FsException) {
            if (e.error != FsError.UNSUPPORTED) throw e
            return ExternalState.Changed(entry.size, entry.modified)
        } ?: return ExternalState.Missing
        return if (sameVersion(baseline, observed)) ExternalState.Unchanged
        else ExternalState.Changed(observed.size, observed.modified)
    }

    /** Null approval means the user agreed to recreate a missing file, never overwrite it. */
    internal fun save(
        fs: FileSystem, location: Location, bytes: ByteArray, approved: Baseline?, journal: SaveJournal, draft: Draft,
    ): SaveOutcome = journal.exclusive(location) {
        if (journal.pending(location)) throw FsException(FsError.IO, "Reopen to reconcile the interrupted save")
        val parent = fs.parent(location) ?: throw FsException(FsError.UNSUPPORTED, "No writable parent")
        val caps = fs.capabilities(parent)
        if (!caps.publishNoReplace || approved != null && !caps.recoverableReplace) {
            throw FsException(FsError.UNSUPPORTED, "Cannot safely replace this file. Use Save as…")
        }
        val size = bytes.size.toLong()
        val hash = TextCodec.sha256(bytes)
        val persisted = try {
            require(draft.location == location)
            journal.drafts.requirePersisted(draft)
        } catch (e: DraftStore.Changed) {
            throw FsException(FsError.IO, e.message!!, e)
        } catch (e: Exception) {
            throw FsException(FsError.IO, "Cannot verify the recovery draft. The original is unchanged.", e)
        }
        val expected = approved?.entry
        if (approved != null && (expected == null || expected.location != location || expected.type != EntryType.FILE)) {
            throw FsException(FsError.UNSUPPORTED, "Cannot safely replace this entry")
        }
        if (!sameVersion(fs.statIfPresent(location), expected)) {
            throw FsException(FsError.EXISTS, "File changed before save")
        }
        // Publication refuses such a name too, but only after it has left a stage and a save record.
        ReservedNames.check(parent, location.name)
        val staged = fs.stage(parent, size, hash, expected?.mode) { it.write(bytes) }
        val backup = try {
            journal.begin(location, approved, staged, hash, size, persisted)
        } catch (e: Exception) {
            throw FsException(FsError.IO, "Could not persist the save record. The original is unchanged. Check ${staged.name}.", e)
        }
        val result = if (expected == null) {
            val saved = fs.publishNoReplace(staged.location, location.name)
            val entry = fs.stat(saved)
            if (saved != location || !fs.matches(entry, size, hash)) {
                throw FsException(FsError.IO, "Could not verify the saved file")
            }
            journal.recordCompletion(location)
            entry
        } else {
            if (!fs.matches(expected, approved.size, approved.sha256)) {
                throw FsException(FsError.EXISTS, "File changed during save")
            }
            lateinit var verified: Entry
            fs.replaceRecoverably(staged.location, expected, backup, expectedStage = staged,
                verifyOriginal = { _, open ->
                    if (open().use { TextCodec.sha256(it, approved.size) } != (approved.size to approved.sha256)) {
                        throw FsException(FsError.EXISTS, "Original changed before backup")
                    }
                },
                verifyPublished = { saved, open ->
                    if (saved != location || open().use { TextCodec.sha256(it, size) } != (size to hash)) {
                        throw FsException(FsError.IO, "Could not verify the saved file")
                    }
                },
                onCommitted = { published ->
                    journal.recordCompletion(location)
                    verified = published
                },
            )
            verified
        }
        journal.retireCompleted(fs, location)
        SaveOutcome(Baseline(size, result.modified, hash, result), atomic = false)
    }

    internal fun saveCopy(
        destination: FileSystem, parent: Location, name: String, bytes: ByteArray, drafts: DraftStore, recovery: Draft,
        sync: (java.io.File) -> Unit = ::syncRecoveryDirectory,
    ): Pair<Location, Baseline> {
        val hash = TextCodec.sha256(bytes)
        val size = bytes.size.toLong()
        val target = destination.publishCopy(parent, name, size, hash) { it.write(bytes) }
        val saved = observe(destination, target, size, size)
        if (saved == null || saved.sha256 != hash) throw FsException(FsError.IO, "Could not verify the new file")
        syncDestination(target, sync)
        drafts.retire(recovery.location, requireNotNull(recovery.generation))
        return target to saved
    }

    /** Reads at most [limit] bytes. */
    fun readUpTo(input: InputStream, limit: Long): ByteArray {
        val out = ByteArrayOutputStream(minOf(limit, 1L shl 20).toInt())
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (total < limit) {
            val r = input.read(buf, 0, minOf(buf.size.toLong(), limit - total).toInt())
            if (r < 0) break
            out.write(buf, 0, r)
            total += r
        }
        return out.toByteArray()
    }
}
