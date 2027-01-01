// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.archive.JavaIoFileSystem
import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.PublicationVerifier
import dev.muntedcrocodile.filexplorer.fs.SiblingPublisher
import org.json.JSONObject
import org.junit.Assert.assertEquals
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream

internal fun DraftStore.text(draft: Draft): String? = open(draft)?.text

internal fun DraftStore.keep(location: Location, text: String, baseline: Baseline? = null, now: Long = 1, replaces: Draft? = null) =
    save(location, baseline, TextEncoding.UTF8, NewlineStyle.LF, text, now, replaces)

/** A draft as the first versions wrote it: plain text with its description beside it, which is returned. */
internal fun legacyDraft(dir: File, location: Location, text: String, charset: String = "UTF-8", newline: String = "LF"): File {
    val key = DraftStore(dir).keyFor(location)
    File(dir, "$key.txt").writeText(text)
    return File(dir, "$key.json").apply {
        writeText(JSONObject().put("version", 1).put("location", location.toJson())
            .put("fileName", location.name).put("address", location.display).put("charset", charset)
            .put("newline", newline).put("savedAt", 100).put("textLength", text.length)
            .put("textSha256", TextCodec.sha256(text.toByteArray())).toString())
    }
}

/** Real files, with the publication that the phone's storage offers. */
internal open class LocalFs : FileSystem by JavaIoFileSystem {
    override fun capabilities(location: Location) =
        JavaIoFileSystem.capabilities(location).copy(publishNoReplace = true, recoverableReplace = true)
    override fun publishNoReplace(staged: Location, newName: String) = rename(staged, newName)
}

/** In-memory remote-like backend with coarse or missing timestamps. */
internal class MemoryFs : FileSystem {
    val files = HashMap<String, ByteArray>()
    val times = HashMap<String, Long?>()
    var writes = 0
    var replace = true
    var afterWrite: () -> Unit = {}
    var failPublish = false
    var crashAfterBackup = false
    var crashAfterPublish = false
    var beforePublisher: (Location) -> Unit = {}
    var beforeBackup: () -> Unit = {}
    var beforeCleanup: () -> Unit = {}
    var corruptPublication = false
    var approved: Entry? = null
    var expectUnused = false
    var receipt: String? = null
    var etag: String? = null
    /** The number of the volume, and of each file on it, as local storage has them. */
    var device: Long? = null
    val inodes = HashMap<String, Long>()
    /** The app dies at this step, and nothing it does later reaches the backend. */
    var dieAt: Int? = null
    private var steps = 0

    fun step() { if (dieAt?.let { steps++ >= it } == true) throw InterruptedException("simulated process death") }

    private fun key(l: Location) = (l as Location.Remote).path
    override fun handles(location: Location) = location is Location.Remote
    override fun list(dir: Location) = Listing(emptyList())
    override fun stat(location: Location): Entry {
        step()
        val b = files[key(location)] ?: throw FsException(FsError.NOT_FOUND, "missing")
        return Entry(location, location.name, EntryType.FILE, size = b.size.toLong(), modified = times[key(location)], etag = etag,
            device = device, inode = inodes[key(location)])
    }
    override fun parent(location: Location) = (location as Location.Remote).copy(path = location.path.substringBeforeLast('/'))
    override fun child(dir: Location, name: String) = (dir as Location.Remote).copy(path = "${dir.path}/$name")
    override fun capabilities(location: Location) =
        Capabilities(write = true, publishNoReplace = true, recoverableReplace = replace)
    override fun openInput(location: Location, offset: Long): InputStream {
        val b = files[key(location)] ?: throw FsException(FsError.NOT_FOUND, "missing")
        return ByteArrayInputStream(b, offset.toInt().coerceAtMost(b.size), (b.size - offset).toInt().coerceAtLeast(0))
    }
    override fun openOutput(location: Location): OutputStream = object : ByteArrayOutputStream() {
        override fun close() { step(); files[key(location)] = toByteArray(); times[key(location)] = 2000L + writes++; afterWrite() }
    }
    override fun writeWithReceipt(location: Location, write: (OutputStream) -> Unit): String? {
        assertEquals(expectUnused, key(location) !in files)
        openOutput(location).use(write)
        return receipt
    }
    override fun createDirectory(dir: Location, name: String) = throw UnsupportedOperationException()
    override fun createFile(dir: Location, name: String) = child(dir, name).also {
        step()
        if (files.putIfAbsent(it.path, byteArrayOf()) != null) throw FsException(FsError.EXISTS, name)
    }
    override fun delete(location: Location) { step(); beforeCleanup(); files.remove(key(location)) }
    override fun rename(location: Location, newName: String): Location {
        step()
        val to = child(parent(location), newName)
        if (to.path in files) throw FsException(FsError.EXISTS, newName)
        if (failPublish && location.name.startsWith(".fx-edit-")) throw FsException(FsError.IO, "injected")
        if (newName.startsWith(".fx-backup-")) beforeBackup()
        files[to.path] = files.remove(key(location))!!
        times[to.path] = times.remove(key(location))
        inodes.remove(key(location))?.let { inodes[to.path] = it }
        if (corruptPublication && location.name.startsWith(".fx-edit-")) files[to.path] = "oops".toByteArray()
        return to
    }

    private fun publisher(staged: Location) = SiblingPublisher(
        capabilities(parent(staged)), ::stat, move = { e, name -> rename(e.location, name) },
        remove = { delete(it.location) }, open = { openInput(it) },
    )

    override fun publishNoReplace(staged: Location, newName: String) = publisher(staged).publish(staged, newName)

    override fun replaceRecoverably(
        staged: Location, expected: Entry, backupName: String, expectedStage: Entry?,
        verifyOriginal: PublicationVerifier?, verifyPublished: PublicationVerifier?,
        beforeRollback: (() -> Unit)?, onCommitted: ((Entry) -> Unit)?,
    ): Location {
        approved = expected
        beforePublisher(staged)
        if (crashAfterBackup || crashAfterPublish) {
            rename(expected.location, backupName)
            if (crashAfterPublish) rename(staged, expected.name)
            throw InterruptedException("simulated process death")
        }
        return publisher(staged).replace(staged, expected, backupName, expectedStage, verifyOriginal,
            verifyPublished, beforeRollback, onCommitted)
    }
}
