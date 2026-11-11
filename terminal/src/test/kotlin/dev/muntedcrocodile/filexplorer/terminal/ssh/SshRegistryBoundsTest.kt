// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.ssh

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.remote.*
import kotlinx.coroutines.*
import org.junit.Test
import org.junit.Assert.*
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.Base64

/** Static invalid profiles: no server/network/credential acquisition or engine construction. */
class SshRegistryBoundsTest {
    private fun profile():SftpProfile {
        val bytes=ByteArrayOutputStream();DataOutputStream(bytes).use{it.writeInt(11);it.writeBytes("ssh-ed25519");it.writeInt(32);it.write(ByteArray(32))}
        val publicPin=SftpHostKey.fromOpenSshPublicKey("ssh-ed25519 "+Base64.getEncoder().encodeToString(bytes.toByteArray()))
        // The new transport rejects this length BEFORE SSHClient creation or any network IO.
        return SftpProfile(RemoteEndpoint(EndpointId("invalid-static"),RemoteProtocol.SFTP,"127.0.0.1",1),"x".repeat(1025),listOf(publicPin),SftpCredentials{error("Must not acquire")})
    }
    private fun <T> Outcome<T>.ok()=(this as? Outcome.Success)?.value ?: error("Unexpected admission refusal")
    @Test fun rejectionLedgerBoundsForeignTokensExplicitRetirementAndFinalKnowledge()=runBlocking {
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        try {
            val registry=SshTerminalRegistry(Dispatchers.Default,scope);val other=SshTerminalRegistry(Dispatchers.Default,scope)
            val tokens=mutableListOf<SshOpenToken>()
            repeat(128){
                val token=registry.admitOpen(profile(),TerminalSize(80,24,0,0)).ok();tokens.add(token)
                assertTrue(registry.awaitOpen(token) is Outcome.Failed)
                withTimeout(2000){while(registry.custody().any{it.leases!=0})delay(1)}
                assertEquals(SshOpenState.Refused(SshRefusal.INVALID),registry.openState(token).ok())
            }
            assertTrue(registry.admitOpen(profile(),TerminalSize(80,24,0,0)) is Outcome.Failed)
            assertEquals(128,registry.custody().size)
            val first=tokens.first();assertTrue(other.openState(first) is Outcome.Failed)
            assertTrue(registry.openState(object:SshOpenToken{}) is Outcome.Failed)
            assertTrue(registry.cancelOpen(first) is Outcome.Failed)
            assertEquals(SshOpenState.Refused(SshRefusal.INVALID),registry.retireOpen(first).ok())
            assertTrue(registry.openState(first) is Outcome.Failed)
            val next=registry.admitOpen(profile(),TerminalSize(80,24,0,0)).ok();assertNotSame(first,next)
            assertTrue(registry.awaitOpen(next) is Outcome.Failed)
            assertEquals(SshOpenState.Refused(SshRefusal.INVALID),registry.openState(tokens.last()).ok())
        } finally {scope.cancel()}
    }
}
