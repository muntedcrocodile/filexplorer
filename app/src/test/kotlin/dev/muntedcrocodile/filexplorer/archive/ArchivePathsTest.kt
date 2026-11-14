// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchivePathsTest {
    private fun safe(raw: String) = (ArchivePaths.normalize(raw) as MemberPath.Safe).path

    @Test fun normalizesHarmlessForms() {
        assertEquals("a/b.txt", safe("a/b.txt"))
        assertEquals("a/b.txt", safe("./a/./b.txt"))
        assertEquals("a/b", safe("a//b/"))
        assertEquals("dir", safe("dir/"))
        assertEquals(MemberPath.Root, ArchivePaths.normalize("./"))
        assertEquals(MemberPath.Root, ArchivePaths.normalize(""))
        assertEquals(MemberPath.Root, ArchivePaths.normalize("/"))
        // Backslashes are ordinary name characters on Android, never separators.
        assertEquals("..\\evil", safe("..\\evil"))
    }

    @Test fun rejectsTraversal() {
        listOf("../x", "a/../../x", "a/../b", "..", "a/..", "./../x").forEach {
            assertTrue(it, ArchivePaths.normalize(it) is MemberPath.Unsafe)
        }
    }

    @Test fun rejectsAbsoluteAndNul() {
        listOf("/etc/passwd", "//etc/x", "/../x", "a\u0000b").forEach {
            assertTrue(it, ArchivePaths.normalize(it) is MemberPath.Unsafe)
        }
    }

    @Test fun linkTargetsMustStayInside() {
        assertNull(ArchivePaths.linkEscape("a/link", "b.txt"))
        assertNull(ArchivePaths.linkEscape("a/link", "../top.txt"))
        assertNull(ArchivePaths.linkEscape("a/b/link", "../../x"))
        assertNull(ArchivePaths.linkEscape("link", "."))
        assertNotNull(ArchivePaths.linkEscape("link", ".."))
        assertNotNull(ArchivePaths.linkEscape("a/link", "../../x"))
        assertNotNull(ArchivePaths.linkEscape("a/link", "b/../../../x"))
        assertNotNull(ArchivePaths.linkEscape("link", "/etc/passwd"))
        assertNotNull(ArchivePaths.linkEscape("link", ""))
    }

    @Test fun resolvesInsideTargets() {
        assertEquals("top.txt", ArchivePaths.resolveInside("a/link", "../top.txt"))
        assertEquals("a/b", ArchivePaths.resolveInside("a/link", "./b"))
        assertNull(ArchivePaths.resolveInside("a/link", "../../x"))
    }

    @Test fun selectionContainment() {
        assertTrue(ArchivePaths.isWithin("a/b", "a"))
        assertTrue(ArchivePaths.isWithin("a", "a"))
        assertTrue(!ArchivePaths.isWithin("ab", "a"))
        assertTrue(ArchivePaths.isWithin("x", ""))
    }

    @Test fun namesAndExtensions() {
        assertEquals("photos", ArchiveFormat.baseName("photos.tar.gz"))
        assertEquals(ArchiveFormat.TAR_XZ, ArchiveFormat.byName("a.TXZ"))
        assertNull(ArchiveFormat.byName(".zip"))
        assertEquals("photos" to ".tar.gz", DestinationOps.splitExtension("photos.tar.gz"))
        assertEquals(".bashrc" to "", DestinationOps.splitExtension(".bashrc"))
        assertEquals("notes" to ".txt", DestinationOps.splitExtension("notes.txt"))
    }
}
