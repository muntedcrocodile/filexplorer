// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui.grid

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.workspace.ViewSettings
import org.junit.Assert.assertEquals
import org.junit.Test

class GridCaptionTest {
    private val s = ViewSettings(utc = true, timeFormat = "%Y-%m-%d")
    private val t = 1_700_000_000_000L // 2023-11-14 UTC

    private fun entry(name: String, type: EntryType, size: Long? = null, target: String? = null, targetType: EntryType? = null, mime: String? = null) =
        Entry(Location.Local("/sdcard/$name"), name, type, size = size, modified = t, linkTarget = target, targetType = targetType, mimeType = mime)

    @Test fun metaLines() {
        assertEquals("1.5 MB · 2023-11-14", metaLine(entry("a.jpg", EntryType.FILE, 1_500_000), s))
        assertEquals("? · 2023-11-14", metaLine(entry("a.jpg", EntryType.FILE), s))
        assertEquals("2023-11-14", metaLine(entry("DCIM", EntryType.DIRECTORY), s))
        assertEquals("→ /data/x", metaLine(entry("l", EntryType.SYMLINK, target = "/data/x"), s))
        assertEquals("→ ?", metaLine(entry("l", EntryType.SYMLINK), s))
        assertEquals("→ /sdcard/DCIM", metaLine(entry("d", EntryType.SYMLINK, target = "/sdcard/DCIM", targetType = EntryType.DIRECTORY), s))
    }

    @Test fun tileDescriptions() {
        assertEquals("a.jpg", tileDescription(entry("a.jpg", EntryType.FILE), false))
        assertEquals("a.jpg, selected", tileDescription(entry("a.jpg", EntryType.FILE), true))
        assertEquals("DCIM, folder", tileDescription(entry("DCIM", EntryType.DIRECTORY), false))
        assertEquals("DCIM, folder, selected", tileDescription(entry("DCIM", EntryType.DIRECTORY), true))
        assertEquals("d, link", tileDescription(entry("d", EntryType.SYMLINK, targetType = EntryType.DIRECTORY), false))
        assertEquals("bad\\nname", tileDescription(entry("bad\nname", EntryType.FILE), false))
    }

    @Test fun kinds() {
        assertEquals(FileKind.DIRECTORY, FileKinds.of(entry("DCIM", EntryType.DIRECTORY)))
        assertEquals(FileKind.SYMLINK, FileKinds.of(entry("d", EntryType.SYMLINK, targetType = EntryType.DIRECTORY)))
        assertEquals(FileKind.IMAGE, FileKinds.of(entry("A.JPG", EntryType.FILE)))
        assertEquals(FileKind.IMAGE, FileKinds.of(entry("blob", EntryType.FILE, mime = "image/webp")))
        assertEquals(FileKind.VIDEO, FileKinds.of(entry("v.mkv", EntryType.FILE)))
        assertEquals(FileKind.AUDIO, FileKinds.of(entry("s.flac", EntryType.FILE)))
        assertEquals(FileKind.PDF, FileKinds.of(entry("d.pdf", EntryType.FILE)))
        assertEquals(FileKind.APK, FileKinds.of(entry("app.apk", EntryType.FILE)))
        assertEquals(FileKind.ARCHIVE, FileKinds.of(entry("x.tar.gz", EntryType.FILE)))
        assertEquals(FileKind.TEXT, FileKinds.of(entry("notes.md", EntryType.FILE)))
        assertEquals(FileKind.OTHER, FileKinds.of(entry(".bashrc", EntryType.FILE)))
        assertEquals("", FileKinds.label(entry("DCIM", EntryType.DIRECTORY), FileKind.DIRECTORY))
        assertEquals("link", FileKinds.label(entry("l", EntryType.SYMLINK), FileKind.SYMLINK))
        assertEquals("jpeg", FileKinds.label(entry("a.JPEG", EntryType.FILE), FileKind.IMAGE))
        assertEquals("prope", FileKinds.label(entry("gradle.properties", EntryType.FILE), FileKind.TEXT))
    }
}
