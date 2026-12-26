// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ExecutionException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException

class ErrorTextTest {
    /** Stands in for ErrnoException, whose fields are stubs on the JVM. */
    private class Numbered(val code: Int) : Exception("open failed")
    private val number = { e: Throwable -> (e as? Numbered)?.code }

    private fun local(errno: Int) = describe(IOException("raw text", Numbered(errno)), "x", null, number)

    @Test fun everyErrnoHasItsText() {
        val denied = "FileXplorer is not allowed to use \"x\". Check Storage access in Settings."
        val full = "There is not enough free space for \"x\". Free up space and try again."
        val unsupported = "This location does not support this for \"x\"."
        val inUse = "\"x\" is in use. Close it and try again."
        val gone = "The storage that holds \"x\" is not available. Check that it is connected and try again."
        val expected = mapOf(
            Errno.EACCES to denied, Errno.EPERM to denied,
            Errno.EROFS to "This location is read-only. Choose another one.",
            Errno.ENOENT to "\"x\" no longer exists. Refresh to update the list.",
            Errno.EEXIST to "\"x\" already exists here. Choose another name.",
            Errno.ENOTEMPTY to "\"x\" is not empty. Check what is inside, then try again.",
            Errno.ENOTDIR to "\"x\" is not a folder. Refresh to update the list.",
            Errno.EISDIR to "\"x\" is a folder, not a file. Refresh to update the list.",
            Errno.ENOSPC to full, Errno.EDQUOT to full,
            Errno.EFBIG to "\"x\" is too large for this location. Choose another one.",
            Errno.EINVAL to "This location does not accept this for \"x\". Check the name and try again.",
            Errno.ENAMETOOLONG to "The name of \"x\" is too long for this location. Choose a shorter one.",
            Errno.ENOSYS to unsupported, Errno.EOPNOTSUPP to unsupported, Errno.EXDEV to unsupported,
            Errno.ENXIO to "\"x\" is not a regular file, so it cannot be opened.",
            Errno.ELOOP to "\"x\" is a link that cannot be followed.",
            Errno.EBUSY to inUse, Errno.ETXTBSY to inUse,
            Errno.EIO to "The storage reported an error while using \"x\". Check the storage and try again.",
            Errno.ENODEV to gone, Errno.ENOTCONN to gone,
            9999 to "Could not finish this with \"x\". Try again.",
        )
        for ((errno, text) in expected) assertEquals("errno $errno", text, local(errno))
    }

    @Test fun callersKeepTheErrorTheyBranchOn() {
        val expected = mapOf(
            Errno.ENOENT to FsError.NOT_FOUND, Errno.EACCES to FsError.ACCESS_DENIED, Errno.EPERM to FsError.ACCESS_DENIED,
            Errno.EROFS to FsError.ACCESS_DENIED, Errno.EEXIST to FsError.EXISTS, Errno.ENOTEMPTY to FsError.NOT_EMPTY,
            Errno.ENOTDIR to FsError.NOT_DIRECTORY, Errno.EISDIR to FsError.IS_DIRECTORY, Errno.EINVAL to FsError.INVALID,
            Errno.ENAMETOOLONG to FsError.INVALID, Errno.ENOSYS to FsError.UNSUPPORTED, Errno.EOPNOTSUPP to FsError.UNSUPPORTED,
            Errno.EXDEV to FsError.UNSUPPORTED, Errno.ENOSPC to FsError.IO, Errno.EIO to FsError.IO, Errno.ELOOP to FsError.IO,
        )
        for ((errno, error) in expected) assertEquals("errno $errno", error, errnoFailure(errno)?.error)
    }

