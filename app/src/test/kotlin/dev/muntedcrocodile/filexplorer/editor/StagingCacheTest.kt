// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.archive.TarFixtures
import dev.muntedcrocodile.filexplorer.archive.TestEnv
import dev.muntedcrocodile.filexplorer.archive.loc
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class StagingCacheTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun coalescePinAndClearEvenDuringCopy() = runBlocking {
        val root = tmp.newFolder()
        var time = System.currentTimeMillis()
        val cache = StagingCache(root, 32) { time }
        val first = cache.Batch()
        val second = cache.Batch()
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val writer = async(Dispatchers.IO) {
            first.stage("v1", "same", 4) {
                entered.countDown()
                assertTrue(resume.await(10, TimeUnit.SECONDS))
                "data".byteInputStream()
            }
        }
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        val part = root.walk().single { it.isFile }
        assertTrue(part.name.endsWith(".part"))
        val reader = async(start = CoroutineStart.UNDISPATCHED) {
            second.stage("v1", "same", 4) { error("duplicate copy") }
        }
        time += 2 * StagingCache.GRACE_MS
        assertEquals(0L, cache.sweep())
        assertTrue(part.exists())
        resume.countDown()
        val file = writer.await()
        assertEquals(file, reader.await())
        assertFalse(part.exists())
        first.finish(false)
        assertEquals(0L, cache.sweep())
        assertEquals("data", file.readText())
        second.finish(true)
        val next = cache.Batch()
        val newer = next.stage("v1", "same", 4) { "next".byteInputStream() }
        assertNotEquals(file, newer)
        assertEquals("data", file.readText())
        next.finish(false)
        assertFalse(newer.exists())
        val restarted = StagingCache(root, 32) { time }
        assertEquals(0L, restarted.sweep())
        time += StagingCache.GRACE_MS
        assertEquals(4L, restarted.sweep())
        assertFalse(file.exists())
    }

    @Test fun quotaGrowthAndDeclinedMultiShare() = runBlocking {
        val cache = StagingCache(tmp.newFolder(), 8)
        val batch = cache.Batch()
        val file = batch.stage("a", "../test", null) { "1234".byteInputStream() }
        assertEquals(".._test", file.name)
        for ((key, expected) in listOf("growth" to 2L, "unknown" to null, "large" to 6L)) {
            try {
                batch.stage(key, "name", expected) { "12345".byteInputStream() }
                fail("Must reject $key")
            } catch (_: IOException) {
                assertEquals(4L, cache.size())
            }
        }
        batch.finish(false)
        assertEquals(0L, cache.size())
    }

    @Test fun longNamesKeepTheirExtensionWithinTheByteLimit() = runBlocking {
        val cache = StagingCache(tmp.newFolder())
        val batch = cache.Batch()
        suspend fun staged(name: String) = batch.stage(null, name, 4) { "data".byteInputStream() }.name
        val ascii = "a".repeat(246) + ".pdf"
        assertEquals(ascii, staged(ascii))
        for (stem in listOf("報".repeat(200), "a" + "🦀".repeat(100), "é".repeat(140), "a".repeat(300))) {
            val name = staged("$stem.pdf")
            val bytes = name.toByteArray()
            assertTrue("${bytes.size}", bytes.size in 250..255)
            assertTrue(name, name.endsWith(".pdf"))
            // Nothing was cut inside a character.
            assertTrue(name, stem.startsWith(name.removeSuffix(".pdf")) && String(bytes) == name)
        }
        // Too long to be a file type, so it is shortened like the rest of the name.
        for (name in listOf("note." + "報".repeat(200), "." + "a".repeat(300))) {
            val short = staged(name)
            assertTrue(short, name.startsWith(short) && short.toByteArray().size in 250..255)
        }
        batch.finish(false)
    }

    @Test fun sameSizeDriftBeforeOrDuringCopyNeverPublishes() = runBlocking {
        val version = Opener.Version(Location.Local("/storage/file"), 4, 1, 2, 3, 4, 5, 6)
        assertNotNull(version.key)
        for (changed in listOf(version.copy(modified = 9), version.copy(ctimeNanos = 9),
            version.copy(inode = 9), version.copy(etag = "changed"), version.copy(mtimeNanos = 9), version.copy(changed = 9))) {
            for (failAt in 1..2) {
                val cache = StagingCache(tmp.newFolder())
                val batch = cache.Batch()
                var checks = 0
                try {
                    batch.stage(version.key, "file", 4, verify = {
                        version.verify(if (++checks == failAt) changed else version)
                    }) { "data".byteInputStream() }
                    fail("Must reject drift")
                } catch (_: IOException) {
                    assertEquals(failAt, checks)
                    assertEquals(0L, cache.size())
                } finally { batch.finish(false) }
            }
        }
    }

    @Test fun emptyCopiesCountAgainstActiveAndRetainedLimits() = runBlocking {
        val root = tmp.newFolder()
        val cache = StagingCache(root, maxFiles = 1)
        val first = cache.Batch()
        first.stage(null, "empty", 0) { "".byteInputStream() }
        suspend fun expectFull(cache: StagingCache) {
            val next = cache.Batch()
            try {
                next.stage(null, "more", null) { error("Quota must be checked before opening") }
                fail("Expected quota refusal")
            } catch (_: IOException) { /* expected */ }
            finally { next.finish(false) }
        }
        expectFull(cache)
        first.finish(true)
        expectFull(StagingCache(root, maxFiles = 1))
        assertEquals(1, root.list()!!.size)
        assertTrue(Opener.STAGING_NOTICE.contains("one hour"))
    }

    @Test fun strongRemoteValidatorsCoalesceOnlyTheSameRepresentation() = runBlocking {
        val version = Opener.Version(Location.Remote("server", "/file"), 4, null, null, null, null, etag = "\"a\"")
        assertNull(version.copy(etag = "W/\"a\"").key)
        assertNull(version.copy(etag = "\"a]\"").key)
        val batch = StagingCache(tmp.newFolder()).Batch()
        val first = batch.stage(version.key, "file", 4) { "data".byteInputStream() }
        assertEquals(first, batch.stage(version.key, "file", 4) { error("duplicate") })
        assertNotEquals(first, batch.stage(version.copy(etag = "\"b\"").key, "file", 4) { "next".byteInputStream() })
        batch.finish(false)
    }

    @Test fun nestedStageIsInvalidatedWhenTheOuterGenerationChanges() = runBlocking {
        val root = TestEnv.init()
        val staging = dev.muntedcrocodile.filexplorer.archive.ArchiveStaging
        val outer = root.resolve("outer.zip")
        val inner = Location.Archive(outer.loc(), "inner.tar")
        val member = Location.Archive(inner, "note.txt")
        fun write(value: String) {
            val nested = root.resolve("nested.tar")
            TarFixtures.write(nested) { it.file("note.txt", value.toByteArray()) }
            val fresh = root.resolve("new.zip")
            java.util.zip.ZipOutputStream(java.nio.file.Files.newOutputStream(fresh)).use {
                it.putNextEntry(java.util.zip.ZipEntry("inner.tar").apply { time = 1_700_000_000_000L })
                it.write(java.nio.file.Files.readAllBytes(nested))
                it.closeEntry()
            }
            java.nio.file.Files.move(fresh, outer, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
        try {
            write("first")
            staging.stage(staging.needed(member)!!)
            val before = staging.resolve(inner).use { it.generation }
            staging.init(root.resolve("staging").toFile())
            assertNull(staging.needed(member))
            write("other")
            assertNotNull(staging.needed(member))
            val stale = assertThrows(dev.muntedcrocodile.filexplorer.fs.FsException::class.java) { staging.resolve(inner).close() }
            assertNotNull(dev.muntedcrocodile.filexplorer.archive.ArchiveErrors.stagingNeeded(stale))
            staging.stage(staging.needed(member)!!)
            val after = staging.resolve(inner).use { it.generation }
            assertEquals(before.source.copy(containing = after.source.containing), after.source)
            assertNotEquals(before.source.containing, after.source.containing)
            val archive = dev.muntedcrocodile.filexplorer.archive.ArchiveFileSystem
            assertEquals("other", archive.openInput(member).bufferedReader().use { it.readText() })
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun weakVersionsGetIndependentCopies() = runBlocking {
        val weak = Opener.Version(Location.Remote("server", "/file"), 4, 1234, null, null, null)
        assertNull(weak.key)
        val batch = StagingCache(tmp.newFolder()).Batch()
        val a = batch.stage(weak.key, "file", 4) { "data".byteInputStream() }
        val b = batch.stage(weak.key, "file", 4) { "next".byteInputStream() }
        assertNotEquals(a, b)
        assertEquals("data", a.readText())
        assertEquals("next", b.readText())
        batch.finish(false)
    }

    @Test fun archiveLinkConsentAndCopyUseResolvedTarget() = runBlocking {
        val root = TestEnv.init()
        val tar = root.resolve("links.tar")
        val batch = StagingCache(tmp.newFolder()).Batch()
        try {
            TarFixtures.write(tar) {
                it.file("target.txt", "payload".toByteArray())
                it.symlink("link", "target.txt")
                it.symlink("unsafe", "../outside")
            }
            val link = Location.Archive(tar.loc(), "link")
            var resolved = ""
            var asked = false
            val file = Opener.stage(link, 1, Opener.StageConsent { name, size ->
                asked = true
                assertEquals("target.txt", name)
                assertEquals(7L, size)
                true
            }, batch) { resolved = it }
            assertEquals("target.txt", resolved)
            assertTrue(asked)
            assertEquals("target.txt", file!!.name)
            assertEquals("payload", file.readText())
            assertEquals(file, Opener.stage(link.copy(path = "target.txt"), 10, Opener.StageConsent { _, _ -> true }, batch))
            assertThrows(dev.muntedcrocodile.filexplorer.fs.FsException::class.java) {
                Opener.sourceVersion(link.copy(path = "unsafe"))
            }
            Unit
        } finally {
            batch.finish(false)
            root.toFile().deleteRecursively()
        }
    }

    @Test fun swappingTheContainerWithIdenticalMemberMetadataDuringConsentAbortsStaging() = runBlocking {
        val root = TestEnv.init()
        val tar = root.resolve("change.tar")
        val cache = StagingCache(tmp.newFolder())
        val batch = cache.Batch()
        try {
            // Pin member times: a second boundary between the writes would change member metadata.
            val memberTime = java.util.Date(1_700_000_000_000L)
            TarFixtures.write(tar) { it.file("same.txt", "before".toByteArray(), memberTime) }
            val member = Location.Archive(tar.loc(), "same.txt")
            val before = Opener.sourceVersion(member)
            try {
                Opener.stage(member, 1, Opener.StageConsent { _, _ ->
                    val next = root.resolve("next.tar")
                    TarFixtures.write(next) { it.file("same.txt", "after!".toByteArray(), memberTime) }
                    java.nio.file.Files.setLastModifiedTime(next, java.nio.file.Files.getLastModifiedTime(tar))
                    java.nio.file.Files.move(next, tar, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    true
                }, batch)
                fail("Changed container")
            } catch (_: IOException) {
                val after = Opener.sourceVersion(member)
                assertEquals(before.copy(container = after.container), after)
                assertNotEquals(before.container, after.container)
                assertEquals(0L, cache.size())
            }
        } finally {
            batch.finish(false)
            root.toFile().deleteRecursively()
        }
    }

    @Test fun inPlaceRewritePreservingSizeAndMtimeInvalidatesIndexAndMemberStream() {
        val root = TestEnv.init()
        val archive = dev.muntedcrocodile.filexplorer.archive.ArchiveFileSystem
        val tar = root.resolve("inplace.tar")
        try {
            TarFixtures.write(tar) { it.file("first.txt", "before".toByteArray()) }
            val original = Location.Archive(tar.loc(), "first.txt")
            val version = Opener.sourceVersion(original)
            val stream = archive.openInput(original)
            val mtime = java.nio.file.Files.getLastModifiedTime(tar)
            val replacement = root.resolve("new.tar")
            TarFixtures.write(replacement) { it.file("other.txt", "after!".toByteArray()) }
            // File times move in steps of some milliseconds. Two writes in one step look the same.
            val changed = java.nio.file.Files.getAttribute(tar, "unix:ctime")
            do {
                java.nio.file.Files.write(tar, java.nio.file.Files.readAllBytes(replacement))
                java.nio.file.Files.setLastModifiedTime(tar, mtime)
            } while (java.nio.file.Files.getAttribute(tar, "unix:ctime") == changed)
            val after = archive.open(tar.loc()).use { it.source.generation }
            assertEquals(version.container!!.copy(changedNanos = after.changedNanos), after)
            assertNotEquals(version.container, after)
            assertThrows(dev.muntedcrocodile.filexplorer.fs.FsException::class.java) { stream.close() }
            assertThrows(dev.muntedcrocodile.filexplorer.fs.FsException::class.java) { archive.stat(original) }
            assertEquals("after!", archive.openInput(original.copy(path = "other.txt")).use { String(it.readBytes()) })
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun onlyPublicResolvedPathsCanBeStaged() {
        assertTrue(Opener.allowedLocal("/storage/emulated/0/Download/image.png"))
        assertFalse(Opener.allowedLocal("/data/user/0/app/files/drafts/private"))
        assertFalse(Opener.allowedLocal("/proc/self/fd/4"))
        assertFalse(Opener.allowedLocal("/storage/emulated/0/Android/data/app/private"))
    }
}
