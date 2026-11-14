// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.NegativeRetirementContext
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Actual independent coroutine tasks/scopes with SCRIPTED transport callbacks.
 * These tests do not establish SSH/authenticated ingress/remote input completion. */
class CustodianSubmissionLedgerTest {
    @Test fun indexedBeforeCallbackAndSendWithOwnedBytesAndSameTaskScopeJoins()=runBlocking {
        val ledger=CustodianSubmissionLedger();val parent=SupervisorJob()
        val payload=ByteArray(128){3};var retained:CustodianSubmission?=null
        try {
            val sent=ledger.submit(parent,5,payload,{actual->
                retained=actual
                assertSame(actual,ledger.retained().single())
                assertFalse(ledger.inspect(actual).taskCaptured)
                assertTrue(hasCustodianSubmissionRetirementDependencyOnCurrentThread())
                assertFalse(runBlocking(NonCancellable){withTimeout(1000){ledger.join(actual)}})
                try{runBlocking(NonCancellable){ledger.submit(parent,5,payload,{}, {},{_,_->error("Reentrant send")})};fail("Reentry admitted")}
                catch(_:IOException){}
                assertEquals(1,ledger.retained().size)
                payload.fill(9)
            },{error("No close on successful transport submission")}){kind,owned->
                val actual=checkNotNull(retained)
                assertEquals(5,kind);assertTrue(owned.all{it==3.toByte()})
                assertTrue(ledger.inspect(actual).taskCaptured)
                assertEquals(CustodianSubmissionPhase.SENDING,ledger.inspect(actual).phase)
                assertFalse(runBlocking(NonCancellable){ledger.join(actual)})
                CustodianSend.Submitted(2)
            }
            val actual=checkNotNull(retained)
            assertEquals(CustodianSend.Submitted(2),sent)
            assertFalse(ledger.inspect(actual).workJoined)
            assertTrue(ledger.join(actual))
            assertTrue(ledger.inspect(actual).workJoined)
            assertEquals(2L,ledger.inspect(actual).serial)
            assertSame(sent,ledger.transportResult(actual))
            assertEquals(1,ledger.retained().size) // local join never evicts protocol metadata
        }finally{parent.cancelAndJoin()}
    }
    @Test fun cancelledWaiterDoesNotEraseBlockedActualProducerOrItsKnownLateTransportResult()=runBlocking {
        val ledger=CustodianSubmissionLedger();val parent=SupervisorJob()
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val closes=AtomicInteger()
        lateinit var actual:CustodianSubmission
        val waiter=async{ledger.submit(parent,5,ByteArray(128),{actual=it},{closes.incrementAndGet()}){_,_->
            entered.countDown();check(release.await(5,TimeUnit.SECONDS));CustodianSend.Submitted(9)
        }}
        var joining:Deferred<Boolean>?=null
        try{
            withContext(Dispatchers.IO){assertTrue(entered.await(2,TimeUnit.SECONDS))}
            val primary=CancellationException("original-waiter")
            waiter.cancel(primary);waiter.join()
            try{waiter.await();fail("Expected original caller cancellation")}
            catch(problem:CancellationException){assertTrue(generateSequence<Throwable>(problem){it.cause}.take(8).any{it===primary})}
            assertEquals(1,closes.get())
            assertFalse(ledger.inspect(actual).workJoined)
            joining=async{ledger.join(actual)}
            yield();assertFalse(checkNotNull(joining).isCompleted)
            assertNull(ledger.transportResult(actual))
            release.countDown()
            assertTrue(checkNotNull(joining).await())
            assertEquals(CustodianSend.Submitted(9),ledger.transportResult(actual))
            assertEquals(CustodianSubmissionPhase.SUBMITTED,ledger.inspect(actual).phase)
            assertEquals(1,ledger.retained().size)
        }finally{release.countDown();waiter.cancelAndJoin();joining?.await();parent.cancelAndJoin()}
    }
    @Test fun failedReceiverPreservesActualRowPrimaryAndNeverInfersEmptyWork()=runBlocking {
        val ledger=CustodianSubmissionLedger();val parent=SupervisorJob()
        val primary=CancellationException("original-receiver");val sends=AtomicInteger();val closes=AtomicInteger()
        lateinit var actual:CustodianSubmission
        try{
            try{ledger.submit(parent,5,ByteArray(128),{actual=it;throw primary},{closes.incrementAndGet()}){_,_->sends.incrementAndGet();CustodianSend.Submitted(1)};fail("Expected receiver failure")}
            catch(problem:CancellationException){assertSame(primary,problem)}
            assertEquals(0,sends.get());assertEquals(1,closes.get())
            assertSame(primary,ledger.originalFailure(actual))
            assertTrue(ledger.inspect(actual).receiverUnknown)
            assertEquals(CustodianSubmissionPhase.UNKNOWN,ledger.inspect(actual).phase)
            assertFalse(ledger.constructionKnown())
            assertFalse(ledger.join(actual));assertNull(ledger.transportResult(actual))
            assertSame(actual,ledger.retained().single())
        }finally{parent.cancelAndJoin()}
    }
    @Test fun actualSixtyFourRowsRemainBoundedAndCapacityRefusalPrecedesReceiverAndSend()=runBlocking {
        val ledger=CustodianSubmissionLedger();val parent=SupervisorJob();val receivers=AtomicInteger();val sends=AtomicInteger()
        try {
            repeat(64){index->
                lateinit var actual:CustodianSubmission
                ledger.submit(parent,5,ByteArray(128),{actual=it;receivers.incrementAndGet()},{error("No transport fault")}){_,_->sends.incrementAndGet();CustodianSend.Submitted(index+1L)}
                assertTrue(ledger.join(actual))
            }
            assertEquals(64,ledger.retained().size)
            try{ledger.submit(parent,5,ByteArray(128),{receivers.incrementAndGet()},{error("No close for preallocation refusal")}){_,_->sends.incrementAndGet();error("No send")};fail("Capacity admitted")}
            catch(_:IOException){}
            assertEquals(64,receivers.get());assertEquals(64,sends.get())
            ledger.stop()
            assertEquals(64,ledger.retained().size)
        }finally{parent.cancelAndJoin()}
    }
    @Test fun unknownResultAndForeignActualObjectsCannotBecomeSameOwnerOrCompletedInput()=runBlocking {
        val first=CustodianSubmissionLedger();val second=CustodianSubmissionLedger();val parent=SupervisorJob();val closes=AtomicInteger()
        lateinit var actual:CustodianSubmission
        try{
            val result=first.submit(parent,5,ByteArray(128),{actual=it},{closes.incrementAndGet()}){_,_->CustodianSend.Unknown(3)}
            assertEquals(CustodianSend.Unknown(3),result);assertEquals(1,closes.get())
            assertTrue(first.join(actual))
            repeat(2){assertEquals(CustodianSubmissionPhase.UNKNOWN,first.inspect(actual).phase);assertSame(result,first.transportResult(actual))}
            try{second.inspect(actual);fail("Foreign actual resolved") }catch(_:IOException){}
            try{second.join(actual);fail("Foreign actual joined") }catch(_:IOException){}
            assertSame(actual,first.retained().single());assertTrue(second.retained().isEmpty())
        }finally{parent.cancelAndJoin()}
    }
    private class Positive(val local:ThreadLocal<Boolean?>):AbstractCoroutineContextElement(Key),ThreadContextElement<Boolean?> {
        companion object Key:CoroutineContext.Key<Positive>
        override fun updateThreadContext(context:CoroutineContext)=local.get().also{local.set(true)}
        override fun restoreThreadContext(context:CoroutineContext,oldState:Boolean?){local.set(oldState)}
    }
    private class Negative(val local:ThreadLocal<Boolean?>,val jobs:ThreadLocal<Job?>):AbstractCoroutineContextElement(Key),ThreadContextElement<Boolean?>,NegativeRetirementContext {
        companion object Key:CoroutineContext.Key<Negative>
        override fun updateThreadContext(context:CoroutineContext)=local.get().also{local.set(true);jobs.set(context[Job])}
        override fun restoreThreadContext(context:CoroutineContext,oldState:Boolean?){local.set(oldState);jobs.remove()}
    }
    @Test fun independentProducerCopiesOnlyNegativesAndExternalJoinDoesNotReplayProducerContext()=runBlocking {
        val ledger=CustodianSubmissionLedger();val parent=SupervisorJob()
        val positive=ThreadLocal<Boolean?>();val negative=ThreadLocal<Boolean?>();val jobs=ThreadLocal<Job?>();lateinit var actual:CustodianSubmission
        try{
            withContext(Positive(positive)+Negative(negative,jobs)){
                val caller=currentCoroutineContext()[Job]
                ledger.submit(parent,5,ByteArray(128),{actual=it},{error("No fault")}){_,_->
                    assertNull(positive.get());assertEquals(true,negative.get())
                    assertTrue(hasCustodianSubmissionRetirementDependencyOnCurrentThread())
                    assertNotSame(caller,jobs.get())
                    assertSame(parent.children.single().children.single(),jobs.get())
                    CustodianSend.Submitted(7)
                }
                assertEquals(true,positive.get());assertEquals(true,negative.get())
            }
            assertNull(positive.get());assertNull(negative.get())
            assertFalse(hasCustodianSubmissionRetirementDependencyOnCurrentThread())
            assertTrue(ledger.join(actual))
            assertNull(positive.get());assertNull(negative.get())
        }finally{parent.cancelAndJoin()}
    }
    @Test fun blockedOriginalRetainerPrecedesTaskAndExternalCloseWaitsActualConstruction()=runBlocking {
        val ledger=CustodianSubmissionLedger();val parent=SupervisorJob()
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val sends=AtomicInteger()
        lateinit var actual:CustodianSubmission
        val starting=async(Dispatchers.IO){runCatching{
            ledger.submit(parent,5,ByteArray(128),{actual=it;entered.countDown();check(release.await(5,TimeUnit.SECONDS))},{ledger.stop()}){_,_->
                sends.incrementAndGet();CustodianSend.Submitted(1)
            }
        }}
        var closing:Deferred<Unit>?=null
        try{
            withContext(Dispatchers.IO){assertTrue(entered.await(2,TimeUnit.SECONDS))}
            assertFalse(ledger.inspect(actual).taskCaptured)
            closing=async {ledger.stop();ledger.awaitConstruction();parent.cancelAndJoin()}
            yield();assertFalse(checkNotNull(closing).isCompleted)
            assertFalse(ledger.inspect(actual).workJoined);assertEquals(0,sends.get())
            release.countDown()
            val failed=starting.await().exceptionOrNull()
            assertTrue(failed is IOException||failed is CancellationException)
            checkNotNull(closing).await()
            assertTrue(ledger.join(actual))
            assertEquals(CustodianSubmissionPhase.UNKNOWN,ledger.inspect(actual).phase)
            assertNull(ledger.transportResult(actual))
            assertEquals(0,sends.get());assertSame(actual,ledger.retained().single())
        }finally{release.countDown();starting.cancelAndJoin();closing?.await();parent.cancelAndJoin()}
    }

}
