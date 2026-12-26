// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * [FdIo] against real special files in the app's private storage. A FIFO without a writer blocks
 * a plain open forever, so every test has a timeout. In the debug-only test source set because it
 * calls app internals, which the minified smoke app renames.
 */
class FdIoDeviceTest {
    private val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "fdio-test")
    private val regular get() = File(dir, "regular")
    private val fifo get() = File(dir, "fifo")
    private val link get() = File(dir, "link")
    private val flags = OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW

    @Before fun create() {
        remove()
        assertTrue(dir.mkdirs())
        regular.writeText("hello")
        Os.mkfifo(fifo.path, OsConstants.S_IRUSR or OsConstants.S_IWUSR)
        Os.symlink(regular.path, link.path)
    }

    /** By name: nothing here may open the FIFO or follow the link. */
    @After fun remove() {
        listOf(regular, fifo, link, dir).forEach { it.delete() }
    }

    @Test(timeout = TIMEOUT_MS) fun aRegularFileOpensAndReads() {
        val opened = FdIo.local.openRegular(regular.path)
        assertNotNull(opened)
        opened!!.use { assertArrayEquals("hello".toByteArray(), it.readHead()) }
    }

    @Test(timeout = TIMEOUT_MS) fun aFifoIsRefusedWithoutBlocking() = assertNull(FdIo.local.openRegular(fifo.path))

    @Test(timeout = TIMEOUT_MS) fun aSymlinkToARegularFileIsRefused() = assertNull(FdIo.local.openRegular(link.path))

    @Test(timeout = TIMEOUT_MS) fun aDeviceIsRefused() = assertNull(FdIo.local.openRegular(DEVICE))

    /**
     * [FdIo.local] looks at the path before it opens it, which already refuses all of these. This
     * is the gate behind that look, for a file swapped in between: the same flags, then fstat.
     */
    @Test(timeout = TIMEOUT_MS) fun theOpenAndDescriptorCheckAloneRefuseThemToo() {
        assertTrue(isRegularOnceOpen(regular.path))
        assertFalse(isRegularOnceOpen(fifo.path))
        assertFalse(isRegularOnceOpen(DEVICE))
        val refused = assertThrows(ErrnoException::class.java) { isRegularOnceOpen(link.path) }
        assertEquals(OsConstants.ELOOP, refused.errno)
    }

    private fun isRegularOnceOpen(path: String): Boolean {
        val fd = Os.open(path, flags, 0)
        try { return FdIo.isRegular(fd) } finally { Os.close(fd) }
    }

    private companion object {
        const val TIMEOUT_MS = 5_000L
        const val DEVICE = "/dev/zero"
    }
}
