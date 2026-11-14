// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import net.schmizz.sshj.SSHClient
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Actual unconnected native sockets + SSHClient policy/partial opening. Refuses
 * before connect. No TCP, authentication, session/channel or subsystem proof. */
class CustodianSshjIoTest {
    private fun profile(acquires:AtomicInteger):SftpProfile {
        val wire=ByteArrayOutputStream()
        DataOutputStream(wire).use{it.writeInt(11);it.writeBytes("ssh-ed25519");it.writeInt(32);it.write(ByteArray(32){1})}
        val pin=SftpHostKey.fromOpenSshPublicKey("ssh-ed25519 "+Base64.getEncoder().encodeToString(wire.toByteArray()))
        return SftpProfile(RemoteEndpoint(EndpointId("custodian-no-network"),RemoteProtocol.SFTP,"127.0.0.1",1),"fixture",listOf(pin),SftpCredentials{acquires.incrementAndGet();error("Credentials must not be acquired")})
    }
    private class Socket(private val fault:String?=null):OwnedSshSocket(){
        val closes=AtomicInteger()
        override fun closeNativeSocket(){closes.incrementAndGet();if(fault=="before")throw IOException("fixture-before");super.closeNativeSocket();if(fault=="after")throw IOException("fixture-after")}
        fun fixtureTeardown()=super.closeNativeSocket()
    }
    @Test fun actualOpeningCapturedBeforeAllocationAndPolicyBeforeConnectWithoutCredentials()=runBlocking {
        val acquisitions=AtomicInteger();val socket=Socket();var client:SSHClient?=null
        val actual=CustodianSshjIo.captureForHostProof(profile(acquisitions),CustodianSshjIo.Hooks({socket},{client=it})){opening->
            assertTrue(hasCustodianIoRetirementDependencyOnCurrentThread())
            assertEquals(0,opening.inspect().resources.slots)
            assertEquals(CustodianIoSettlement.HELD,runBlocking(NonCancellable){opening.settleIo()})
            assertFalse(opening.inspect().stopped)
            try{opening.open();fail("Retainer reentered producer") }catch(_:IOException){}
            assertEquals(0,opening.inspect().resources.slots)
        }
        val original=CancellationException("original-before-connect")
        try{actual.open{stage->if(stage==CustodianIoStage.CONNECT){
            val ssh=checkNotNull(client);val config=ssh.transport.config
            assertTrue(config.keyExchangeFactories.all{it.name in SshPtySecurity.KEX})
            assertTrue(config.cipherFactories.all{it.name in SshPtySecurity.CIPHERS})
            assertTrue(config.macFactories.all{it.name in SshPtySecurity.MACS})
            assertTrue(config.keyAlgorithms.all{it.name in SshPtySecurity.KEYS})
            assertEquals(listOf("none"),config.compressionFactories.map{it.name})
            assertEquals(256*1024,config.maxCircularBufferSize)
            assertEquals(128*1024L,ssh.connection.windowSize)
            assertEquals(16384,ssh.connection.maxPacketSize)
            assertEquals(0,ssh.connection.keepAlive.keepAliveInterval)
            assertEquals(2,actual.inspect().resources.slots)
            throw original
        }};fail("Expected original cancellation")}catch(problem:CancellationException){assertSame(original,problem)}
        assertSame(original,actual.originalFailure());assertEquals(0,acquisitions.get())
        assertFalse(actual.inspect().subsystemMayExist)
        assertEquals(CustodianIoSettlement.IO_AND_SSHJ_THREADS_CONFIRMED,actual.settleIo())
        assertTrue(socket.rawCloseConfirmed());assertEquals(1,socket.closes.get())
        assertEquals(CustodianIoSettlement.IO_AND_SSHJ_THREADS_CONFIRMED,actual.settleIo())
        assertEquals(1,socket.closes.get());assertEquals(0,acquisitions.get())
    }
    @Test fun failedOpeningReceiverRemainsHeldWithoutAllocatingOrNoopUpgrade()=runBlocking {
        var retained:CustodianSshjIo?=null;val original=CancellationException("receiver-unknown")
        try{CustodianSshjIo.capture(profile(AtomicInteger())){retained=it;throw original};fail("Expected original receiver failure")}
        catch(problem:CancellationException){assertSame(original,problem)}
        val actual=checkNotNull(retained)
        assertSame(original,actual.originalFailure())
        assertTrue(actual.inspect().receiverUnknown);assertEquals(0,actual.inspect().resources.slots)
        repeat(2){assertEquals(CustodianIoSettlement.HELD,actual.settleIo())}
    }
    @Test fun capturedActualClientSurvivesHookCancellationAndRawBeforeAfterCloseFaults()=runBlocking {
        for(fault in listOf("before","after")){
            val socket=Socket(fault);var client:SSHClient?=null
            val original=CancellationException("after-actual-client")
            val actual=CustodianSshjIo.captureForHostProof(profile(AtomicInteger()),CustodianSshjIo.Hooks({socket},{client=it;throw original})){}
            try{actual.open();fail("Expected original partial opening failure") }catch(problem:CancellationException){assertSame(original,problem)}
            assertEquals(2,actual.inspect().resources.slots)
            assertTrue(actual.inspect().threads.clientCaptured)
            assertEquals(CustodianIoSettlement.HELD,actual.settleIo())
            assertEquals(1,socket.closes.get())
            assertFalse(checkNotNull(client).connection.keepAlive.isInterrupted) // library close not run
            assertEquals(fault=="after",socket.isClosed) // fixture observation, NEVER retirement proof
            socket.fixtureTeardown()
            repeat(2){assertEquals(CustodianIoSettlement.HELD,actual.settleIo())}
            assertEquals(1,socket.closes.get())
            checkNotNull(client).close() // explicit fixture teardown cannot upgrade logical owner
            assertEquals(CustodianIoSettlement.HELD,actual.settleIo())
        }
    }
    @Test fun blockedOriginalOpeningSettlesBeforeLibraryCleanupAndFactsRemainResponsive()=runBlocking {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val socket=Socket()
        var client:SSHClient?=null
        val actual=CustodianSshjIo.captureForHostProof(profile(AtomicInteger()),CustodianSshjIo.Hooks({socket},{client=it;entered.countDown();check(release.await(3,TimeUnit.SECONDS))})){}
        val failure=AtomicReference<Throwable>()
        val worker=Thread({try{actual.open()}catch(problem:Throwable){failure.set(problem)}},"owned-custodian-opening-test")
        var settling:Deferred<CustodianIoSettlement>?=null
        try{
            worker.start();assertTrue(entered.await(2,TimeUnit.SECONDS))
            settling=async(Dispatchers.IO){actual.settleIo()}
            withTimeout(2000){while(!socket.rawCloseConfirmed())yield()}
            assertEquals(1,actual.inspect().resources.activeCalls)
            assertFalse(checkNotNull(settling).isCompleted)
            assertFalse(checkNotNull(client).connection.keepAlive.isInterrupted)
            release.countDown();worker.join(2000);assertFalse(worker.isAlive)
            assertTrue(failure.get() is IOException)
            assertEquals(CustodianIoSettlement.IO_AND_SSHJ_THREADS_CONFIRMED,checkNotNull(settling).await())
            assertEquals(0,actual.inspect().resources.activeCalls);assertEquals(1,socket.closes.get())
        }finally{release.countDown();worker.join(2000);settling?.await();actual.settleIo()}
    }
}
