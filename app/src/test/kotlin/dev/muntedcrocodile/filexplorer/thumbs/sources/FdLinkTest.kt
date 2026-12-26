// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** The platform caches APK resources by path, so every decode needs its own path to its descriptor. */
class FdLinkTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun aReusedDescriptorNumberGetsADifferentPathEachTime() {
        val paths = (0 until 4096).map { AndroidThumbDecoders.fdLink(57, it) }
        assertEquals(4096, paths.toSet().size)
        // What the platform sees after passing the path through File is still distinct.
        assertEquals(paths, paths.map { File(it).absolutePath })
        // Another descriptor never shares a path, and an overflowing counter stays valid.
        assertEquals(8192, (paths + (0 until 4096).map { AndroidThumbDecoders.fdLink(5, it) }).toSet().size)
        assertEquals(AndroidThumbDecoders.fdLink(57, 4095), AndroidThumbDecoders.fdLink(57, -1))
    }

    @Test fun everyPathOpensThatDescriptorsFile() {
        val fds = File("/proc/self/fd")
        assumeTrue(fds.isDirectory)
        val file = tmp.newFile("a.apk").apply { writeText("this one") }
        file.inputStream().use {
            val real = file.toPath().toRealPath()
            val fd = fds.list().orEmpty().first { name ->
                // The listing's own descriptor is already closed again.
                runCatching { Files.readSymbolicLink(File(fds, name).toPath()) == real }.getOrDefault(false)
            }.toInt()
            for (serial in listOf(0, 1, 2, 1365, 2730, 4095)) {
                assertEquals("this one", File(AndroidThumbDecoders.fdLink(fd, serial)).readText())
            }
        }
    }
}
