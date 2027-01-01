// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import dev.muntedcrocodile.filexplorer.fs.DocumentFileSystem
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.LocalFileSystem
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.PublicationVerifier
import dev.muntedcrocodile.filexplorer.fs.publishDocument
import dev.muntedcrocodile.filexplorer.fs.sameValidator
import dev.muntedcrocodile.filexplorer.fs.strongEntityTag
import dev.muntedcrocodile.filexplorer.jobs.ItemOutcome
import dev.muntedcrocodile.filexplorer.jobs.ItemResult
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.Leftovers
import dev.muntedcrocodile.filexplorer.jobs.SignOfLife
import dev.muntedcrocodile.filexplorer.jobs.Transfer
import dev.muntedcrocodile.filexplorer.remote.LocalNetwork
import dev.muntedcrocodile.filexplorer.remote.Protocol
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.remote.RemoteCancellation
import dev.muntedcrocodile.filexplorer.remote.RemoteFileSystem
import dev.muntedcrocodile.filexplorer.remote.RemoteNotes
import dev.muntedcrocodile.filexplorer.remote.SftpChecks
import dev.muntedcrocodile.filexplorer.remote.WebDavSession
import dev.muntedcrocodile.filexplorer.remote.signInGivenUp
import dev.muntedcrocodile.filexplorer.remote.waitsForUser
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/** Runs [block] with one set of SFTP checks, and records what they leave behind as results of their own. */
internal suspend fun remoteArchiveJob(ctx: JobContext, block: suspend () -> Unit) =
    RemoteNotes.to({ ctx.result(ItemResult("Test files", ItemOutcome.FAILED, it)) }) { SftpChecks.forJob(block) }

/** One in-flight sibling per job. A sealed intent and its exact name survive the move until
 * the caller checkpoints the output receipt together with its ordinal or creation result.
 */
