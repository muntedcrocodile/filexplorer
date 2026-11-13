package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

class ManagedInputRetirementTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
    private suspend fun fixture(action:suspend(DurableJobEngine,OwnedFileJobJournal,((ManagedInputRetirement)->Unit)->Unit)->Unit){
        val root=Files.createTempDirectory("managed-retirement-");val gate=PrivateIoGate.open{}
        val member=gate.enrollRoot(root){};val context=gate.initializeEvidence{};val journal=OwnedFileJobJournal.open(member){}
        var callback:(ManagedInputRetirement)->Unit={}
        val engine=DurableJobEngine.openManaged(BackendRegistry(emptyList()),journal,journal.managedInputsWithRetirement(context,onInputRetired={callback(it)}))
        try{action(engine,journal,{callback=it})}finally{engine.shutdown();gate.closeAndJoin().ok();Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
    }
    @Test fun originalIssuedHandoffFollowsNativeAndDurableAckAndCannotRetireItsOwnPublication()=runBlocking {
        fixture { engine,journal,install ->
            val events=ArrayList<ManagedInputRetirement>()
            install{event->
                assertTrue(engine.recognizesManagedInputRetirement(event,event.admission))
                val prepared=event.admission as PreparedManagedInput
                assertFalse(Files.exists(Path.of((prepared.seal.source.location as Location.Local).navigationPath.value)))
                val row=JournalCodec.decodeImage(journal.load()!!).managedInputs.single{it.ref==event.receipt.ref}
                assertEquals(ManagedInputPhase.DISPOSED,row.phase);assertEquals(event.receipt.completedAt,row.discardCompletedAt)
                assertEquals(prepared.seal.ref,event.receipt.ref)
                if(events.isEmpty()){
                    try{runBlocking(NonCancellable){engine.shutdown()};fail("source callback joined its own retirement")}catch(_:java.io.IOException){}
                }
                events+=event
            }
            repeat(70){n->
                val actual=engine.prepareManagedInput("original-$n".toByteArray()){}.ok()
                val review=engine.reviewManagedInputDiscard(actual).ok()
                val receipt=engine.discardManagedInput(review,ManagedInputDiscardChoice(Instant.EPOCH,true)).ok()
                assertSame(actual,events.last().admission);assertSame(receipt,events.last().receipt)
                if(n>0)assertFalse(engine.recognizesManagedInputRetirement(events.first(),actual))
                assertEquals(receipt,engine.inspectManagedInputDiscard(receipt.ref).ok())
                assertEquals(n+1,events.size) // Receipt lookup cannot issue another handoff.
            }
            assertEquals(70,events.size)
            assertEquals(69,JournalCodec.decodeImage(journal.load()!!).disposedInputs.size)
        }
    }
    @Test fun cancelledOriginalReturnKeepsOneActualHandoffAndHistoricalLookupNeverReissues()=runBlocking {
        fixture { engine,_,install ->
            val prepared=engine.prepareManagedInput("original recovery input".toByteArray()){}.ok()
            val review=engine.reviewManagedInputDiscard(prepared).ok()
            val parent=SupervisorJob();val callerScope=CoroutineScope(parent+Dispatchers.IO)
            var event:ManagedInputRetirement?=null
            lateinit var caller:Deferred<Outcome<ManagedInputDiscardReceipt>>
            install{actual->event=actual;caller.cancel(CancellationException("lost original return after handoff"))}
            caller=callerScope.async(start=CoroutineStart.LAZY){engine.discardManagedInput(review,ManagedInputDiscardChoice(Instant.EPOCH,true))}
            caller.start()
            try{caller.await();fail()}catch(_:CancellationException){}
            caller.join();parent.cancel()
            val actual=checkNotNull(event);assertSame(prepared,actual.admission)
            assertTrue(engine.recognizesManagedInputRetirement(actual,prepared))
            assertFalse(engine.recognizesManagedInputRetirement(actual,object:ManagedInputAdmission{}))
            assertEquals(actual.receipt,engine.inspectManagedInputDiscard(prepared.seal.ref).ok())
            assertTrue(engine.discardManagedInput(review,ManagedInputDiscardChoice(Instant.EPOCH,true)) is Outcome.Failed)
            assertSame(actual,event)
        }
    }
    @Test fun joinedWorkStopsAllAdmissionButOriginalRecoveryReviewAndNativeDispositionRemainAvailable()=runBlocking {
        fixture {engine,journal,install->
            val actual=engine.prepareManagedInput(byteArrayOf(1,2,3)){}.ok()
            var event:ManagedInputRetirement?=null;install{event=it}
            engine.quiesceWorkAndJoin().ok()
            assertTrue(engine.prepareManagedInput(byteArrayOf(4)){} is Outcome.Failed)
            assertEquals(actual.seal,engine.inspectManagedInput(actual).ok())
            val unused=engine.reviewManagedInputDiscard(actual).ok()
            assertTrue(engine.closeManagedInputDiscardReview(unused).ok())
            val review=engine.reviewManagedInputDiscard(actual).ok()
            val receipt=engine.discardManagedInput(review,ManagedInputDiscardChoice(Instant.EPOCH,true)).ok()
            assertSame(receipt,checkNotNull(event).receipt)
            assertEquals(ManagedInputPhase.DISPOSED,JournalCodec.decodeImage(journal.load()!!).managedInputs.single().phase)
            assertTrue(engine.inspectManagedInput(actual) is Outcome.Failed)
        }
    }
}