    @Test fun networkFailures() {
        fun text(e: Throwable) = errorText(e, "x", "nas")
        assertEquals("Cannot find nas. Check the address and your network.", text(UnknownHostException("nas")))
        assertEquals("Cannot reach nas. It may be off or blocked.", text(ConnectException("failed to connect")))
        assertEquals("Cannot reach nas. It may be off or blocked.", text(NoRouteToHostException()))
        assertEquals("The connection to nas was lost. Check your network and retry.", text(SocketException("Connection reset")))
        assertEquals("nas did not answer in time. Retry, or check that the server is running.", text(SocketTimeoutException()))
        val tls = "A secure connection to nas could not be set up. Check the address and the server's certificate."
        assertEquals(tls, text(SSLException("alert")))
        assertEquals(tls, text(SSLHandshakeException("alert")))
        // Android gives socket errors an errno cause. It must not read as a storage problem.
        val refused = ConnectException("failed").apply { initCause(Numbered(Errno.EACCES)) }
        assertEquals("Cannot reach nas. It may be off or blocked.", describe(refused, "x", "nas", number))
    }

    @Test fun serverTexts() {
        fun text(f: Failure) = f.text("x", "nas")
        assertEquals("Your account on nas is not allowed to do this with \"x\".", text(Failure.DENIED))
        assertEquals("nas is out of space. Free up space there and try again.", text(Failure.FULL))
        assertEquals("nas did not accept the user name or password. Check them in the connection settings.", text(Failure.SIGN_IN))
        assertEquals("The server could not do this because \"x\" or the place that holds it changed. Refresh and try again.",
            text(Failure.CONFLICT))
        assertEquals("nas had a problem of its own. Try again later.", text(Failure.SERVER_FAULT))
        assertEquals("nas refused to do this with \"x\". Refresh and try again.", text(Failure.REFUSED))
        assertEquals("\"x\" is in use on nas. Close it there and try again.", text(Failure.IN_USE))
        assertEquals("nas does not support this for \"x\".", text(Failure.UNSUPPORTED))
        assertEquals("The server is out of space. Free up space there and try again.", Failure.FULL.text("x", THE_SERVER))
    }

    @Test fun archiveAndSizeTexts() {
        assertEquals("\"a.zip\" is damaged or incomplete. Copy or download it again.", Failure.ARCHIVE_DAMAGED.text("a.zip"))
        assertTrue(Failure.ARCHIVE_UNSUPPORTED.text("a.rar").contains("TAR.BZ2"))
        assertEquals("\"x\" is too large to open here (limit 8 MiB).", tooLargeText("x", "8 MiB"))
        val password = FsException(FsError.AUTH, "That password is wrong. Try again.", IOException("CRC"))
        assertEquals("That password is wrong. Try again.", errorText(password, "a.zip"))
    }

    @Test fun nothingInternalInAnyText() {
        val internal = Regex("""\bnull\b|Exception|\bE[A-Z]{3,}\b|STATUS_|HTTP|errno|SMB|[Dd]irectory""")
        for (failure in Failure.entries) for (host in listOf(null, THE_SERVER, "nas")) for (name in listOf("x", "")) {
            val text = failure.text(name, host)
            assertFalse("$failure: $text", internal.containsMatchIn(text))
            assertTrue("$failure: $text", text.endsWith(".") && (text[0].isUpperCase() || text[0] == '"' || text.startsWith("nas")))
            assertFalse("$failure claims too much: $text", "unchanged" in text)
            assertFalse(failure.short.endsWith("."))
        }
    }

    @Test fun missingMessagesNeverShowNullOrAClassName() {
        for (e in listOf(IOException(), RuntimeException(), IOException(null as String?), Error(), ExecutionException(IOException()))) {
            assertEquals("Could not finish this with \"x\". Try again.", errorText(e, "x"))
            assertEquals("Something went wrong", shortErrorText(e))
        }
        assertEquals("Could not finish this with this item. Try again.", errorText(IOException(), ""))
    }

    @Test fun rawMessagesStayOut() {
        val e = IllegalStateException("java.util.zip.ZipException at /storage/secret")
        assertFalse("secret" in errorText(e, "x"))
        assertFalse("secret" in asFsException(e, "x").userMessage)
    }

