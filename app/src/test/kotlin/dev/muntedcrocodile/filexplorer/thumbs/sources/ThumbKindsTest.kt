// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ThumbKindsTest {
    @Test fun everyListedExtensionClassifies() {
        val table = mapOf(
            ThumbKind.IMAGE to "jpg jpeg png webp gif heic heif avif bmp",
            ThumbKind.VIDEO to "mp4 m4v mkv webm mov 3gp",
            ThumbKind.PDF to "pdf",
            ThumbKind.APK to "apk",
            ThumbKind.TEXT to "txt md log csv tsv json xml yaml yml toml ini conf kt kts java c h cpp py sh js ts html css sql gradle properties",
            ThumbKind.AUDIO to "mp3 flac m4a ogg opus wav",
        )
        for ((kind, exts) in table) for (ext in exts.split(' ')) {
            assertEquals("file.$ext", kind, ThumbKinds.classify("file.$ext"))
        }
    }

    @Test fun extensionsAreCaseInsensitive() {
        assertEquals(ThumbKind.IMAGE, ThumbKinds.classify("IMG_0001.JPG"))
        assertEquals(ThumbKind.PDF, ThumbKinds.classify("Report.Pdf"))
        assertEquals(ThumbKind.TEXT, ThumbKinds.classify("README.MD"))
    }

    @Test fun dotfilesHaveNoExtension() {
        assertNull(ThumbKinds.classify(".bashrc"))
        assertNull(ThumbKinds.classify(".png"))
        assertEquals(ThumbKind.IMAGE, ThumbKinds.classify(".hidden.png"))
        assertNull(ThumbKinds.extensionOf(".gitignore"))
    }

    @Test fun noExtensionOrTrailingDotSkips() {
        assertNull(ThumbKinds.classify("Makefile"))
        assertNull(ThumbKinds.classify("photo."))
        assertNull(ThumbKinds.extensionOf("photo."))
        assertNull(ThumbKinds.classify(""))
    }

    @Test fun doubleExtensionsUseTheLastOne() {
        assertNull(ThumbKinds.classify("backup.tar.gz"))
        assertNull(ThumbKinds.classify("backup.tar.gz", "application/gzip"))
        assertNull(ThumbKinds.classify("notes.txt.zip"))
        assertEquals(ThumbKind.IMAGE, ThumbKinds.classify("photo.tar.png"))
    }

    @Test fun unlistedTypesSkip() {
        for (n in listOf("a.zip", "a.7z", "a.docx", "a.iso", "a.svg", "a.exe")) assertNull(n, ThumbKinds.classify(n))
        assertNull(ThumbKinds.classify("a.svg", "image/svg+xml"))
    }

    @Test fun mimeTypeClassifiesMissingOrUnknownExtensions() {
        assertEquals(ThumbKind.IMAGE, ThumbKinds.classify("IMG_20240101", "image/jpeg"))
        assertEquals(ThumbKind.VIDEO, ThumbKinds.classify("clip", "video/mp4"))
        assertEquals(ThumbKind.PDF, ThumbKinds.classify("scan.bin", "application/pdf"))
        assertEquals(ThumbKind.APK, ThumbKinds.classify("app", "application/vnd.android.package-archive"))
        assertEquals(ThumbKind.TEXT, ThumbKinds.classify("Makefile", "text/x-makefile"))
        assertEquals(ThumbKind.AUDIO, ThumbKinds.classify("track", "Audio/MPEG; charset=binary"))
        assertNull(ThumbKinds.classify("blob", "application/octet-stream"))
        assertNull(ThumbKinds.classify("blob", ""))
    }

    @Test fun mimeTypeBreaksTiesOnlyForAmbiguousExtensions() {
        assertEquals(ThumbKind.TEXT, ThumbKinds.classify("main.ts"))
        assertEquals(ThumbKind.TEXT, ThumbKinds.classify("main.ts", "text/typescript"))
        assertEquals(ThumbKind.VIDEO, ThumbKinds.classify("stream.ts", "video/mp2t"))
        assertEquals(ThumbKind.VIDEO, ThumbKinds.classify("clip.ogg", "video/ogg"))
        assertEquals(ThumbKind.AUDIO, ThumbKinds.classify("voice.3gp", "audio/3gpp"))
        // Unambiguous extensions win over a disagreeing provider MIME type.
        assertEquals(ThumbKind.IMAGE, ThumbKinds.classify("photo.jpg", "application/octet-stream"))
        assertEquals(ThumbKind.PDF, ThumbKinds.classify("doc.pdf", "text/plain"))
    }
}
