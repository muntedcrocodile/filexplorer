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
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Actual independent coroutine jobs/scopes +actual unconnected native sockets
 * and SSHClient. Controlled opening hooks refuse BEFORE any network connect. */
class CustodianSshjOpeningTest {
    private fun profile():SftpProfile {
        val wire=ByteArrayOutputStream()
        DataOutputStream(wire).use{it.writeInt(11);it.writeBytes("ssh-ed25519");it.writeInt(32);it.write(ByteArray(32){2})}
        val pin=SftpHostKey.fromOpenSshPublicKey("ssh-ed25519 "+Base64.getEncoder().encodeToString(wire.toByteArray()))
        return SftpProfile(RemoteEndpoint(EndpointId("custodian-owned-work"),RemoteProtocol.SFTP,"127.0.0.1",1),"fixture",listOf(pin),SftpCredentials{error("No credentials in pre-connect proof")})
    }
    private class Socket(private val fault:String?=null):OwnedSshSocket(){
        val closes=AtomicInteger()
        override fun closeNativeSocket(){closes.incrementAndGet();if(fault=="before")throw IOException("fixture-before");super.closeNativeSocket();if(fault=="after")throw IOException("fixture-after")}
        fun fixtureTeardown()=super.closeNativeSocket()
    }
    @Test fun retainedOpeningGuardsReentryAndJoinsActualProducerWorkIoAndCleanupScopes()=runBlocking {
        val socket=Socket()
        val actual=CustodianSshjOpening.captureForHostProof(profile(),CustodianSshjOpening.Hooks(CustodianSshjIo.Hooks({socket}))) { opening->
            assertTrue(hasCustodianOpeningRetirementDependencyOnCurrentThread())
            assertFalse(opening.inspect().producerCaptured)
            assertEquals(CustodianOpeningSettlement.HELD,runBlocking(NonCancellable){opening.closeAndJoin()})
            assertFalse(opening.inspect().stopped)
            try{runBlocking(NonCancellable){opening.open()};fail("Retainer reentered opening") }catch(_:IOException){}
            assertFalse(opening.inspect().producerCaptured)
        }
        val original=CancellationException("original-preconnect")
        try{actual.open{if(it==CustodianIoStage.CONNECT)throw original};fail("Expected original producer failure")}
        catch(problem:CancellationException){assertTrue(problem===original||problem.cause===original)}
        assertSame(original,actual.originalFailure())
        assertEquals(CustodianOpeningSettlement.LOCAL_WORK_AND_IO_CONFIRMED,actual.closeAndJoin())
        assertTrue(actual.inspect().producerCaptured);assertTrue(actual.inspect().retirementCaptured);assertTrue(actual.inspect().workJoined)
        assertEquals(0,checkNotNull(actual.inspect().io).resources.activeCalls)
        assertTrue(socket.rawCloseConfirmed());assertEquals(1,socket.closes.get())
        assertEquals(CustodianOpeningSettlement.LOCAL_WORK_AND_IO_CONFIRMED,actual.closeAndJoin())
        assertEquals(1,socket.closes.get())
    }
    @Test fun cancelledAwaiterDoesNotJoinBlockedOriginalProducerOrDropCapturedRetirement()=runBlocking {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val socket=Socket()
        val actual=CustodianSshjOpening.captureForHostProof(profile(),CustodianSshjOpening.Hooks(CustodianSshjIo.Hooks({socket},{
            assertTrue(hasCustodianOpeningRetirementDependencyOnCurrentThread())
            entered.countDown();check(release.await(4,TimeUnit.SECONDS))
        }))){}
        var awaiting:Deferred<Unit>?=null;var retirement:Deferred<CustodianOpeningSettlement>?=null
        try{
            awaiting=async { actual.open() }
            withContext(Dispatchers.IO){assertTrue(entered.await(2,TimeUnit.SECONDS))}
            val original=CancellationException("caller-only")
            checkNotNull(awaiting).cancel(original);checkNotNull(awaiting).join()
            try{checkNotNull(awaiting).await();fail("Caller cancellation lost") }catch(problem:CancellationException){
                assertTrue(generateSequence<Throwable>(problem){it.cause}.take(8).any{it===original})
            }
            withTimeout(2000){while(!socket.rawCloseConfirmed())yield()}
            assertTrue(actual.inspect().retirementCaptured)
            assertFalse(actual.inspect().workJoined)
            assertEquals(1,checkNotNull(actual.inspect().io).resources.activeCalls)
            retirement=async(Dispatchers.IO){actual.closeAndJoin()}
            yield();assertFalse(checkNotNull(retirement).isCompleted)
            release.countDown()
            assertEquals(CustodianOpeningSettlement.LOCAL_WORK_AND_IO_CONFIRMED,checkNotNull(retirement).await())
            assertTrue(actual.inspect().workJoined);assertEquals(1,socket.closes.get())
        }finally{release.countDown();awaiting?.cancelAndJoin();retirement?.await();actual.closeAndJoin()}
    }
    @Test fun actualRawCloseUncertaintyHoldsAfterOriginalTaskAndScopeJoinWithoutRetry()=runBlocking {
        for(fault in listOf("before","after")){
            val socket=Socket(fault);var client:SSHClient?=null;val original=CancellationException("original-client-hook")
            val actual=CustodianSshjOpening.captureForHostProof(profile(),CustodianSshjOpening.Hooks(CustodianSshjIo.Hooks({socket},{client=it;throw original}))){}
            try{actual.open();fail("Expected original failure") }catch(problem:CancellationException){assertTrue(problem===original||problem.cause===original)}
            assertEquals(CustodianOpeningSettlement.HELD,actual.closeAndJoin())
            assertTrue(actual.inspect().workJoined);assertEquals(1,socket.closes.get());assertSame(original,actual.originalFailure())
            socket.fixtureTeardown();checkNotNull(client).close() // explicit fault fixture teardown ONLY
            repeat(2){assertEquals(CustodianOpeningSettlement.HELD,actual.closeAndJoin())}
            assertEquals(1,socket.closes.get())
        }
    }
    @Test fun failedOriginalReceiverNeverBecomesEmptyOpeningSuccess()=runBlocking {
        var retained:CustodianSshjOpening?=null;val original=CancellationException("original-retainer")
        try{CustodianSshjOpening.capture(profile()){retained=it;throw original};fail("Expected receiver cancellation")}
        catch(problem:CancellationException){assertSame(original,problem)}
        val actual=checkNotNull(retained)
        assertSame(original,actual.originalFailure());assertTrue(actual.inspect().unknown)
        assertFalse(actual.inspect().producerCaptured);assertNull(actual.inspect().io)
        repeat(2){assertEquals(CustodianOpeningSettlement.HELD,actual.closeAndJoin())}
    }
    @Test fun actualScopeCapturedBeforeBlockedTaskConstructionAndClosingCannotGuessMissingTask()=runBlocking {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val sockets=AtomicInteger()
        lateinit var actual:CustodianSshjOpening
        actual=CustodianSshjOpening.captureForHostProof(profile(),CustodianSshjOpening.Hooks(
            CustodianSshjIo.Hooks({sockets.incrementAndGet();Socket()}),
            {
                assertTrue(hasCustodianOpeningRetirementDependencyOnCurrentThread())
                assertEquals(CustodianOpeningSettlement.HELD,runBlocking(NonCancellable){withTimeout(1000){actual.closeAndJoin()}})
                assertFalse(actual.inspect().stopped)
                entered.countDown();check(release.await(4,TimeUnit.SECONDS))
            }
        )){}
        var starting:Deferred<Result<Unit>>?=null;var closing:Deferred<CustodianOpeningSettlement>?=null
        try{
            starting=async(Dispatchers.IO){runCatching{actual.open()}}
            withContext(Dispatchers.IO){assertTrue(entered.await(2,TimeUnit.SECONDS))}
            assertFalse(actual.inspect().producerCaptured);assertFalse(actual.inspect().workJoined)
            closing=async(Dispatchers.IO){actual.closeAndJoin()}
            withTimeout(2000){while(!actual.inspect().retirementCaptured)yield()}
            assertFalse(checkNotNull(closing).isCompleted)
            assertFalse(actual.inspect().workJoined);assertEquals(0,sockets.get())
            release.countDown()
            val stopped=checkNotNull(starting).await().exceptionOrNull()
            assertTrue(stopped is CancellationException||stopped is IOException)
            assertEquals(CustodianOpeningSettlement.LOCAL_WORK_AND_IO_CONFIRMED,checkNotNull(closing).await())
            assertTrue(actual.inspect().workJoined);assertEquals(0,sockets.get())
        }finally{release.countDown();starting?.cancelAndJoin();closing?.await();actual.closeAndJoin()}
    }
    private class Positive(private val local:ThreadLocal<String?>):AbstractCoroutineContextElement(Key),ThreadContextElement<String?> {
        companion object Key:CoroutineContext.Key<Positive>
        override fun updateThreadContext(context:CoroutineContext)=local.get().also{local.set("positive")}
        override fun restoreThreadContext(context:CoroutineContext,oldState:String?){local.set(oldState)}
    }
    private class Negative(private val local:ThreadLocal<String?>):AbstractCoroutineContextElement(Key),ThreadContextElement<String?>,NegativeRetirementContext {
        companion object Key:CoroutineContext.Key<Negative>
        override fun updateThreadContext(context:CoroutineContext)=local.get().also{local.set("negative")}
        override fun restoreThreadContext(context:CoroutineContext,oldState:String?){local.set(oldState)}
    }
    @Test fun onlyProducerNegativesPropagateAndAreNotReplayedIntoLaterCleanup()=runBlocking {
        val positive=ThreadLocal<String?>();val negative=ThreadLocal<String?>();val closes=AtomicInteger()
        val socket=object:OwnedSshSocket(){override fun closeNativeSocket(){
            assertNull(positive.get());assertNull(negative.get())
            assertTrue(hasCustodianOpeningRetirementDependencyOnCurrentThread())
            closes.incrementAndGet();super.closeNativeSocket()
        }}
        val original=CancellationException("negative-only-producer")
        val actual=CustodianSshjOpening.captureForHostProof(profile(),CustodianSshjOpening.Hooks(CustodianSshjIo.Hooks({socket},{
            assertNull(positive.get());assertEquals("negative",negative.get())
            assertTrue(hasCustodianOpeningRetirementDependencyOnCurrentThread());throw original
        }))){}
        withContext(Positive(positive)+Negative(negative)){
            try{actual.open();fail("Expected original producer failure") }catch(problem:CancellationException){assertSame(original,problem)}
            assertEquals("positive",positive.get());assertEquals("negative",negative.get())
        }
        assertNull(positive.get());assertNull(negative.get())
        assertEquals(CustodianOpeningSettlement.LOCAL_WORK_AND_IO_CONFIRMED,actual.closeAndJoin())
        assertEquals(1,closes.get())
    }
}
