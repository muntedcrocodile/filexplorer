// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.Base64

/** Negative issuer boundary and actual pre-connect lifetime only. There is NO
 * positive SSH authentication/HELLO/pump/controller/namespace proof in this test. */
class CustodianS8IngressTest {
    private fun profile():SftpProfile {
        val wire=ByteArrayOutputStream()
        DataOutputStream(wire).use{it.writeInt(11);it.writeBytes("ssh-ed25519");it.writeInt(32);it.write(ByteArray(32){3})}
        val pin=SftpHostKey.fromOpenSshPublicKey("ssh-ed25519 "+Base64.getEncoder().encodeToString(wire.toByteArray()))
        return SftpProfile(RemoteEndpoint(EndpointId("s8-negative-only"),RemoteProtocol.SFTP,"127.0.0.1",1),"fixture",listOf(pin),SftpCredentials{error("Credentials must not be acquired")})
    }
    private fun refused(action:()->Unit){try{action();fail("Public/value facts admitted") }catch(_:IOException){}}
    @Test fun matchingActualCCodecFactsAndArbitraryInterfacesCannotIssueActualIngress()=runBlocking {
        val hex=javaClass.getResourceAsStream("/custodian-s8-hello.hex")!!.bufferedReader().use{it.readLines().single{line->!line.startsWith('#')&&line.isNotEmpty()}}
        val bytes=ByteArray(hex.length/2){hex.substring(it*2,it*2+2).toInt(16).toByte()}
        val frame=checkNotNull(CustodianWireReader(ByteArrayInputStream(bytes)).read())
        val challenge=ByteArray(32).also{it[0]=1};val policy=ByteArray(16).also{it[0]=2}
        val facts=CustodianS8Wire.verifyHello(frame,challenge,policy,1)
        assertEquals(255L,facts.capabilities) // valid POWERLESS values, no receipt conversion
        val io=CustodianSshjIo.capture(profile()){}
        val issuer=CustodianS8Ingress.capture(io){}
        val fakeHello=object:CustodianS8HelloReceipt{}
        val fakeFrame=object:CustodianS8FrameReceipt{}
        refused{issuer.resolveHello(fakeHello)}
        refused{issuer.receivedHello()}
        refused{issuer.historicalHello(fakeHello)}
        refused{issuer.resolveFrame(fakeHello,fakeFrame)}
        refused{issuer.historicalFrame(fakeHello,fakeFrame)}
        refused{issuer.retainedFrames(fakeHello)}
        refused{issuer.acknowledgeFrame(fakeHello,fakeFrame)}
        try{issuer.next(fakeHello){fail("Foreign receipt delivered")};fail("Foreign HELLO admitted") }catch(_:IOException){}
        refused{issuer.negotiate(policy)} // no real opened/authenticated stream
        assertFalse(issuer.inspect().helloReceived);assertEquals(0,issuer.inspect().retainedFrames)
        assertEquals(0,io.inspect().resources.slots)
        assertEquals(CustodianIoSettlement.IO_AND_SSHJ_THREADS_CONFIRMED,io.settleIo()) // empty LOCAL facet only
    }
    @Test fun exactFramedEntryRefusesInvalidPolicyBeforeTaskAndPreconnectCancelCannotMintReceipt()=runBlocking {
        val actual=CustodianSshjOpening.capture(profile()){}
        for(size in listOf(0,15,17)){
            try{actual.openFramed(ByteArray(size));fail("Invalid policy accepted") }catch(_:IllegalArgumentException){}
            assertFalse(actual.inspect().producerCaptured);assertNull(actual.inspect().io)
        }
        val original=CancellationException("before-real-framed-connect")
        try{actual.openFramed(ByteArray(16)){if(it==CustodianIoStage.CONNECT)throw original};fail("Expected original cancellation")}
        catch(problem:CancellationException){assertSame(original,problem)}
        val fakeHello=object:CustodianS8HelloReceipt{}
        refused{actual.resolveHello(fakeHello)}
        assertEquals(0,actual.inspect().childSlots);assertNull(actual.inspect().ingress)
        assertFalse(checkNotNull(actual.inspect().io).subsystemMayExist)
        assertEquals(CustodianOpeningSettlement.LOCAL_WORK_AND_IO_CONFIRMED,actual.closeAndJoin())
        assertTrue(actual.inspect().workJoined)
    }
    @Test fun arbitraryHelloCannotReserveSubmissionOrAllocateTaskAndLocalRetirementDoesNotAdmitIt()=runBlocking {
        val actual=CustodianSshjOpening.capture(profile()){}
        val fake=object:CustodianS8HelloReceipt{}
        repeat(2){
            try{actual.sendFramed(fake,5,ByteArray(128)){fail("Fake HELLO invoked retainer")};fail("Fake HELLO submitted")}
            catch(_:IOException){}
            assertTrue(actual.retainedSubmissions().isEmpty())
            assertEquals(0,actual.inspect().submissions)
            assertFalse(actual.inspect().producerCaptured);assertNull(actual.inspect().io)
            assertEquals(CustodianOpeningSettlement.LOCAL_WORK_AND_IO_CONFIRMED,actual.closeAndJoin())
        }
    }

}