    @Test fun textFromAnotherProcessIsRecognised() {
        val e = IOException("write failed: ENOSPC (No space left on device)")
        assertEquals(Failure.FULL.text("x"), errorText(e, "x"))
        assertEquals(Failure.FULL.text("x"), errorText(RuntimeException("wrapped", e), "x"))
        assertEquals(Failure.READ_ONLY.text("x"), errorText(IOException("Read-only file system"), "x"))
        // A file name is not a report from the system.
        assertEquals(Failure.OTHER.text("x"), errorText(IOException("Cannot copy ENOSPC (1).txt"), "x"))
    }

    @Test fun aFullDeviceIsRecognised() {
        val device = File("/dev/full")
        assumeTrue(device.exists())
        val e = assertThrows(IOException::class.java) { FileOutputStream(device).use { it.write(1) } }
        assertEquals(Failure.FULL.text("x"), errorText(e, "x"))
    }

    @Test fun javaFileExceptions() {
        assertEquals(Failure.GONE.text("x"), errorText(java.nio.file.NoSuchFileException("/p/x"), "x"))
        assertEquals(Failure.DENIED.text("x"), errorText(java.nio.file.AccessDeniedException("/p/x"), "x"))
        assertEquals(Failure.EXISTS.text("x"), errorText(java.nio.file.FileAlreadyExistsException("/p/x"), "x"))
        assertEquals(Failure.NOT_EMPTY.text("x"), errorText(java.nio.file.DirectoryNotEmptyException("/p/x"), "x"))
        assertEquals(Failure.FULL.text("x"),
            errorText(java.nio.file.FileSystemException("/p/x", null, "No space left on device"), "x"))
    }

    @Test fun safetyTextAlwaysWins() {
        val safety = "Restoration incomplete. Check a.txt and backup .fx-backup-1"
        val full = IOException("write failed: ENOSPC (No space left on device)")
        val own = FsException(FsError.IO, safety, full)
        for (e in listOf(own, IOException(own), ExecutionException(RuntimeException(own)), ExplainedException(safety, full))) {
            assertEquals(safety, errorText(e, "a.txt"))
            assertEquals(safety, shortErrorText(e))
            assertEquals(safety, asFsException(e, "a.txt").userMessage)
        }
        assertSame(own, asFsException(own, "a.txt"))
        assertEquals(FsError.EXISTS, asFsException(IOException(FsException(FsError.EXISTS, "taken")), "x").error)
    }

    @Test fun sharedWordingHasAShortForm() {
        assertEquals("Not enough free space", shortErrorText(IOException("write failed: ENOSPC (No space left on device)")))
        assertEquals("No longer exists", shortErrorText(FsException(Failure.GONE, "x")))
        assertEquals("Connection lost", shortErrorText(IOException(SocketException("reset"))))
    }

    @Test fun convertingKeepsTheCause() {
        val raw = IOException("write failed: EACCES (Permission denied)")
        val e = asFsException(raw, "x")
        assertEquals(FsError.ACCESS_DENIED, e.error)
        assertSame(raw, e.cause)
    }

    @Test fun controlCharactersInNamesAreShown() {
        assertTrue(Failure.GONE.text("a\nb").startsWith("\"a\\nb\""))
    }

    @Test fun theLogNamesCodesButNoPathsOrMessages() {
        val raw = IOException("/storage/private: password=1", Numbered(28))
        val line = causeSummary(FsException(FsError.IO, "Check /storage/private", raw), number)!!
        assertTrue(line, "errno 28" in line && "IOException" in line)
        assertFalse(line, "private" in line || "password" in line)
        assertTrue("STATUS_DISK_FULL" in causeSummary(IOException("STATUS_DISK_FULL (0xc000007f): \\\\nas\\private"))!!)
        assertTrue("HTTP 500" in causeSummary(IOException("HTTP 500"))!!)
        assertNull(causeSummary(FsException(FsError.IO, "Written by the app")))
    }

