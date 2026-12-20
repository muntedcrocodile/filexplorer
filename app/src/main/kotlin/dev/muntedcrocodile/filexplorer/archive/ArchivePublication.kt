// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import android.system.Os
import android.system.OsConstants
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.LocalFileSystem
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.Remote
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.UUID

/** One in-flight sibling per job. A sealed intent and its exact name survive the move until
 * the caller checkpoints the output receipt together with its ordinal or creation result.
 */
internal class ArchivePublication(private val dest: ArchiveDestination, private val ctx: JobContext) {
    private val fs = dest.fs
    private val state = ctx.state
    val pending get() = state.optJSONObject("pending")

    private fun begin(parent: String, name: String, approved: Entry?, ordinal: Int): JSONObject {
        check(pending == null)
        val caps = fs.capabilities(dest.directory(parent))
        if (!caps.publishNoReplace || (approved != null && !caps.recoverableReplace)) {
            throw FsException(FsError.UNSUPPORTED, "Safe publication unavailable. Choose Keep both or another destination.")
        }
        val intent = JSONObject().put("parent", parent).put("name", name).put("ordinal", ordinal)
            .put("temp", ".fxpart-" + UUID.randomUUID()).put("approved", approved?.receipt())
        if (approved != null) intent.put("backup", ".fx-backup-" + UUID.randomUUID())
        state.put("pending", intent)
        ctx.saveState()
        return intent
    }

    private fun own(intent: JSONObject, entry: Entry) {
        if (entry.name != intent.getString("temp") || entry.type != EntryType.FILE) conflict("Unexpected archive staging entry")
        intent.put("owner", entry.receipt())
        ctx.saveState()
    }

