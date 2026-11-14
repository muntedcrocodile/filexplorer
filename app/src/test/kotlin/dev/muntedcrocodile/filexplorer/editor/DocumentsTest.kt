// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/** In-memory remote-like backend; [reportedModified] lets a test simulate coarse or missing timestamps. */
private class MemoryFs(var atomic: Boolean = false) : FileSystem {
    val files = HashMap<String, ByteArray>()
    val times = HashMap<String, Long?>()
    var writes = 0

    private fun key(l: Location) = (l as Location.Remote).path
    override fun handles(location: Location) = location is Location.Remote
    override fun list(dir: Location) = Listing(emptyList())
    override fun stat(location: Location): Entry {
        val b = files[key(location)] ?: throw FsException(FsError.NOT_FOUND, "missing")
        return Entry(location, location.name, EntryType.FILE, size = b.size.toLong(), modified = times[key(location)])
    }
    override fun parent(location: Location): Location? = null
    override fun child(dir: Location, name: String) = Location.Remote("c", "/$name")
    override fun capabilities(location: Location) = Capabilities(write = true, atomicReplace = atomic)
    override fun openInput(location: Location, offset: Long): InputStream {
        val b = files[key(location)] ?: throw FsException(FsError.NOT_FOUND, "missing")
        return ByteArrayInputStream(b, offset.toInt().coerceAtMost(b.size), (b.size - offset).toInt().coerceAtLeast(0))
    }
    override fun openOutput(location: Location): OutputStream = object : ByteArrayOutputStream() {
        override fun close() { files[key(location)] = toByteArray(); times[key(location)] = 2000L + writes++ }
    }
    override fun createDirectory(dir: Location, name: String) = throw UnsupportedOperationException()
    override fun createFile(dir: Location, name: String) = throw UnsupportedOperationException()
    override fun delete(location: Location) { files.remove(key(location)) }
    override fun rename(location: Location, newName: String) = throw UnsupportedOperationException()
    override fun replaceContents(location: Location, write: (OutputStream) -> Unit): Boolean {
        openOutput(location).use(write); return atomic
    }
}

class DocumentsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val loc = Location.Remote("conn1", "/etc/app.conf", "sftp://host")
    private val limit = 1L shl 20

    private fun fsWith(bytes: ByteArray, modified: Long? = 1000L) = MemoryFs().apply { files[loc.path] = bytes; times[loc.path] = modified }

    @Test fun opensTextAndSavesUnchangedBytesIdentically() {
        val original = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "key = välue\r\nother = 1\r\n".toByteArray()
        val fs = fsWith(original)
        val opened = Documents.open(fs, loc, limit) as Opened.Text
        assertEquals(TextEncoding("UTF-8", bom = true), opened.encoding)
        assertEquals(NewlineStyle.CRLF, opened.newlines.dominant)
        val bytes = (TextCodec.encode(opened.text, opened.encoding) as EncodeResult.Ok).bytes
        val out = Documents.save(fs, loc, bytes)
        assertArrayEquals(original, fs.files[loc.path])
        assertFalse(out.atomic)
        assertEquals(TextCodec.sha256(original), out.baseline.sha256)
    }

    @Test fun classifiesBinaryLargeAndUndecodableFiles() {
        assertTrue(Documents.open(fsWith(byteArrayOf(0x7F, 0x45, 0x4C, 0x46, 2, 1, 1, 0, 0, 0)), loc, limit) is Opened.Binary)
        val big = ByteArray(2048) { 'a'.code.toByte() }
        val large = Documents.open(fsWith(big), loc, 1024)
        assertTrue(large is Opened.LargeText)
        val bigBinary = ByteArray(2048).also { it[10] = 0 }
        assertTrue(Documents.open(fsWith(bigBinary), loc, 1024) is Opened.Binary)

        val latin1 = "naïve café\n".toByteArray(Charsets.ISO_8859_1)
        val unknown = Documents.open(fsWith(latin1), loc, limit)
        assertTrue(unknown is Opened.UnknownEncoding)
        unknown as Opened.UnknownEncoding
        val chosen = Documents.reinterpret(loc, unknown.bytes, unknown.baseline, TextEncoding("ISO-8859-1"))
        assertEquals("naïve café\n", (chosen as Opened.Text).text)
    }

    @Test fun externalChangeDetectedEvenWithSameSizeAndTime() {
        val fs = fsWith("value=1\n".toByteArray(), modified = 5000L)
        val opened = Documents.open(fs, loc, limit) as Opened.Text
        assertEquals(ExternalState.Unchanged, Documents.checkExternal(fs, loc, opened.baseline))
        // Same size, same reported time (coarse remote timestamps), different bytes.
        fs.files[loc.path] = "value=2\n".toByteArray()
        assertTrue(Documents.checkExternal(fs, loc, opened.baseline) is ExternalState.Changed)
        // A differing size is a change without re-reading.
        fs.files[loc.path] = "value=22\n".toByteArray()
        assertTrue(Documents.checkExternal(fs, loc, opened.baseline) is ExternalState.Changed)
        fs.files.remove(loc.path)
        assertEquals(ExternalState.Missing, Documents.checkExternal(fs, loc, opened.baseline))
    }

    @Test fun missingTimestampsFallBackToHashing() {
        val fs = fsWith("a\n".toByteArray(), modified = null)
        val opened = Documents.open(fs, loc, limit) as Opened.Text
        assertNull(opened.baseline.modified)
        assertEquals(ExternalState.Unchanged, Documents.checkExternal(fs, loc, opened.baseline))
        fs.files[loc.path] = "b\n".toByteArray()
        assertTrue(Documents.checkExternal(fs, loc, opened.baseline) is ExternalState.Changed)
    }

    @Test fun draftsRoundTripAndListByName() {
        val store = DraftStore(tmp.newFolder("drafts"))
        val base = Baseline(10, 1234L, "abc")
        val local = Location.Local("/sdcard/notes/todo.md")
        store.save(loc, base, TextEncoding("UTF-16LE", bom = true), NewlineStyle.CRLF, "remote 🦀\r\ntext", now = 100)
        store.save(local, null, TextEncoding.UTF8, NewlineStyle.LF, "local", now = 200)

        val d = store.find(loc)
        assertNotNull(d)
        d!!
        assertEquals(loc, d.location)
        assertEquals("app.conf", d.fileName)
        assertEquals("sftp://host/etc/app.conf", d.address)
        assertEquals(base, d.baseline)
        assertEquals(TextEncoding("UTF-16LE", bom = true), d.encoding)
        assertEquals(NewlineStyle.CRLF, d.newline)
        assertEquals("remote 🦀\r\ntext", store.text(d))

        assertEquals(listOf("todo.md", "app.conf"), store.list().map { it.fileName })
        assertNull(store.find(local)!!.baseline)

        // Saving again replaces the draft for the same location.
        store.save(loc, base, TextEncoding.UTF8, NewlineStyle.LF, "newer", now = 300)
        assertEquals(2, store.list().size)
        assertEquals("newer", store.text(store.find(loc)!!))

        store.delete(loc)
        assertNull(store.find(loc))
        assertEquals(1, store.list().size)
    }

    @Test fun damagedDraftTextIsNotRestored() {
        val dir = tmp.newFolder("drafts2")
        val store = DraftStore(dir)
        val d = store.save(loc, null, TextEncoding.UTF8, NewlineStyle.LF, "important text")
        java.io.File(dir, "${d.key}.txt").writeText("importa")
        assertNull(store.text(d))
    }
}
