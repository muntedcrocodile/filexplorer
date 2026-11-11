// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.Base64

class SshHelperSubsystemTest {
    private fun profile():SftpProfile {
        val bytes=ByteArrayOutputStream();DataOutputStream(bytes).use{it.writeInt(11);it.writeBytes("ssh-ed25519");it.writeInt(32);it.write(ByteArray(32))}
        val pin=SftpHostKey.fromOpenSshPublicKey("ssh-ed25519 "+Base64.getEncoder().encodeToString(bytes.toByteArray()))
        return SftpProfile(RemoteEndpoint(EndpointId("h1-pure"),RemoteProtocol.SFTP,"127.0.0.1",1),"fixture",listOf(pin),SftpCredentials{error("Must not acquire")})
    }
    @Test fun fixedSubsystemCancellationBeforeConnectPerformsNoSecretOrRemoteAdmission()=runBlocking {
        val t=(SshHelperSubsystem.create(profile()) as Outcome.Success).value
        assertEquals(SshHelperOpen.Refused(SshRefusal.CANCELLED_BEFORE_SHELL),t.open{false})
        assertTrue(t.localCloseStatus().socketClosed)
        assertEquals(SshHelperOpen.Refused(SshRefusal.INVALID),t.open{error("No second open")})
    }
    @Test fun beforeAndAfterNativeCloseFaultsStayUnconfirmedAndNeverRetry(){
        for(after in listOf(false,true)){
            val socket=object:OwnedSshSocket(){var attempts=0;override fun closeNativeSocket(){attempts++;if(after)super.closeNativeSocket();throw IOException("owned H1 close fault")};fun teardown()=super.closeNativeSocket()}
            try{
                val t=SshHelperSubsystem(profile(),socket)
                assertFalse(t.abortSocketFirst().socketClosed);assertEquals(after,socket.isClosed)
                assertFalse(t.localCloseStatus().socketClosed);assertFalse(t.abortSocketFirst().socketClosed);assertEquals(1,socket.attempts)
            }finally{socket.teardown()}
        }
    }
    @Test fun boundedFrameAdmissionDoesNotCreateSocketActivityOrWriteAfterAbort()=runBlocking {
        val socket=OwnedSshSocket();val t=SshHelperSubsystem(profile(),socket)
        assertTrue(t.write(ByteArray(SshHelperSubsystem.MAX_FRAME_BYTES+1)) is InputWriteOutcome.Refused)
        t.abortSocketFirst();assertTrue(socket.outputRevoked())
        assertTrue(t.write(byteArrayOf(1)) is InputWriteOutcome.Refused)
    }
}
