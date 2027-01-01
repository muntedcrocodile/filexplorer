// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb.SMB1NotSupportedException
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import dev.muntedcrocodile.filexplorer.fs.Failure
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import net.schmizz.sshj.Config
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SecurityProfile
import net.schmizz.sshj.connection.ConnectionException
import net.schmizz.sshj.sftp.Response.StatusCode
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.transport.TransportException
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeoutException
import com.hierynomus.protocol.transport.TransportException as SmbTransportException

class RemoteErrorTextTest {
    private val conn = Connection("c", Protocol.SFTP, "label", "nas", username = "me")

    @Test fun changedKeyMessageNamesTheRealButton() {
        val text = Ssh.changedKeyText(TrustedHostKey("ssh-ed25519", "SHA256:old"), TrustedHostKey("ssh-ed25519", "SHA256:new"))
        assertTrue(text, "\"${Ssh.FORGET_SERVER_KEY}\"" in text)
        assertTrue(text, "SHA256:old" in text && "SHA256:new" in text && "intercepting" in text)
        assertTrue(text, text.endsWith("Otherwise do not connect."))
    }

    /** The exception SSHJ itself raises when the two sides share no key exchange. */
    private fun negotiationFailure(): Throwable {
        Ssh.ensureCrypto()
        val old = DefaultConfig(SecurityProfile.LEGACY)
        old.setKeyExchangeFactories(old.keyExchangeFactories.filter { "sha1" in it.name })
        assertTrue(old.keyExchangeFactories.isNotEmpty())
        val type = Class.forName("net.schmizz.sshj.transport.Proposal")
        val create = type.getConstructor(Config::class.java, List::class.java, Boolean::class.javaPrimitiveType)
        create.isAccessible = true
        val negotiate = type.getMethod("negotiate", type)
        negotiate.isAccessible = true
        val ours = create.newInstance(Ssh.config(), emptyList<String>(), true)
        val theirs = create.newInstance(old, emptyList<String>(), false)
        return assertThrows(InvocationTargetException::class.java) { negotiate.invoke(ours, theirs) }.cause!!
    }

    @Test fun anOutdatedSshServerIsNotALostConnection() {
        val e = Ssh.networkError(conn, negotiationFailure())
        assertEquals(FsError.DISCONNECTED, e.error)
        assertEquals("nas only offers outdated security settings that FileXplorer does not use. Update the server.", e.userMessage)
    }

    @Test fun connectionFailuresKeepTheirErrorAndHideTheRawText() {
        val lost = "The connection to nas was lost. Check your network and retry."
        val timeout = "nas did not answer in time. Retry, or check that the server is running."
        val other = "Could not connect to nas. Check the address and that the server is running."
        for ((raw, text) in listOf(
            TransportException("Broken transport; encountered EOF") to lost,
            TransportException(TimeoutException("Timeout expired")) to timeout,
            SocketException("Connection reset") to lost,
            SocketTimeoutException("connect timed out") to timeout,
            SmbTransportException(SocketException("reset")) to lost,
            SmbTransportException(TimeoutException()) to timeout,
            IOException() to other,
            IOException("raw") to other,
        )) {
            val e = Ssh.networkError(conn, raw)
            assertEquals(FsError.DISCONNECTED, e.error)
            assertEquals(text, e.userMessage)
            assertSame(raw, e.cause)
        }
    }

    @Test fun anOldFileServerIsNamedAsSuch() {
        val text = "nas does not support a file sharing version FileXplorer can use (SMB 3 or newer)."
        val refused = SMBApiException(NtStatus.STATUS_NOT_SUPPORTED.value, SMB2MessageCommandCode.SMB2_NEGOTIATE, "fixture", null)
        for (raw in listOf(refused, SMB1NotSupportedException(), SmbTransportException(SMB1NotSupportedException()))) {
            val e = SmbSession.connectError(conn, raw)
            assertEquals(FsError.DISCONNECTED, e.error)
            assertEquals(text, e.userMessage)
        }
        val later = SMBApiException(NtStatus.STATUS_NOT_SUPPORTED.value, SMB2MessageCommandCode.SMB2_CREATE, "fixture", null)
        assertNotEquals(text, SmbSession.connectError(conn, later).userMessage)
    }

    @Test fun smbStatusesNeverReachTheText() {
        for (status in NtStatus.values()) for (connected in listOf(true, false)) {
            val e = SmbSession.smbError("/a/x", SMBApiException(status.value, SMB2MessageCommandCode.SMB2_CREATE, "raw", null), connected)
            assertFalse(e.userMessage, "STATUS_" in e.userMessage || "raw" in e.userMessage || "0x" in e.userMessage)
        }
        fun of(status: NtStatus) = SmbSession.smbError("/x", SMBApiException(status.value, SMB2MessageCommandCode.SMB2_CREATE, "raw", null))
        assertEquals("The server is out of space. Free up space there and try again.", of(NtStatus.STATUS_DISK_FULL).userMessage)
        assertEquals("The server refused to do this with \"/x\". Refresh and try again.",
            of(NtStatus.STATUS_INTERNAL_ERROR).userMessage)
        assertEquals(FsError.ACCESS_DENIED, of(NtStatus.STATUS_ACCESS_DENIED).error)
        assertEquals(FsError.EXISTS, of(NtStatus.STATUS_OBJECT_NAME_COLLISION).error)
        assertEquals(FsError.AUTH, of(NtStatus.STATUS_LOGON_FAILURE).error)
        assertEquals(FsError.IO, of(NtStatus.STATUS_DISK_FULL).error)
        assertEquals(FsError.DISCONNECTED, of(NtStatus.STATUS_USER_SESSION_DELETED).error)
    }