    suspend fun file(
        parent: String, name: String, approved: Entry?, ordinal: Int,
        modified: Long? = null, mode: Int? = null,
        write: suspend (OutputStream) -> Unit,
    ): Entry {
        val intent = begin(parent, name, approved, ordinal)
        val temp = intent.getString("temp")
        val dir = dest.directory(parent)
        var length = 0L
        val counted: suspend (OutputStream) -> Unit = { output ->
            write(object : java.io.FilterOutputStream(output) {
                override fun write(b: Int) { out.write(b); length++ }
                override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); length += len }
            })
        }
        try {
            if (dir is Location.Remote && Remote.pool.connection(dir.connectionId).protocol == Protocol.WEBDAV) {
                // PUT creates this fresh name conditionally. There is no pre-created document.
                val job = currentCoroutineContext().job
                val tag = dest.mutate(parent) { checked ->
                    fs.writeWithReceipt(fs.child(checked, temp)) { out -> runBlocking(job) { counted(out) } }
                }
                val stage = dest.existing(parent, temp) ?: conflict("Missing staged upload")
                if (tag == null || tag != stage.etag || tag.startsWith("W/")) conflict("Cannot verify staged upload " + temp)
                own(intent, stage)
            } else {
                val created = dest.mutate(parent) { fs.createFile(it, temp) }
                val stage = dest.existing(parent, temp) ?: conflict("Missing staging file")
                if (created is Location.Document && created != stage.location) conflict("Provider changed the staging document")
                own(intent, stage)
                val current = dest.existing(parent, temp) ?: conflict("Missing staging file")
                if (current != stage) conflict("Staging file changed")
                if (fs === LocalFileSystem) {
                    val fd = dest.mutate(parent) {
                        Os.open(fs.child(it, temp).path,
                            OsConstants.O_WRONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC or OsConstants.O_NONBLOCK, 0)
                    }
                    try {
                        val stat = Os.fstat(fd)
                        if (stat.st_ino != stage.inode || stat.st_dev != stage.device || stat.st_size != 0L || stat.st_nlink != 1L) {
                            conflict("Staging file changed")
                        }
                        counted(FileOutputStream(fd))
                    } finally { Os.close(fd) }
                } else dest.mutate(parent) { fs.openOutput(current.location) }.use { counted(it) }
            }
            val written = dest.existing(parent, temp) ?: conflict("Staging file disappeared")
            if (written.type != EntryType.FILE || (written.size != null && written.size != length) ||
                (dir !is Location.Remote && !intent.getJSONObject("owner").identifies(written))) {
                conflict("Cannot verify staging file " + temp)
            }
            dest.metadata(parent, written, modified, mode)
            return publish(intent, approved) {
                val checked = dest.existing(parent, temp) ?: conflict("Staging file disappeared")
                if (checked.type != EntryType.FILE || checked.size != written.size ||
                    (dir !is Location.Remote && !written.receipt().identifies(checked)) ||
                    (written.etag != null && checked.etag != written.etag)) conflict("Staging file changed")
            }
        } catch (failure: Throwable) {
            if (!intent.has("sealed")) {
                try { cleanup(intent) } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            }
            throw failure
        }
    }

    fun link(
        parent: String, name: String, approved: Entry?, ordinal: Int,
        verify: () -> Unit, validateStage: (Entry) -> Boolean, create: (Location, String) -> Unit,
    ): Entry {
        val intent = begin(parent, name, approved, ordinal)
        verify()
        dest.mutate(parent) { create(it, intent.getString("temp")) }
        val stage = dest.existing(parent, intent.getString("temp")) ?: conflict("Missing staged link")
        if (!validateStage(stage)) conflict("Link target changed while staging " + name)
        intent.put("owner", stage.receipt())
        ctx.saveState()
        return publish(intent, approved, verify)
    }

    private fun publish(intent: JSONObject, approved: Entry?, verify: () -> Unit = {}): Entry {
        val parent = intent.getString("parent")
        val name = intent.getString("name")
        val temp = intent.getString("temp")
        val stage = dest.existing(parent, temp) ?: conflict("Staging entry disappeared")
        if (stage.location !is Location.Remote && !intent.getJSONObject("owner").identifies(stage)) {
            conflict("Staging entry changed: " + temp)
        }
        intent.put("sealed", stage.receipt())
        ctx.saveState()
        verify()
        val current = dest.existing(parent, temp) ?: conflict("Staging entry disappeared")
        if (current.receipt().toString() != stage.receipt().toString()) conflict("Staging entry changed")
        dest.mutate(parent) { dir ->
            val from = fs.child(dir, temp)
            if (approved == null) fs.publishNoReplace(from, name)
            else fs.replaceRecoverably(from, approved.copy(location = fs.child(dir, name)), intent.getString("backup"))
        }
        val result = dest.existing(parent, name) ?: conflict("Cannot confirm publication of " + name)
        if (result.type != stage.type || (stage.size != null && stage.size != result.size) ||
            (stage.location is Location.Local && !stage.receipt().matches(result, moved = true))) {
            conflict("Published entry changed: " + name)
        }
        intent.put("published", result.receipt())
        ctx.saveState()
        return result
    }

    /** Before any password lookup. Never delete an unproven stage or an ambiguous backup. */
    fun recover(): Entry? {
        val intent = pending ?: return null
        val parent = intent.getString("parent")
        val name = intent.getString("name")
        val temp = intent.getString("temp")
        val backup = intent.optString("backup")
        if (backup.isNotEmpty() && dest.existing(parent, backup) != null) {
            conflict("Interrupted replacement. Check " + name + ", " + temp + " and backup " + backup)
        }
        val sealed = intent.optJSONObject("sealed")
        if (sealed != null) {
            val result = dest.existing(parent, name)
            val published = intent.optJSONObject("published")
            val staged = dest.existing(parent, temp)
            if (result != null && (published?.matches(result) ?: sealed.matches(result, moved = true))) {
                if (staged == null) return result
                // The local link/unlink fallback can be interrupted with both names visible.
                if (result.location is Location.Local && sealed.matches(staged)) {
                    dest.mutate(parent) { fs.delete(fs.child(it, temp)) }
                    return result
                }
            }
            if (published != null || staged == null || !sealed.matches(staged)) {
                conflict("Cannot confirm publication of " + name + ". Check " + temp + " before retrying.")
            }
        }
        cleanup(intent)
        return null
    }

    private fun cleanup(intent: JSONObject) {
        val parent = intent.getString("parent")
        val temp = intent.getString("temp")
        val stage = dest.existing(parent, temp)
        if (stage != null) {
            val sealed = intent.optJSONObject("sealed")
            val owner = intent.optJSONObject("owner")
            val proven = sealed?.matches(stage) ?: (owner?.identifies(stage, writing = true) == true ||
                (owner?.has("etag") == true && owner.matches(stage)))
            if (!proven) conflict("Cannot verify ownership of " + temp + ". Check the partial file.")
            dest.mutate(parent) { fs.delete(fs.child(it, temp)) }
        }
        state.remove("pending")
        ctx.saveState()
    }
}
