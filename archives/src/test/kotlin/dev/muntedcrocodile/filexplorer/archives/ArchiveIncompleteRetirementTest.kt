package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Instant

internal class ArchiveIncompleteRetirementFixture(failPublication:Boolean=false){
    val source=ArchiveIncompleteProofFixture(includeEngine=true)
    val journal=OwnedFileJobJournal.open(checkNotNull(source.f.engineMember)){}
    var cap:PreparedIncompleteTree?=null
    var stage:ArchivePrivateTreeStage?=null
    var proof:ArchiveIncompleteTreeProof?=null
    var cancelDelivery:Job?=null
    var event:ManagedIncompleteTreeRetirement?=null
    var calls=0
    lateinit var engine:DurableJobEngine
    suspend fun open(){engine=DurableJobEngine.openManaged(BackendRegistry(emptyList()),journal,
        journal.managedInputs(source.f.context).withTrees(checkNotNull(source.f.treeNamespace),onIncompleteTreeRetired={actual->
            val original=checkNotNull(stage);val preparation=checkNotNull(cap)
            check(engineRecognizes(actual,preparation));check(actual.admission===preparation)
            assertTrue(engine.inspectIncompleteTree(preparation) is Outcome.Failed) // Actual callback cannot reenter its Engine.
            check(preparation.snapshot().phase==ManagedIncompleteTreePhase.INCOMPLETE_DISPOSING) // In-memory status advances only AFTER publisher ACK; it grants no retirement.
            checkNotNull(journal.load()) // Actual full-image Native journal, not an in-memory publisher.
            checkNotNull(proof).work.verifyIncompleteDisposition(actual.disposition).ok()
            assertFalse(Files.exists(source.f.root.resolve("private/tree-slot/partial")))
            assertNotNull(source.trees.inspect().entry) // Actor alone did not release archive ownership.
            event=actual;calls++
            when(val settled=original.acknowledgeIncompleteDisposition(actual.disposition)){
                is Outcome.Success->Unit
                is Outcome.Failed->throw ContentCloseException(settled.failure)
            }
            cancelDelivery?.cancel(CancellationException("Original completed archive retirement delivery cancellation"))
        }))}
    // Methods avoid referencing the not-yet-assigned engine property from its factory initializer.
    private fun engineRecognizes(event:ManagedIncompleteTreeRetirement,cap:PreparedIncompleteTree)=engine.recognizesIncompleteTreeRetirement(event,cap)
    init{if(failPublication)source.trees.publicationFaultForTests()}
    suspend fun prepare():ManagedIncompleteTreeDispositionIntent=with(source){
        failed();this@ArchiveIncompleteRetirementFixture.stage=this.stage!!
        val original=checkNotNull(stage)
        proof=original.prepareIncompleteDispositionProof(original.settleFailedSource{}.ok(),{},{ }).ok()
        val actualProof=checkNotNull(proof)
        cap=engine.prepareIncompleteTree(actualProof.work,actualProof.permit){}.ok()
        engine.beginIncompleteTreeDisposition(checkNotNull(cap),ManagedIncompleteTreeDiscardChoice(Instant.EPOCH,true)){}.ok()
    }
    fun hold(){ArchiveHeldTestOwners.retain(this,source,journal,engine)}
    fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Actual original fixture ${failure.code}: ${failure.message}")}
}
class ArchiveIncompleteRetirementTest {
    @Test fun originalDurableEventRetiresOnlySameStageAcrossReuseAndLostCompletedDelivery()=runBlocking {
        val x=ArchiveIncompleteRetirementFixture();x.open()
        var healthy=false
        try{with(x){
            var previous:NativeIncompleteTreeDisposition?=null
            repeat(3){cycle->
                val intent=prepare();val original=checkNotNull(stage);val preparation=checkNotNull(cap)
                previous?.let{old->
                    val before=source.trees.inspect().entry!!
                    assertTrue(original.acknowledgeIncompleteDisposition(old) is Outcome.Failed)
                    assertEquals(before.id,source.trees.inspect().entry!!.id)
                    assertArrayEquals(source.data,Files.readAllBytes(source.f.root.resolve("private/tree-slot/partial/file")))
                }
                if(cycle==2){
                    val parent=SupervisorJob();val scope=CoroutineScope(parent+Dispatchers.IO)
                    val caller=scope.async(start=CoroutineStart.LAZY){engine.disposeIncompleteTree(preparation,intent);currentCoroutineContext().ensureActive();fail("No successful cancelled delivery")}
                    cancelDelivery=caller
                    try{caller.start();withTimeout(5000){caller.join()};assertTrue(caller.isCancelled)}finally{parent.cancelAndJoin();cancelDelivery=null}
                }else engine.disposeIncompleteTree(preparation,intent).ok()
                val actual=checkNotNull(event)
                assertTrue(engine.recognizesIncompleteTreeRetirement(actual,preparation))
                assertEquals(cycle+1,calls);assertEquals(ArchiveTreePhase.DISPOSED,original.fact().phase)
                assertTrue(original.fact().resourcesJoined);assertNull(source.trees.inspect().entry)
                original.acknowledgeIncompleteDisposition(actual.disposition).ok()
                assertTrue(engine.disposeIncompleteTree(preparation,intent) is Outcome.Failed)
                assertTrue(original.extractionReport() is Outcome.Failed)
                assertArrayEquals(source.bytes,Files.readAllBytes(source.f.input))
                (source.session as AsyncContentClose).closeAndJoin().ok()
                assertTrue(source.f.pool.inspect().ok().entries.isEmpty())
                previous=actual.disposition
            }
            engine.shutdown();source.trees.closeAndJoin().ok();source.f.teardown();healthy=true
        }}finally{if(!healthy)x.hold()}
    }
}
/** Intentional sticky metadata publication failure: fork exit is NOT retirement. */
class ArchiveIncompleteRetirementPublicationHeldTest {
    @Test fun actualDurableEventWithFailedArchivePublicationRestoresDebitAndCannotRetry()=runBlocking {
        val x=ArchiveIncompleteRetirementFixture(true);x.open()
        try{with(x){
            val intent=prepare();val original=checkNotNull(stage);val preparation=checkNotNull(cap)
            val sourceBytes=source.f.pool.inspect().ok().entries.single().reservedBytes
            source.f.pool.setAdmissionBudget(sourceBytes+source.data.size)
            assertTrue(engine.disposeIncompleteTree(preparation,intent) is Outcome.Failed)
            val actual=checkNotNull(event)
            assertTrue(engine.recognizesIncompleteTreeRetirement(actual,preparation))
            checkNotNull(proof).work.verifyIncompleteDisposition(actual.disposition).ok()
            assertEquals(ArchiveTreePhase.ATTENTION,source.trees.inspect().entry!!.phase)
            assertFalse(Files.exists(source.f.root.resolve("private/tree-slot/partial")))
            assertTrue(original.acknowledgeIncompleteDisposition(actual.disposition) is Outcome.Failed)
            assertTrue(engine.disposeIncompleteTree(preparation,intent) is Outcome.Failed);assertEquals(1,calls)
            try{source.f.pool.reserveManagedCopyBytes(1){};fail("Original debit must remain held")}
            catch(e:ArchiveException){assertEquals(ArchiveCode.LIMIT,e.code)}
            assertTrue(source.trees.closeAndJoin() is Outcome.Failed)
            var closeFailure:Exception?=null
            try{engine.shutdown();fail("Publication failure cannot close Engine") }catch(actualFailure:Exception){closeFailure=actualFailure}
            assertNotNull(closeFailure);assertFalse(closeFailure is JobOwnerCloseDeferred)
            assertNotNull(journal.load());assertArrayEquals(source.bytes,Files.readAllBytes(source.f.input))
        }}finally{x.hold()}
    }
}