    @Test fun sftpStatusesKeepTheirErrorAndHideTheServersText() {
        val expected = mapOf(
            StatusCode.NO_SUCH_FILE to FsError.NOT_FOUND, StatusCode.NO_SUCH_PATH to FsError.NOT_FOUND,
            StatusCode.PERMISSION_DENIED to FsError.ACCESS_DENIED, StatusCode.WRITE_PROTECT to FsError.ACCESS_DENIED,
            StatusCode.FILE_ALREADY_EXISTS to FsError.EXISTS, StatusCode.DIR_NOT_EMPTY to FsError.NOT_EMPTY,
            StatusCode.NOT_A_DIRECTORY to FsError.NOT_DIRECTORY, StatusCode.FILE_IS_A_DIRECTORY to FsError.IS_DIRECTORY,
            StatusCode.OP_UNSUPPORTED to FsError.UNSUPPORTED, StatusCode.NO_CONNECTION to FsError.DISCONNECTED,
            StatusCode.NO_SPACE_ON_FILESYSTEM to FsError.IO, StatusCode.QUOTA_EXCEEDED to FsError.IO, StatusCode.FAILURE to FsError.IO,
        )
        for ((status, error) in expected) {
            val e = Ssh.sftpError("/x", SFTPException(status, "raw"))
            assertEquals("$status", error, e.error)
            assertFalse(e.userMessage, "raw" in e.userMessage || status.name in e.userMessage)
        }
        val raw = Ssh.sftpError("/x", IllegalStateException())
        assertEquals(FsError.IO, raw.error)
        assertEquals("Could not finish this with \"/x\". Try again.", raw.userMessage)
    }

    @Test fun aSilentServerIsNamedAsSuch() {
        val silent = "The server did not answer in time. Retry, or check that the server is running."
        for (e in listOf(Ssh.sftpError("/x", SFTPException.chainer.chain(TimeoutException("limit"))), Ssh.sftpError("/x", SocketTimeoutException()),
            SmbSession.smbError("/x", SmbTransportException(TimeoutException("limit"))))) {
            assertEquals(FsError.DISCONNECTED, e.error)
            assertEquals(silent, e.userMessage)
        }
        assertTrue("lost" in Ssh.sftpError("/x", IOException("reset")).userMessage)
    }

    @Test fun aJobThatLostItsServerSaysToStartAgain() {
        val lost = "The connection to the server was lost. Check your network, then start again."
        val silent = "The server did not answer in time. Check that it is running, then start again."
        assertEquals(lost, Ssh.lostText(TransportException("Broken transport; encountered EOF")))
        assertEquals(lost, Ssh.lostText(ConnectionException("Request failed")))
        assertEquals(lost, Ssh.lostText(IOException(SocketException("Connection reset"))))
        assertEquals(lost, Ssh.lostText(SmbTransportException(SocketException("reset"))))
        assertEquals(silent, Ssh.lostText(TransportException(TimeoutException("Timeout expired"))))
        assertEquals(silent, Ssh.lostText(SocketTimeoutException("Read timed out")))
        assertEquals(silent, Ssh.lostText(FsException(Failure.TIMEOUT, "nas", null, "nas")))
        assertEquals(lost, Ssh.lostText(IOException(FsException(Failure.LOST, "nas", null, "nas"))))
        // Other failures keep the text that the app has for them.
        assertNull(Ssh.lostText(FsException(Failure.GONE, "a.zip", null, "nas")))
        assertNull(Ssh.lostText(FsException(FsError.DISCONNECTED, "The connection was lost while working on /a.", SocketException())))
        assertNull(Ssh.lostText(IOException("The archive is damaged")))
        assertNull(Ssh.lostText(TransportException(FsException(FsError.AUTH, "You did not trust the server's identity."))))
    }

    @Test fun terminalFailuresHideSshjText() {
        val lost = "The connection to the server was lost. Check your network and retry."
        assertEquals(lost, Ssh.failureText(TransportException("Broken transport"), "SSH terminal"))
        assertEquals(lost, Ssh.failureText(ConnectionException("Request failed"), "SSH terminal"))
        assertEquals("The connection to nas was lost. Check your network and retry.",
            Ssh.failureText(TransportException("Broken transport"), "nas", "nas"))
        val declined = FsException(FsError.AUTH, "You did not trust the server's identity.")
        assertEquals(declined.userMessage, Ssh.failureText(TransportException(declined), "SSH terminal"))
    }
}
