// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ThumbPlanTest {
    private val local = Location.Local("/storage/emulated/0/DCIM/a.jpg")
    private val doc = Location.Document("content://com.android.externalstorage.documents/tree/primary%3ADCIM", "primary:DCIM/a.jpg")
    private val archive = Location.Archive(Location.Local("/sdcard/x.zip"), "a.jpg")
    private val remote = Location.Remote("c9", "/x/a.jpg", "Box", "fp-1")
    private val cap = ThumbPlans.REMOTE_MAX_BYTES

    private fun entry(at: Location, name: String = "a.jpg", size: Long? = 1234, type: EntryType = EntryType.FILE, mime: String? = null) =
        Entry(at, name, type, size = size, modified = 5678, mimeType = mime)

    /** The icon's reason, or null for a load. */
    private fun reason(entry: Entry) = (thumbPlan(entry, 96) as? ThumbState.Icon)?.reason

    @Test fun onlyRegularFilesAreLoadedWhereverTheyAre() {
        for (at in listOf(local, doc, remote, archive)) {
            assertEquals(ThumbPlans.FOLDER, reason(entry(at, type = EntryType.DIRECTORY)))
            // A symlink to a regular file is still a link, not a preview.
            assertEquals(ThumbPlans.LINK, reason(entry(at, type = EntryType.SYMLINK).copy(targetType = EntryType.FILE)))
            for (type in listOf(EntryType.FIFO, EntryType.SOCKET, EntryType.CHAR_DEVICE, EntryType.BLOCK_DEVICE, EntryType.OTHER)) {
                assertEquals(ThumbPlans.SPECIAL_FILE, reason(entry(at, type = type)))
            }
        }
        assertEquals(ThumbPlans.NO_PREVIEW, reason(entry(archive)))
    }

    @Test fun localAndDocumentFilesByType() {
        for (name in listOf("a.jpg", "a.mp4", "a.pdf", "a.txt", "a.flac")) for (at in listOf(local, doc)) assertNull(name, reason(entry(at, name)))
        for (at in listOf(local, doc)) {
            assertEquals(ThumbPlans.NO_THUMBNAIL, reason(entry(at, "a.tar.gz")))
            assertNull(reason(entry(at, "IMG_1", mime = "image/heic")))
        }
        assertNull(reason(entry(local, "a.apk")))
        assertEquals(ThumbPlans.APK_ON_PROVIDER, reason(entry(doc, "a.apk")))
    }

    @Test fun remoteFilesByTypeAndSize() {
        assertEquals(25L * 1024 * 1024, cap)
        val rows = listOf(
            entry(remote, "a.jpg", 1000) to null,
            entry(remote, "A.JPEG", cap) to null,
            entry(remote, "v.mp4", 10) to null,
            entry(remote, "doc.pdf", 10) to null,
            entry(remote, "noext", 10, mime = "image/png") to null,
            entry(remote, "a.jpg", cap + 1) to "Larger than 25 MB: not fetched for a thumbnail",
            entry(remote, "v.mkv", null) to "Size unknown",
            entry(remote, "a.jpg", 0) to ThumbPlans.EMPTY,
            entry(remote, "notes.txt", 10) to ThumbPlans.UNSUPPORTED,
            entry(remote, "app.apk", 10) to ThumbPlans.UNSUPPORTED,
            entry(remote, "song.mp3", 10) to ThumbPlans.UNSUPPORTED,
            entry(remote, ".jpg", 10) to ThumbPlans.UNSUPPORTED,
            entry(remote, "huge.txt", null) to ThumbPlans.UNSUPPORTED,
        )
        for ((entry, expected) in rows) assertEquals(entry.name, expected, reason(entry))
    }

    /** Changing any of these makes every saved thumbnail a miss. */
    @Test fun keysUseScopeAndCanonicalLocation() {
        for ((at, scope) in listOf(local to ThumbKey.SCOPE_LOCAL, doc to ThumbKey.SCOPE_DOCUMENT)) {
            val key = loadOf(entry(at), 96).key
            assertEquals(ThumbKey(scope, at.toJson().toString(), 1234, 5678, null, 96), key)
            assertEquals(at, Location.fromJson(JSONObject(key.identity)))
        }
        val file = entry(remote).copy(etag = "\"e1\"")
        val key = loadOf(file, 96).key
        assertEquals(ThumbKey("c9", "remote\u0000c9\u0000fp-1\u0000/x/a.jpg", 1234, 5678, "\"e1\"", 96), key)
        // The label is display-only and must not change identity.
        assertEquals(key, loadOf(file.copy(location = Location.Remote("c9", "/x/a.jpg", "Renamed", "fp-1")), 96).key)
        // A changed endpoint never hits the old endpoint's thumbnails.
        val moved = loadOf(file.copy(location = Location.Remote("c9", "/x/a.jpg", "Box", "fp-2")), 96).key
        assertEquals("c9", moved.scope)
        assertNotEquals(key.identity, moved.identity)
    }

    @Test fun textThumbnailsOfOlderVersionsAreNotUsedAgain() {
        val text = entry(local, "a.txt")
        assertEquals("2", loadOf(text, 96).key.version)
        assertNull(loadOf(entry(local, "a.jpg"), 96).key.version)
        // Without a time, a change of the file would not show in the key, so it must not look like one to save.
        assertNull(loadOf(text.copy(modified = null), 96).key.version)
    }
}
