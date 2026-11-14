package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext

class UnstartedManagedInputTest {
    private companion object {
        // Isolated fault class retains actual issuer/journal/gate through JVM exit.
        // Process exit is not an acknowledgement or production retirement.
        val held=ArrayList<Any>()
    }
    private class JobProbe:ThreadContextElement<Job?>,kotlin.coroutines.AbstractCoroutineContextElement(Key),NegativeRetirementContext{
        companion object Key:CoroutineContext.Key<JobProbe>
        private val active=ThreadLocal<Job?>()
        fun originalOperation()=checkNotNull(active.get())
        override fun updateThreadContext(context:CoroutineContext)=active.get().also{active.set(context[Job])}
        override fun restoreThreadContext(context:CoroutineContext,oldState:Job?){active.set(oldState)}
    }
    private suspend fun fixture(expectHeld:Boolean=false,action:suspend(DurableJobEngine,OwnedFileJobJournal,BackendFileWorkspace,java.nio.file.Path)->Unit){
        val root=Files.createTempDirectory("unstarted-managed-")
        val gate=PrivateIoGate.open{}
        var engine:DurableJobEngine?=null
        var retained=false
        try{
            val member=gate.enrollRoot(root){};val context=gate.initializeEvidence{}
            val journal=OwnedFileJobJournal.open(member){}
            val registry=BackendRegistry(emptyList())
            engine=DurableJobEngine.openManaged(registry,journal,journal.managedInputs(context))
            action(engine,journal,BackendFileWorkspace(registry,engine),root)
            if(expectHeld){
                var refused=false
                try{engine.shutdown()}catch(_:Exception){refused=true}
                assertTrue("Unconfirmed original callback publication must retain the actual journal",refused)
                assertNotNull(journal.load())
                held.addAll(listOf(engine,journal,gate,root));retained=true;engine=null
                return
            }
            engine.shutdown();engine=null
            assertTrue(gate.closeAndJoin() is Outcome.Success)
        }finally{if(!retained){engine?.shutdown();gate.closeAndJoin();Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}}
    }
    @Test fun sixtyFiveOriginalReservationsSettleWithoutJournalOrNativeProductionAndRejectCopies()=runBlocking {
        fixture{engine,journal,files,root->
            val before=journal.load()!!
            repeat(65){
                var captured:ManagedInputPreparation?=null
                val reservation=(files.reserveManagedInputPreparation(3){actual->captured=actual} as Outcome.Success).value
                assertSame(captured,reservation)
                assertFalse(Files.exists(root.resolve("managed-${reservation.ref.value}")))
                val copy=object:ManagedInputPreparation{
                    override val ref=reservation.ref
                    override fun snapshot()=reservation.snapshot()
                    override fun abort()=Unit
                }
                assertEquals(FailureCode.INVALID_INPUT,(files.settleUnstartedManagedInput(copy){} as Outcome.Failed).failure.code)
                var receipt:ManagedInputUnstartedSettlement?=null
                assertTrue(files.settleUnstartedManagedInput(reservation){receipt=it} is Outcome.Success)
                assertTrue(files.verifyUnstartedManagedInputSettlement(reservation,receipt!!) is Outcome.Success)
                assertTrue(files.verifyUnstartedManagedInputSettlement(reservation,object:ManagedInputUnstartedSettlement{}) is Outcome.Failed)
                assertTrue(files.verifyUnstartedManagedInputSettlement(copy,receipt!!) is Outcome.Failed)
                assertTrue(files.settleUnstartedManagedInput(reservation){} is Outcome.Failed)
                assertTrue(files.prepareReservedManagedInput(reservation,byteArrayOf(1,2,3)) is Outcome.Failed)
            }
            assertArrayEquals(before,journal.load())
            assertTrue((engine.managedInputs() as Outcome.Success).value.isEmpty())
            assertTrue((engine.jobs() as Outcome.Success).value.isEmpty())
        }
    }
    @Test fun shutdownPreservesOriginalReservationJournalUntilActualUnstartedPublicationAcknowledgement()=runBlocking {
        fixture{engine,journal,files,_->
            val before=journal.load()!!
            val reservation=(files.reserveManagedInputPreparation(0){} as Outcome.Success).value
            val deferred=try{engine.shutdown();error("Original reservation lost its journal")}catch(actual:JobOwnerCloseDeferred){actual}
            assertTrue(engine.recognizesCloseDeferral(deferred))
            val next=try{engine.shutdown();error("Original reservation lost its journal")}catch(actual:JobOwnerCloseDeferred){actual}
            assertFalse(engine.recognizesCloseDeferral(deferred));assertTrue(engine.recognizesCloseDeferral(next))
            assertArrayEquals(before,journal.load())
            assertTrue(files.reserveManagedInputPreparation(0){} is Outcome.Failed)
            assertTrue(files.prepareReservedManagedInput(reservation,byteArrayOf()) is Outcome.Failed)
            var receipt:ManagedInputUnstartedSettlement?=null
            assertTrue(files.settleUnstartedManagedInput(reservation){receipt=it} is Outcome.Success)
            assertTrue(files.verifyUnstartedManagedInputSettlement(reservation,receipt!!) is Outcome.Success)
            assertArrayEquals(before,journal.load())
            engine.shutdown();assertFalse(engine.recognizesCloseDeferral(next))
        }
    }
    @Test fun shutdownPreservesSameSealedInputForOriginalRecoveryReviewAndNativeDurableDisposition()=runBlocking {
        fixture{engine,journal,files,root->
            val reservation=(files.reserveManagedInputPreparation(3){} as Outcome.Success).value
            val prepared=(files.prepareReservedManagedInput(reservation,byteArrayOf(4,7,11)) as Outcome.Success).value
            val originalSeal=prepared.seal;val before=journal.load()!!
            var refused=false
            try{engine.shutdown()}catch(_:java.io.IOException){refused=true}
            assertTrue("Original sealed bytes must not freeze/lose their journal before reviewed disposition",refused)
            assertArrayEquals(before,journal.load())
            assertSame(originalSeal,(files.inspectManagedInput(prepared) as Outcome.Success).value)
            var recovered:PreparedManagedInput?=null
            assertTrue(files.recoverPreparedManagedInput(reservation){recovered=it} is Outcome.Success)
            assertSame(prepared,recovered)
            assertTrue(files.prepareManagedInput(byteArrayOf()){} is Outcome.Failed)
            assertTrue(files.submitManagedInput(OperationRequest.Copy(listOf(originalSeal.source),Location.Local(AbsolutePath("/unused"))),prepared) is Outcome.Failed)
            val unused=(files.reviewManagedInputDiscard(prepared) as Outcome.Success).value
            assertTrue((files.closeManagedInputDiscardReview(unused) as Outcome.Success).value)
            val review=(files.reviewManagedInputDiscard(prepared) as Outcome.Success).value
            assertTrue(files.discardManagedInput(review,ManagedInputDiscardChoice(java.time.Instant.EPOCH,true)) is Outcome.Success)
            assertEquals(ManagedInputPhase.DISPOSED,JournalCodec.decodeImage(journal.load()!!).managedInputs.single().phase)
            assertFalse(Files.exists(root.resolve("managed-${reservation.ref.value}")))
        }
    }
    @Test fun realReservedProductionUsesSameOwnerAndCannotBecomeNoEffect()=runBlocking {
        fixture{engine,journal,files,_->
            val bytes="actual original reserved 界".toByteArray()
            val reservation=(files.reserveManagedInputPreparation(bytes.size.toLong()){} as Outcome.Success).value
            val prepared=(files.prepareReservedManagedInput(reservation,bytes) as Outcome.Success).value
            assertSame(reservation,prepared)
            assertEquals(bytes.size.toLong(),prepared.seal.sizeBytes)
            assertEquals(java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)},prepared.seal.sha256)
            assertEquals(ManagedInputPhase.SEALED,JournalCodec.decodeImage(journal.load()!!).managedInputs.single().phase)
            assertTrue(files.settleUnstartedManagedInput(reservation){} is Outcome.Failed)
            assertTrue(files.prepareReservedManagedInput(reservation,bytes) is Outcome.Failed)
            val review=(engine.reviewManagedInputDiscard(prepared) as Outcome.Success).value
            assertTrue(engine.discardManagedInput(review,ManagedInputDiscardChoice(java.time.Instant.now(),true)) is Outcome.Success)
        }
    }
    @Test fun callbackChildrenActuallyJoinAndSelfSettlementRefusesBeforeCustodyMutex()=runBlocking {
        fixture{_,journal,files,_->
            val before=journal.load()!!
            val childHeld=CompletableDeferred<Unit>();val releaseChild=CompletableDeferred<Unit>()
            val original=AtomicReference<ManagedInputPreparation>()
            val parent=SupervisorJob();val probe=JobProbe();val scope=CoroutineScope(parent+Dispatchers.IO+probe)
            try{
                val reserve=scope.async{
                    files.reserveManagedInputPreparation(0){actual->
                        original.set(actual)
                        runBlocking(NonCancellable){
                            assertEquals(FailureCode.CONFLICT,(files.settleUnstartedManagedInput(actual){} as Outcome.Failed).failure.code)
                        }
                        CoroutineScope(probe.originalOperation()+Dispatchers.IO).launch{childHeld.complete(Unit);releaseChild.await()}
                    }
                }
                withTimeout(5000){childHeld.await()}
                var receipt:ManagedInputUnstartedSettlement?=null
                val settle=scope.async{files.settleUnstartedManagedInput(original.get()){receipt=it}}
                delay(30)
                assertFalse(reserve.isCompleted);assertFalse(settle.isCompleted)
                assertArrayEquals(before,journal.load())
                releaseChild.complete(Unit)
                assertTrue(withTimeout(5000){reserve.await()} is Outcome.Success)
                assertTrue(withTimeout(5000){settle.await()} is Outcome.Success)
                assertTrue(files.verifyUnstartedManagedInputSettlement(original.get(),receipt!!) is Outcome.Success)
            }finally{releaseChild.complete(Unit);parent.cancelAndJoin()}
        }
    }
    internal suspend fun failedReceiptReceiverProof() {
        fixture(expectHeld=true){_,journal,files,_->
            val before=journal.load()!!
            val reservation=(files.reserveManagedInputPreparation(1){} as Outcome.Success).value
            var pending:ManagedInputUnstartedSettlement?=null
            val primary=CancellationException("controlled original receiver")
            try{files.settleUnstartedManagedInput(reservation){pending=it;throw primary};fail()}
            catch(actual:CancellationException){
                var cause:Throwable?=actual;var found=false
                repeat(16){if(cause===primary)found=true;cause=cause?.cause?.takeUnless{it===cause}}
                assertTrue(found)
            }
            assertTrue(files.verifyUnstartedManagedInputSettlement(reservation,pending!!) is Outcome.Failed)
            assertTrue(files.settleUnstartedManagedInput(reservation){} is Outcome.Failed)
            assertTrue(files.prepareReservedManagedInput(reservation,byteArrayOf(1)) is Outcome.Failed)
            assertArrayEquals(before,journal.load())
        }
    }
    @Test fun cancelledOuterDeliveryKeepsActualAcknowledgementAndCannotReenterProduction()=runBlocking {
        fixture{_,journal,files,_->
            val before=journal.load()!!
            val reservation=(files.reserveManagedInputPreparation(0){} as Outcome.Success).value
            val parent=SupervisorJob();val scope=CoroutineScope(parent+Dispatchers.IO)
            val receipt=AtomicReference<ManagedInputUnstartedSettlement>()
            lateinit var caller:Deferred<Unit>
            caller=scope.async(start=CoroutineStart.LAZY){
                files.settleUnstartedManagedInput(reservation){actual->
                    receipt.set(actual)
                    caller.cancel(CancellationException("controlled discarded delivery"))
                }
                currentCoroutineContext().ensureActive()
                fail("Cancelled caller cannot consume the successful acknowledgement")
            }
            try{
                caller.start();withTimeout(5000){caller.join()}
                assertTrue(caller.isCancelled)
                assertTrue(files.verifyUnstartedManagedInputSettlement(reservation,receipt.get()) is Outcome.Success)
                assertTrue(files.prepareReservedManagedInput(reservation,byteArrayOf()) is Outcome.Failed)
                assertArrayEquals(before,journal.load())
            }finally{parent.cancelAndJoin()}
        }
    }
    @Test fun actualOldIssuerReceiptCannotBindAnotherOriginalEngine()=runBlocking {
        lateinit var original:ManagedInputPreparation
        lateinit var receipt:ManagedInputUnstartedSettlement
        fixture{_,_,files,_->
            original=(files.reserveManagedInputPreparation(0){} as Outcome.Success).value
            assertTrue(files.settleUnstartedManagedInput(original){receipt=it} is Outcome.Success)
        }
        fixture{_,_,files,_->
            assertTrue(files.verifyUnstartedManagedInputSettlement(original,receipt) is Outcome.Failed)
            assertTrue(files.prepareReservedManagedInput(original,byteArrayOf()) is Outcome.Failed)
        }
    }
    @Test fun productionEntryFreezesBytesBeforeActualReservationChildJoinAndExcludesNoEffect()=runBlocking {
        fixture{engine,journal,files,_->
            val before=journal.load()!!
            val childHeld=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
            val original=AtomicReference<ManagedInputPreparation>()
            val parent=SupervisorJob();val probe=JobProbe();val scope=CoroutineScope(parent+Dispatchers.IO+probe)
            try{
                val reservation=scope.async{files.reserveManagedInputPreparation(4){actual->
                    original.set(actual)
                    CoroutineScope(probe.originalOperation()+Dispatchers.IO).launch{childHeld.complete(Unit);release.await()}
                }}
                withTimeout(5000){childHeld.await()}
                val bytes=byteArrayOf(1,2,3,4)
                val expected=java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
                // The direct production entry runs to its actual callback-task await.
                val production=scope.async(start=CoroutineStart.UNDISPATCHED){engine.prepareReservedManagedInput(original.get(),bytes)}
                bytes.fill(0)
                assertFalse(production.isCompleted)
                assertEquals(FailureCode.CHANGED,(withTimeout(5000){files.settleUnstartedManagedInput(original.get()) {}} as Outcome.Failed).failure.code)
                assertArrayEquals(before,journal.load())
                release.complete(Unit)
                assertTrue(withTimeout(5000){reservation.await()} is Outcome.Success)
                val cap=(withTimeout(5000){production.await()} as Outcome.Success).value
                assertSame(original.get(),cap);assertEquals(expected,cap.seal.sha256)
                val review=(engine.reviewManagedInputDiscard(cap) as Outcome.Success).value
                assertTrue(engine.discardManagedInput(review,ManagedInputDiscardChoice(java.time.Instant.now(),true)) is Outcome.Success)
            }finally{release.complete(Unit);parent.cancelAndJoin()}
        }
    }
}

class UnstartedManagedReceiptFailureTest {
    @Test fun failedReceiptReceiverStaysHeldAndCannotUpgradeThroughReplayOrPublicToken()=runBlocking {
        UnstartedManagedInputTest().failedReceiptReceiverProof()
    }
}