    @Test fun openFailuresKeepTheirCause() {
        assertEquals(Failure.DENIED, openFailure(Errno.EACCES, exists = true))
        // The lookup fails too when a parent is closed to the app. That does not mean "gone".
        assertEquals(Failure.DENIED, openFailure(Errno.EACCES, exists = false))
        assertEquals(Failure.FULL, openFailure(Errno.ENOSPC, exists = false, creating = true))
        assertEquals(Failure.READ_ONLY, openFailure(Errno.EROFS, exists = true))
        assertEquals(Failure.STORAGE, openFailure(Errno.EIO, exists = true))
        assertEquals(Failure.LINK_LOOP, openFailure(Errno.ELOOP, exists = true))
        assertEquals(Failure.SPECIAL_FILE, openFailure(Errno.ENXIO, exists = true))
        assertEquals(Failure.GONE, openFailure(Errno.ENOENT, exists = false))
        assertEquals(Failure.PLACE_GONE, openFailure(Errno.ENOENT, exists = false, creating = true))
        assertEquals(Failure.BROKEN_LINK, openFailure(Errno.ENOENT, exists = true))
        assertEquals(Failure.OTHER, openFailure(24, exists = true))
        assertEquals(Failure.OTHER, openFailure(null, exists = true))
        assertEquals(Failure.GONE, openFailure(null, exists = false))
    }

    @Test fun aRejectedProviderCallIsNotProofThatADocumentIsGone() {
        assertEquals(Failure.PROVIDER, documentFailure(IllegalArgumentException("Unsupported Uri")))
        assertEquals(Failure.PROVIDER, documentFailure(IllegalArgumentException()))
        assertEquals(Failure.PROVIDER, documentFailure(IllegalStateException("Failed to delete /storage/x")))
        assertEquals(Failure.PROVIDER, documentFailure(FileNotFoundException("Dead content provider: content://a")))
        assertEquals(FsError.IO, Failure.PROVIDER.error)
        assertEquals(Failure.DENIED, documentFailure(SecurityException("revoked")))
        assertEquals(Failure.UNSUPPORTED, documentFailure(UnsupportedOperationException("Rename not supported")))
        assertEquals(Failure.DENIED, documentFailure(FileNotFoundException("open failed: EACCES (Permission denied)")))
    }

    @Test fun aDeletedDocumentIsStillReportedAsGone() {
        assertEquals(Failure.GONE, documentFailure(FileNotFoundException("Missing file for primary:x")))
        // Jobs and the editor rely on NOT_FOUND here.
        assertEquals(Failure.GONE, documentFailure(IllegalArgumentException(
            "Failed to determine if primary:a/x is child of primary:a: java.io.FileNotFoundException: Missing file for primary:a/x")))
    }

    private fun listing(
        unread: Boolean = false, loading: Boolean = false, failed: Boolean = false, error: String? = null, info: String? = null,
    ) = documentListing(emptyList(), unread, loading, failed, error, info)

    @Test fun providerNotesTellLoadingFromFailed() {
        val loading = listing(loading = true)
        assertFalse(loading.complete)
        assertEquals("The provider is still loading. Refresh to see more.", loading.note)
        val failed = listing(failed = true, error = "Quota\nreached")
        assertFalse(failed.complete)
        assertEquals("The provider reported a problem: Quota reached.", failed.note)
        assertEquals("The provider reported a problem. Refresh to try again.", listing(failed = true).note)
        assertEquals("The provider reported a problem. Refresh to try again.", listing(failed = true, error = "  ").note)
        assertFalse(listing(unread = true).complete)
        assertEquals("Some entries could not be read.", listing(unread = true).note)
    }

    @Test fun aProviderRemarkDoesNotMakeAListingIncomplete() {
        val remark = listing(info = "Showing recent files!")
        assertTrue(remark.complete)
        assertEquals("The provider says: Showing recent files!", remark.note)
        assertTrue(listing().complete)
        assertNull(listing().note)
    }
}