internal class ArchivePublication(
    private val dest: ArchiveDestination,
    private val ctx: JobContext,
    extractionLimit: Long? = null,
) {
    private val fs = dest.fs
    private val state = ctx.state
    val pending get() = state.optJSONObject("pending")

    /**
     * The last failed file's stage was not found on the server. An aborted upload can still become
     * visible later (ADR-0013), so another attempt could leave a second partial file. A result names it.
     */
    var stageMayAppear = false
        private set

    // One full output read plus three checks per hard link (target before staging,
    // target before publication, published bytes). Leave a second pass for recovery.
    // Creation has a single output and cannot amplify work via archive hard links.
    private val verificationLimit = extractionLimit?.let { minOf(it, Long.MAX_VALUE / 8) * 8 }

    fun canVerifyHardLink(length: Long): Boolean {
        val limit = verificationLimit ?: return true
        val used = state.optLong("verificationBytes")
        return used in 0..limit / 2 && length in 0..(limit / 2 - used) / 3
    }

    private fun chargeVerification(length: Long) {
        val limit = verificationLimit ?: return
        val used = state.optLong("verificationBytes")
        if (used !in 0..limit || length !in 0..limit - used) {
            throw FsException(FsError.INVALID, "Archive verification byte limit reached")
        }
        // Reserve before opening, including interrupted reads and receipt checks on restart.
        state.put("verificationBytes", used + length)
        ctx.saveState()
    }

    private fun begin(parent: String, name: String, approved: Entry?, ordinal: Int, link: Boolean = false): JSONObject {
        check(pending == null)
        stageMayAppear = false
        val caps = fs.capabilities(dest.at(parent))
        if (!caps.publishNoReplace || (approved != null && !caps.recoverableReplace)) {
            throw FsException(FsError.UNSUPPORTED, "Safe publication unavailable. Choose Keep both or another destination.")
        }
        val intent = JSONObject().put("parent", parent).put("name", name).put("ordinal", ordinal)
            .put("link", link)
            .put("temp", ".fxpart-" + UUID.randomUUID()).put("approved", approved?.receipt())
        val dir = dest.at(parent)
        intent.put("directory", dir.toJson())
        if (dir !is Location.Document) {
            intent.put("stageUrl", fs.child(dir, intent.getString("temp")).toJson())
            intent.put("destination", fs.child(dir, name).toJson())
        }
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

    private fun create(intent: JSONObject, dir: Location, name: String, key: String): Location {
        fun record(location: Location) {
            intent.put(key, location.toJson())
            ctx.saveState()
        }
        if (fs is DocumentFileSystem) return fs.createFile(dir, name, ::record)
        return fs.createFile(dir, name).also { if (it is Location.Document) record(it) }
    }

    /**
     * Runs the request that creates the stage. After a clear refusal, or when nothing was sent, no
     * stage can appear later. A failed write aborts a running upload, so it proves nothing.
     */
    private fun createStage(intent: JSONObject, parent: String, writeFailed: () -> Boolean, request: (Location) -> String?): String? {
        var sent = false
        val scope = RemoteCancellation.current
        scope?.unsent = RemoteCancellation.Unsent(
            takeBack = { intent.put("refused", true); ctx.saveState() },
            restore = { intent.remove("refused"); ctx.saveState() })
        try {
            return dest.mutate(parent) { dir -> sent = true; request(dir) }
        } catch (failure: FsException) {
            val status = (failure.cause as? WebDavSession.HttpStatus)?.code
            val refused = if (status != null) status in 400..499 || status == 507
                else failure.error in setOf(FsError.ACCESS_DENIED, FsError.UNSUPPORTED, FsError.AUTH)
            if (!sent || (refused && !writeFailed())) intent.put("refused", true)
            throw failure
        } finally {
            scope?.unsent = null
        }
    }

    private fun reportLeftover(intent: JSONObject, cause: Throwable) {
        val temp = intent.getString("temp")
        val artifact = intent.optString("stageName", temp)
        val result = ItemResult(artifact, ItemOutcome.FAILED,
            "Check stage " + artifact + " and destination " + intent.getString("name") +
                Leftovers.place(intent.optJSONObject("directory")?.let(Location::fromJson), name = null) + ". " + cause.message.orEmpty())
        if (result !in ctx.previousResults) ctx.result(result)
    }

    suspend fun file(
        parent: String, name: String, approved: Entry?, ordinal: Int,
        modified: Long? = null, mode: Int? = null,
        write: suspend (OutputStream) -> Unit,
    ): Entry {
        // Before the stage gets a name, so that a refusal is not reported as a leftover stage.
        // Only SFTP has something to check, and the check can create test files.
        val target = dest.at(parent)
        if (target is Location.Remote && Remote.pool.connection(target.connectionId).protocol == Protocol.SFTP) {
            dest.mutate(parent) { fs.checkNewFile(fs.child(it, name)) }
            ctx.checkpoint() // A Cancel during the check must not leave the name of a stage that never existed.
        }
        val intent = begin(parent, name, approved, ordinal)
        val temp = intent.getString("temp")
        val dir = dest.at(parent)
        val digest = MessageDigest.getInstance("SHA-256")
        var length = 0L
        var writeFailed = false
        val counted: suspend (OutputStream) -> Unit = { output ->
            writeFailed = true
            RemoteCancellation.current?.unsent = null
            write(object : java.io.FilterOutputStream(output) {
                override fun write(b: Int) { out.write(b); digest.update(b.toByte()); length++ }
                override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); digest.update(b, off, len); length += len }
            })
            writeFailed = false
        }
        try {
            if (dir is Location.Remote && Remote.pool.connection(dir.connectionId).protocol == Protocol.WEBDAV) {
                // PUT creates this fresh name conditionally. There is no pre-created document.
                val job = currentCoroutineContext().job
                val tag = createStage(intent, parent, { writeFailed }) { checked ->
                    fs.writeWithReceipt(fs.child(checked, temp)) { out -> runBlocking(job) { counted(out) } }
                }
                val stage = dest.look(parent, temp) ?: conflict("Missing staged upload")
                // Apache sends no ETag here. The stage is then bound to this look, and its bytes are read back after the MOVE.
                if (tag != null && !sameValidator(tag, length, stage.modified, stage.etag, stage.size, stage.modified)) conflict("Cannot verify staged upload " + temp)
                own(intent, stage)
            } else {
                var made: Location? = null
                createStage(intent, parent, { false }) { made = create(intent, it, temp, "stageUrl"); null }
                val created = made
                val stage = dest.look(parent, temp) ?: conflict("Missing staging file")
                if (created is Location.Document && created != stage.location) conflict("Provider changed the staging document")
                own(intent, stage)
                // A server's openStage compares the stage with this look twice, by name and by handle.
                val current = if (fs is RemoteFileSystem) stage
                    else dest.look(parent, temp) ?: conflict("Missing staging file")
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
                        // ADR-0013: publication deletes the original, so the new bytes must be on disk first.
                        if (approved != null) try { Os.fsync(fd) } catch (e: ErrnoException) {
                            throw FsException(FsError.IO, "Could not store the new $name on disk. The original is unchanged.", e)
                        }
                    } finally { Os.close(fd) }
                } else dest.mutate(parent, rewalks = fs is RemoteFileSystem) {
                    when (fs) {
                        is RemoteFileSystem -> fs.openStage(stage, dest::rewalk)
                        is DocumentFileSystem -> fs.openStage(current.location)
                        else -> fs.openOutput(current.location)
                    }
                }.use { counted(it) }
            }
            val written = dest.look(parent, temp) ?: conflict("Staging file disappeared")
            if (written.type != EntryType.FILE || (written.size != null && written.size != length) ||
                (dir !is Location.Remote && !intent.getJSONObject("owner").identifies(written))) {
                conflict("Cannot verify staging file " + temp)
            }
            intent.put("sha256", Transfer.hex(digest.digest())).put("length", length)
            dest.metadata(parent, written, modified, mode)
            // The last write can take long. After a Cancel the file must not still get its name.
            currentCoroutineContext().ensureActive()
            return publish(intent, approved) { stage ->
                // publish looks at the stage again right after this, and compares it with [stage].
                val checked = if (dir !is Location.Local) stage
                    else dest.existing(parent, temp) ?: conflict("Staging file disappeared")
                if (checked.type != EntryType.FILE || checked.size != written.size ||
                    (dir !is Location.Remote && !written.receipt().identifies(checked)) ||
                    (written.etag != null && !sameValidator(written, checked))) conflict("Staging file changed")
            }
        } catch (failure: Throwable) {
            failed(intent, failure)
        }
    }

    fun link(
        parent: String, name: String, approved: Entry?, ordinal: Int,
        verify: () -> Unit, validateStage: (Entry) -> Boolean, hardTarget: JSONObject? = null,
        create: (Location, String) -> Unit,
    ): Entry {
        val intent = begin(parent, name, approved, ordinal, link = true)
        try {
            if (hardTarget != null) {
                intent.put("sha256", hardTarget.getString("sha256")).put("length", hardTarget.getLong("length"))
            }
            verify()
            dest.mutate(parent) { create(it, intent.getString("temp")) }
            val stage = dest.existing(parent, intent.getString("temp")) ?: conflict("Missing staged link")
            if (!validateStage(stage)) conflict("Link target changed while staging " + name)
            intent.put("owner", stage.receipt())
            ctx.saveState()
            return publish(intent, approved) { verify() }
        } catch (failure: Throwable) {
            failed(intent, failure, validateStage)
        }
    }

    private fun failed(intent: JSONObject, failure: Throwable, validateLink: ((Entry) -> Boolean)? = null): Nothing {
        // The server can't be asked now. The job pauses and keeps the intent, so [recover] cleans up later.
        (failure as? FsException)?.let(LocalNetwork::pausing)?.let { throw it }
        // Then the job pauses, and [recover] looks after what is left when it goes on.
        val pausing = failure.signInGivenUp()
        try {
            if (!intent.has("sealed") || (validateLink != null && linkStillStaged(intent))) {
                cleanup(intent, validateLink)
            } else if (!pausing) reportLeftover(intent, failure)
        } catch (cleanup: Exception) {
            if (!pausing && failure !is CancellationException) {
                val pause = if (cleanup.signInGivenUp()) cleanup else (cleanup as? FsException)?.let(LocalNetwork::pausing)
                if (pause != null) {
                    if (pause !== failure) pause.addSuppressed(failure)
                    throw pause // and the record of the stage stays
                }
            }
            if (failure !== cleanup) failure.addSuppressed(cleanup)
            if (!pausing) reportLeftover(intent, cleanup)
        }
        throw failure
    }

    /** Preserve the journal when publication may have moved the original or installed the link. */
    private fun linkStillStaged(intent: JSONObject): Boolean {
        val parent = intent.getString("parent")
        if (intent.has("published") || dest.existing(parent, intent.getString("temp")) == null) return false
        if (intent.has("backup") && dest.existing(parent, intent.getString("backup")) != null) return false
        val target = dest.existing(parent, intent.getString("name")) ?: return true
        return !intent.getJSONObject("sealed").identifies(target, moved = true)
    }

    private fun publish(intent: JSONObject, approved: Entry?, verify: (Entry) -> Unit): Entry {
        val parent = intent.getString("parent")
        val name = intent.getString("name")
        val temp = intent.getString("temp")
        val stage = dest.look(parent, temp) ?: conflict("Staging entry disappeared")
        if (stage.location !is Location.Remote && !intent.getJSONObject("owner").identifies(stage)) {
            conflict("Staging entry changed: " + temp)
        }
        intent.put("sealed", receipt(stage))
        // A copy exists under its final name before its receipt is saved. Leftovers must know that.
        if (approved == null && !intent.optBoolean("link") && stage.location is Location.Local &&
            fs.capabilities(dest.at(parent)).publishByCopy) intent.put("copies", true)
        ctx.saveState()
        verify(stage)
        val current = dest.look(parent, temp) ?: conflict("Staging entry disappeared")
        if (!sameLook(current, stage)) conflict("Staging entry changed")
        var committed: Entry? = null
        dest.mutate(parent, rewalks = fs is RemoteFileSystem) { dir ->
            val from = fs.child(dir, temp)
            when {
                approved != null -> {
                    val target = fs.child(dir, name)
                    val original = approved.copy(location = target)
                    val expectedStage = stage.copy(location = from)
                    val backup = intent.getString("backup")
                    val checkBytes: PublicationVerifier? = if (!intent.has("sha256")) null else { path, open ->
                        if (path != target || !matchesBytes(intent, open)) conflict("Published bytes do not match " + name)
                    }
                    val record: (Entry) -> Unit = { published ->
                        if (published.location != target || published.name != name) conflict("Published path changed")
                        // Android local moves use a descriptor-relative path only inside mutate.
                        val durable = published.copy(location = approved.location)
                        intent.put("published", receipt(durable))
                        ctx.saveState()
                        committed = durable
                    }
                    if (fs is RemoteFileSystem) fs.publisher(from, dest::rewalk) { publisher ->
                        publisher.replace(from, original, backup, expectedStage = expectedStage,
                            verifyPublished = checkBytes, onCommitted = record)
                    } else fs.replaceRecoverably(from, original, backup, expectedStage = expectedStage,
                        verifyPublished = checkBytes, onCommitted = record)
                }
                fs is RemoteFileSystem -> fs.publisher(from, dest::rewalk) { publisher ->
                    publisher.publish(from, name) { created ->
                        // The publisher confirms this receipt on the session that performed the MOVE.
                        // It still needs a digest check before it becomes a completed output.
                        intent.put("created", created.receipt())
                        ctx.saveState()
                    }
                }
                dir is Location.Document -> {
                    val journalled = object : FileSystem by fs {
                        override fun createFile(dir: Location, name: String): Location =
                            create(intent, dir, name, "destination")

                        override fun delete(location: Location) {
                            // The publisher has checked its own copy. Check against the decoder's
                            // digest too, while both documents still exist.
                            val result = dest.look(parent, name) ?: conflict("Missing published document")
                            verifyFinal(intent, result)
                            // The walk belongs directly before the deletion, after the read-back.
                            if (location != from || dest.existing(parent, temp)?.location != from) {
                                conflict("Staging document changed")
                            }
                            fs.delete(from)
                        }
                    }
                    journalled.publishDocument(dir, from, name)
                }
                dir is Location.Local && !intent.optBoolean("link") && fs.capabilities(dir).publishByCopy ->
                    fs.publishNoReplace(from, name) { created ->
                        // Exclusive copy creates a different inode before it writes any bytes.
                        val target = Location.fromJson(intent.getJSONObject("destination"))
                        if (created.location != fs.child(dir, name) || created.type != EntryType.FILE) {
                            conflict("Unexpected publication target for " + name)
                        }
                        intent.put("created", created.copy(location = target).receipt())
                        ctx.saveState()
                    }
                else -> fs.publishNoReplace(from, name)
            }
        }
        if (approved != null) return committed ?: conflict("Missing replacement receipt for " + name)
        val result = dest.look(parent, name) ?: conflict("Cannot confirm publication of " + name)
        if (result.type != stage.type || (stage.size != null && stage.size != result.size) ||
            (stage.location is Location.Local && !intent.has("sha256") && !stage.receipt().matches(result, moved = true))) {
            conflict("Published entry changed: " + name)
        }
        if (intent.has("sha256")) verifyFinal(intent, result)
        intent.put("published", receipt(result))
        ctx.saveState()
        return result
    }

    private fun verifyFinal(intent: JSONObject, result: Entry) {
        if (!proves(intent.getJSONObject("sealed"), result, moved = true)) {
            conflict("Published bytes do not match " + intent.getString("name"))
        }
    }

    fun receipt(entry: Entry): JSONObject {
        val proof = pending ?: state.optJSONObject("output")
        return entry.receipt().put("sha256", proof?.opt("sha256")).put("length", proof?.opt("length"))
    }

    /** Local and SAF files need both identity and content proof. Only a strong server
     * validator on an already recorded publication can stand in for a bounded re-read.
     * [stageGone] allows a server file that no receipt was saved for: its contents are read, and
     * nothing is left that this job could still publish.
     */
    fun proves(proof: JSONObject, entry: Entry, moved: Boolean = false, stageGone: Boolean = false): Boolean {
        val created = if (moved) pending?.optJSONObject("created") else null
        if (moved && entry.location is Location.Remote && created == null && !stageGone) return false
        if (entry.location is Location.Local) {
            if (created != null) {
                if (!created.identifies(entry) || !proof.has("sha256")) return false
            } else if (!proof.matches(entry, moved)) return false
            if (!proof.has("sha256")) return true
        }
        if (entry.type != EntryType.FILE || !proof.has("sha256")) return false
        val expected = if (moved) pending?.optJSONObject("destination")?.let(Location::fromJson) else proof.location()
        val name = if (moved) pending?.getString("name") else proof.getString("name")
        if (entry.location != expected || entry.name != name) return false
        val length = proof.getLong("length")
        if (entry.size != null && length != entry.size) return false
        if (entry.location is Location.Remote && created?.has("etag") == true &&
            strongEntityTag(created.getString("etag")) != null && !created.matches(entry)) return false
        if (!moved && entry.location is Location.Remote && proof.has("etag") &&
            strongEntityTag(proof.getString("etag")) != null) return proof.matches(entry)
        return matchesBytes(proof) { dest.readBack(entry) } &&
            sameLook(fs.stat(entry.location), entry)
    }

    /** Two looks at an unchanged entry. Its validator may have lost the weak prefix in between (ADR-0013). */
    private fun sameLook(a: Entry, b: Entry) = sameValidator(a, b) &&
        a.copy(etag = null).receipt().toString() == b.copy(etag = null).receipt().toString()

    /** Set while nothing is being published and only earlier files are checked, which Cancel may stop. */
    var mayStop = false

    private fun matchesBytes(proof: JSONObject, open: () -> InputStream): Boolean {
        val length = proof.getLong("length")
        chargeVerification(length)
        val digest = MessageDigest.getInstance("SHA-256")
        SignOfLife.reading(open()).use { input ->
            val buf = ByteArray(minOf(length, Transfer.BUFFER.toLong()).toInt())
            var left = length
            while (left > 0) {
                if (mayStop) Stopping.check()
                val n = input.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                if (n <= 0) return false
                digest.update(buf, 0, n)
                left -= n
            }
            if (input.read() >= 0) return false
        }
        return Transfer.hex(digest.digest()) == proof.getString("sha256")
    }

    /** Before any password lookup. Never delete an unproven stage or an ambiguous backup. */
    fun recover(): Entry? {
        val intent = pending ?: return null
        return try { reconcile(intent) } catch (failure: Exception) {
            if (failure.waitsForUser()) throw failure
            reportLeftover(intent, failure)
            throw failure
        }
    }

    private fun reconcile(intent: JSONObject): Entry? {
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
            val destination = intent.optJSONObject("destination")?.let(Location::fromJson)
            if (destination is Location.Document && result?.location != destination) {
                // A provider can rename the new document before the post-create stat.
                // Resolve its ID within the pinned parent. Even an absent ID is ambiguous.
                val actual = fs.list(dest.directory(parent)).entries.singleOrNull { it.location == destination }
                conflict("Cannot confirm document " + (actual?.name ?: destination.documentId) +
                    " as " + name + ". Retained stage " + temp)
            }
            val published = intent.optJSONObject("published")
            val staged = dest.existing(parent, temp)
            if (result != null && (if (published != null) proves(published, result) else proves(sealed, result, moved = true, stageGone = staged == null))) {
                if (staged == null) return result
                if (result.location is Location.Remote) conflict("Both remote names exist. Check " + name + " and " + temp)
                // The local link/unlink fallback can be interrupted with both names visible.
                if (proves(sealed, staged)) {
                    deleteStage(parent, staged)
                    return result
                }
            }
            if (result != null || published != null || staged == null || !proves(sealed, staged)) {
                conflict("Cannot confirm publication of " + name + ". Check " + temp + " before retrying.")
            }
        }
        cleanup(intent)
        return null
    }

    private fun deleteStage(parent: String, stage: Entry) {
        dest.mutate(parent) { dir ->
            val target = fs.child(dir, stage.name)
            if (dir is Location.Document && target != stage.location) conflict("Stage document ID changed")
            if (fs is RemoteFileSystem) fs.deleteStage(stage, dest::rewalk) else fs.delete(target)
        }
    }

    private fun cleanup(intent: JSONObject, validateLink: ((Entry) -> Boolean)? = null) {
        val parent = intent.getString("parent")
        val temp = intent.getString("temp")
        val stage = dest.existing(parent, temp)
        val directory = dest.directory(parent)
        if (directory is Location.Document) {
            val id = intent.optJSONObject("stageUrl")?.let(Location::fromJson)
                ?: intent.optJSONObject("owner")?.location()
            if (id == null || stage?.location != id) {
                // A provider can change the requested name. Never infer ownership from
                // a similar display name or remove a document outside the pinned parent.
                val children = fs.list(directory)
                val candidates = children.entries.filter {
                    if (id != null) it.location == id else it.name.contains(temp.removePrefix(".fxpart-"))
                }
                if (candidates.isNotEmpty()) intent.put("stageName", candidates.joinToString { it.name })
                if (id == null || stage != null || candidates.isNotEmpty() || !children.complete) {
                    conflict("Cannot reconcile staging document " + temp)
                }
            }
        }
        if (stage != null) {
            val sealed = intent.optJSONObject("sealed")
            val owner = intent.optJSONObject("owner")
            val privateName = temp.startsWith(".fxpart-") &&
                runCatching { UUID.fromString(temp.removePrefix(".fxpart-")).toString() == temp.removePrefix(".fxpart-") }.getOrDefault(false)
            val proven = when {
                sealed != null -> proves(sealed, stage)
                owner?.has("etag") == true -> owner.sameValidatorAs(stage)
                owner != null && stage.location !is Location.Remote -> owner.identifies(stage, writing = true)
                validateLink != null -> privateName && validateLink(stage)
                else -> privateName && stage.name == temp &&
                    (stage.type == EntryType.FILE || (intent.optBoolean("link") && stage.type == EntryType.SYMLINK)) &&
                    intent.optJSONObject("directory")?.let(Location::fromJson) == dest.directory(parent)
            }
            if (!proven) conflict("Cannot verify ownership of " + temp + ". Check the partial file.")
            if (directory is Location.Remote) {
                // If the app stops after the deletion, the missing stage must not count as one that may still appear.
                intent.put("removing", true)
                ctx.saveState()
            }
            deleteStage(parent, stage)
        }
        // With an owner, the stage was already seen, so it can't appear for the first time later.
        stageMayAppear = stage == null && directory is Location.Remote &&
            !intent.has("owner") && !intent.optBoolean("removing") && !intent.optBoolean("refused")
        state.remove("pending")
        // One save for both, so that a crash can't lose the name.
        if (stageMayAppear) ctx.commit(ItemResult(temp, ItemOutcome.FAILED,
            "The upload of ${intent.getString("name")} was interrupted and may still appear on the server. " +
                "Check stage $temp${Leftovers.place(directory, name = null)}."))
        else ctx.saveState()
    }
}
