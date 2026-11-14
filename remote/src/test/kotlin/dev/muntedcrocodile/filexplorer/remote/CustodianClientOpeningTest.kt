// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.Base64

/** Actual captured openings, negative pre-authentication public boundary only. No
 * positive HELLO/frame/submission/source/controller/App receipt is manufactured. */
class CustodianClientOpeningTest {
    private fun profile():SftpProfile {
        val bytes=ByteArrayOutputStream()
        DataOutputStream(bytes).use{it.writeInt(11);it.writeBytes("ssh-ed25519");it.writeInt(32);it.write(ByteArray(32){4})}
        val pin=SftpHostKey.fromOpenSshPublicKey("ssh-ed25519 "+Base64.getEncoder().encodeToString(bytes.toByteArray()))
        return SftpProfile(RemoteEndpoint(EndpointId("s8-client-negative"),RemoteProtocol.SFTP,"127.0.0.1",1),"fixture",listOf(pin),SftpCredentials{error("No credentials in negative proof")})
    }
    @Test fun publicOriginalFacadeCapturedBeforeCallbackAndSelfCloseRefusesWithoutChangingAdmission()=runBlocking {
        val actual=CustodianClientOpening.capture(profile()){opening->
            assertFalse(opening.inspect().producerCaptured)
            assertTrue(hasCustodianOpeningRetirementDependencyOnCurrentThread())
            assertEquals(CustodianClientLocalRetirement.HELD,runBlocking(NonCancellable){withTimeout(1000){opening.closeAndJoin()}})
            assertFalse(opening.inspect().stopped)
            try{runBlocking(NonCancellable){opening.open(ByteArray(16))};fail("Own receiver reentered")}
            catch(_:IOException){}
            assertFalse(opening.inspect().producerCaptured)
        }
        try{actual.retainedHello();fail("No actual HELLO exists") }catch(_:IOException){}
        assertTrue(actual.retainedSubmissions().isEmpty())
        assertEquals(CustodianClientLocalRetirement.LOCAL_WORK_AND_IO_CONFIRMED,actual.closeAndJoin())
        assertTrue(actual.inspect().workJoined)
    }
    @Test fun failedActualFacadeReceiverRetainsSameOpeningAndCannotUpgradeLocalRetirement()=runBlocking {
        val primary=CancellationException("original-client-retainer");var retained:CustodianClientOpening?=null
        try{CustodianClientOpening.capture(profile()){retained=it;throw primary};fail("Expected original failure")}
        catch(problem:CancellationException){assertSame(primary,problem)}
        val actual=checkNotNull(retained)
        assertTrue(actual.inspect().unknown);assertFalse(actual.inspect().producerCaptured)
        repeat(2){assertEquals(CustodianClientLocalRetirement.HELD,actual.closeAndJoin())}
        assertTrue(actual.retainedSubmissions().isEmpty())
        try{actual.retainedHello();fail("No HELLO may be invented from stopped/empty state") }catch(_:IOException){}
    }
}
