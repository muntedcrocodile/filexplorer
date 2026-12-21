// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.remote

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.thumbs.SourcePlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RemoteThumbPolicyTest {
    private val policy = RemoteThumbPolicy()
    private val cap = RemoteThumbPolicy.MAX_BYTES

    private fun remote(name: String, size: Long?, type: EntryType = EntryType.FILE, mime: String? = null) =
        Entry(Location.Remote("c1", "/d/$name"), name, type, size = size, mimeType = mime)

    @Test fun capIsTwentyFiveMebibytes() {
        assertEquals(25L * 1024 * 1024, cap)
        assertEquals(2, RemoteThumbPolicy.MAX_PARALLEL)
    }

    @Test fun planTable() {
        val skip = { reason: String -> SourcePlan.Skip(reason) }
        val rows = listOf(
            remote("a.jpg", 1000) to SourcePlan.Try,
            remote("A.JPEG", cap) to SourcePlan.Try,
            remote("v.mp4", 10) to SourcePlan.Try,
            remote("doc.pdf", 10) to SourcePlan.Try,
            remote("noext", 10, mime = "image/png") to SourcePlan.Try,
            remote("a.jpg", cap + 1) to skip(RemoteThumbPolicy.TOO_LARGE),
            remote("v.mkv", null) to skip(RemoteThumbPolicy.SIZE_UNKNOWN),
            remote("a.jpg", 0) to skip(RemoteThumbPolicy.EMPTY),
            remote("notes.txt", 10) to skip(RemoteThumbPolicy.UNSUPPORTED),
            remote("app.apk", 10) to skip(RemoteThumbPolicy.UNSUPPORTED),
            remote("song.mp3", 10) to skip(RemoteThumbPolicy.UNSUPPORTED),
            remote(".jpg", 10) to skip(RemoteThumbPolicy.UNSUPPORTED),
            remote("huge.txt", null) to skip(RemoteThumbPolicy.UNSUPPORTED),
            remote("pics", null, EntryType.DIRECTORY) to skip(RemoteThumbPolicy.FOLDER),
            remote("l.jpg", 10, EntryType.SYMLINK) to skip(RemoteThumbPolicy.LINK),
            remote("p.jpg", 10, EntryType.FIFO) to skip(RemoteThumbPolicy.NOT_REGULAR),
            Entry(Location.Local("/sdcard/a.jpg"), "a.jpg", EntryType.FILE, size = 10) to SourcePlan.NotMine,
        )
        for ((entry, expected) in rows) assertEquals(entry.name, expected, policy.plan(entry))
        assertEquals("Larger than 25 MB: not fetched for a thumbnail", RemoteThumbPolicy.TOO_LARGE)
        assertEquals("Size unknown", RemoteThumbPolicy.SIZE_UNKNOWN)
    }

    @Test fun kindSeamIsUsed() {
        val onlyPdf = RemoteThumbPolicy { if (it.name.endsWith(".bin")) RemoteThumbKind.PDF else null }
        assertEquals(SourcePlan.Try, onlyPdf.plan(remote("x.bin", 10)))
        assertEquals(SourcePlan.Skip(RemoteThumbPolicy.UNSUPPORTED), onlyPdf.plan(remote("x.jpg", 10)))
    }

    @Test fun keyUsesConnectionScopeAndVersionSeam() {
        val source = RemoteThumbnailSource(
            RemoteThumbFetcher(policy, NoSession, RemoteThumbLimiter(), NoPressure, NoDecoders, PrivateTempFiles(java.io.File("unused"))),
        )
        val e = Entry(Location.Remote("c9", "/x/a.jpg", "Box", "fp-1"), "a.jpg", EntryType.FILE, size = 5, modified = 7, etag = "\"e1\"")
        val key = source.keyOf(e, 96)
        assertEquals("c9", key.scope)
        assertEquals(5L, key.size); assertEquals(7L, key.modified); assertEquals("\"e1\"", key.version); assertEquals(96, key.px)
        // The label is display-only and must not change identity.
        assertEquals(key, source.keyOf(e.copy(location = Location.Remote("c9", "/x/a.jpg", "Renamed", "fp-1")), 96))
        // A changed endpoint (D-1) never hits the old endpoint's thumbnails.
        val moved = source.keyOf(e.copy(location = Location.Remote("c9", "/x/a.jpg", "Box", "fp-2")), 96)
        assertEquals("c9", moved.scope)
        assertNotEquals(key.identity, moved.identity)
        assertNull(source.keyOf(e.copy(etag = null), 96).version)
    }
}

internal object NoSession : IdleSessionBorrower {
    override suspend fun <T> withIdleSession(target: Location.Remote, block: suspend (RemoteReader) -> T): T? = null
}

internal object NoPressure : JobPressure {
    override fun pressure(connectionId: String) = kotlinx.coroutines.flow.flowOf(false)
}

internal object NoDecoders : RemoteDecoders<android.graphics.Bitmap> {
    override fun imageSize(bytes: ByteArray): Pair<Int, Int>? = null
    override fun decodeImage(bytes: ByteArray, px: Int, orientation: Int) = null
    override fun decodeImageFile(file: java.io.File, px: Int) = null
    override fun videoFrame(source: BlockReader, px: Int) = null
    override fun pdfPage(file: java.io.File, px: Int) = null
}
