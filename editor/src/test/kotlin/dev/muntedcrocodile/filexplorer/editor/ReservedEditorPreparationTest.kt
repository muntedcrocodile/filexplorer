package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.IdentityHashMap
import java.util.UUID

/** Actual Native journal/catalog, controlled host source and in-memory draft
 * records. NOT proof of App Gate persistence/view/lease implementation. */
private fun <T> Outcome<T>.reservedOk():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}

class ReservedEditorPreparationTest {
    private class Fixture {
        val root=Files.createTempDirectory("reserved-editor-")
        val privateRoot=Files.createDirectory(root.resolve("private"))
        val target=Files.writeString(root.resolve("target"),"original")
        val gate=PrivateIoGate.open{}
        val member=gate.enrollRoot(privateRoot){}
        val context=gate.initializeEvidence{}
        val journal=OwnedFileJobJournal.open(member){}
        val disk=DiskBackend()
        val registry=BackendRegistry(listOf(disk))
        val scopeJob=SupervisorJob()
        val scope=CoroutineScope(scopeJob+Dispatchers.IO)
        lateinit var engine:DurableJobEngine
        lateinit var files:FileWorkspace
        lateinit var editor:EditorService
        var draft:DraftId by kotlin.properties.Delegates.notNull()
        val records=HashMap<DraftId,DraftRecord>()
        var afterReserve:(()->Unit)?=null
        var afterReceipt:(()->Unit)?=null
        var refuseOpening=false;var failReceipt=false
        var prepares=0;var settlements=0;var legacy=0
        private class Row(val bytes:Long,val digest:Digest):OwnedEditorInput {
            val id=UUID.randomUUID().toString()
            var task:Deferred<Unit>?=null;var core:ManagedInputPreparation?=null
            var invoked=false;var attempted=false
            var settleTask:Deferred<Unit>?=null;var receipt:Receipt?=null
            override fun snapshot()=EditorInputSnapshot(id,EditorInputPhase.PREPARING,bytes,null,false,null)
        }
        private class Receipt(val original:Row,val core:ManagedInputUnstartedSettlement):OwnedEditorInputUnstartedSettlement {var ack=false}
        private val rows=IdentityHashMap<OwnedEditorInput,Row>()
        val store=object:DraftStore {
            override suspend fun ids()=records.keys.toList()
            override suspend fun load(id:DraftId)=records[id]
            override suspend fun commit(record:DraftRecord){records[record.id]=record}
            override suspend fun stage(bytes:ByteArray):PrivateEditorInput{legacy++;error("No legacy staging")}
            override suspend fun stageOwned(bytes:ByteArray,retain:(OwnedEditorInput)->Unit):PrivateEditorInput{legacy++;error("No legacy fallback")}
            override fun reserveOwnedInput(expectedBytes:Long,expectedDigest:Digest,retain:(OwnedEditorInput)->Unit):Outcome<OwnedEditorInput>{
                if(refuseOpening)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Controlled missing reservation opening"))
                val row=Row(expectedBytes,expectedDigest);synchronized(rows){rows[row]=row}
                val task=scope.async(context=currentEditorReservationNegatives(),start=CoroutineStart.LAZY){
                    files.reserveManagedInputPreparation(expectedBytes){row.core=it}.reservedOk()
                    Unit
                }
                row.task=task
                try{retain(row);afterReserve?.invoke()}finally{task.start()}
                return Outcome.Success(row)
            }
            override suspend fun prepareReservedOwnedInput(original:OwnedEditorInput,bytes:ByteArray):PrivateEditorInput{
                prepares++
                synchronized(rows){checkNotNull(rows[original]).invoked=true}
                error("This fixture exercises pre-production cancellation only")
            }
            override suspend fun settleUnstartedOwnedInput(original:OwnedEditorInput,retain:(OwnedEditorInputUnstartedSettlement)->Unit):Outcome<Unit>{
                val row=synchronized(rows){checkNotNull(rows[original]).also{check(!it.invoked&&!it.attempted);it.attempted=true}}
                settlements++
                val task=scope.async(context=currentCoroutineContext().negativeRetirementContext(),start=CoroutineStart.LAZY){
                    withContext(NonCancellable){
                        checkNotNull(row.task).await()
                        val core=checkNotNull(row.core)
                        var actual:ManagedInputUnstartedSettlement?=null
                        files.settleUnstartedManagedInput(core){actual=it}.reservedOk()
                        files.verifyUnstartedManagedInputSettlement(core,checkNotNull(actual)).reservedOk()
                        val receipt=Receipt(row,checkNotNull(actual));row.receipt=receipt
                        retain(receipt);afterReceipt?.invoke()
                        if(failReceipt)throw java.io.IOException("Controlled outer publication failure")
                        receipt.ack=true
                    }
                }
                row.settleTask=task;task.start();task.await()
                return Outcome.Success(Unit)
            }
            override suspend fun verifyUnstartedOwnedInputSettlement(original:OwnedEditorInput,actual:OwnedEditorInputUnstartedSettlement):Outcome<Unit>{
                val row=synchronized(rows){rows[original]}?:return Outcome.Failed(Failure(FailureCode.CHANGED,"Foreign original opening"))
                try{checkNotNull(row.settleTask).await()}catch(_:Throwable){return Outcome.Failed(Failure(FailureCode.IO,"Original outer publication held"))}
                val receipt=actual as? Receipt?:return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Foreign receipt"))
                if(receipt!==row.receipt||receipt.original!==row||!receipt.ack)return Outcome.Failed(Failure(FailureCode.CHANGED,"Original receipt unacknowledged"))
                return files.verifyUnstartedManagedInputSettlement(checkNotNull(row.core),receipt.core)
            }
            override suspend fun validate(input:PrivateEditorInput)=error("No prepared input")
            override suspend fun release(input:PrivateEditorInput)=error("No input deletion")
            override fun close(){check(synchronized(rows){rows.values.all{it.receipt?.ack==true}})}
        }
        suspend fun open(){
            engine=DurableJobEngine.openManaged(registry,journal,journal.managedInputs(context),JobPolicy(MutationGuarantee.CHECKED))
            files=BackendFileWorkspace(registry,engine)
            editor=EditorService.withOwnedInputReservations(files,store)
            draft=(editor.open(disk.location(target)).reservedOk() as OpenedDocument.Editable).id
            editor.edit(draft,TextRange(0,8),"changed 界").reservedOk()
        }
        suspend fun cancelBeforeProduction():String {
            lateinit var save:Deferred<Outcome<EditorSnapshot>>
            afterReserve={
                runBlocking(NonCancellable){assertEquals(FailureCode.CONFLICT,(editor.snapshot(draft) as Outcome.Failed).failure.code)}
                save.cancel(CancellationException("Controlled pre-production cancellation"))
            }
            save=scope.async(start=CoroutineStart.LAZY){editor.save(draft,SavePolicy.EXPLICIT_NON_ATOMIC_RISK)}
            save.start();withTimeout(5000){save.join()};assertTrue(save.isCancelled)
            assertEquals(0,prepares);assertEquals(0,legacy)
            return editor.inputPreparationAttention(draft).single().id
        }
        suspend fun close(held:Boolean=false){
            if(held){assertTrue(editor.beginRetirement() is Outcome.Failed)}else editor.close()
            scopeJob.cancelAndJoin();engine.shutdown()
            assertTrue(gate.closeAndJoin() is Outcome.Success)
            Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}
        }
    }
    @Test fun actualIssuerNoProductionAcknowledgementRetiresOnlyOriginalContext()=runBlocking {
        val f=Fixture();f.open()
        try{
            val id=f.cancelBeforeProduction()
            assertEquals(FailureCode.CONFLICT,(f.editor.beginRetirement() as Outcome.Failed).failure.code)
            assertEquals("changed 界",f.editor.snapshot(f.draft).reservedOk().text)
            f.editor.settleUnstartedInputPreparation(id).reservedOk()
            assertTrue(f.editor.inputPreparationAttention(f.draft).isEmpty())
            assertTrue(f.editor.settleUnstartedInputPreparation(id) is Outcome.Failed)
            assertTrue(f.engine.managedInputs().reservedOk().isEmpty())
            assertTrue(f.engine.jobs().reservedOk().isEmpty());assertEquals("original",Files.readString(f.target))
            assertEquals(1,f.settlements)
        }finally{f.close()}
    }
    @Test fun discardedOuterAcknowledgementUsesRetainedExactReceiptWithoutSecondSettlement()=runBlocking {
        val f=Fixture();f.open()
        try{
            val id=f.cancelBeforeProduction()
            val parent=SupervisorJob();val scope=CoroutineScope(parent+Dispatchers.IO)
            lateinit var caller:Deferred<Outcome<Unit>>
            f.afterReceipt={caller.cancel(CancellationException("Controlled lost outer ACK"))}
            caller=scope.async(start=CoroutineStart.LAZY){f.editor.settleUnstartedInputPreparation(id)}
            try{caller.start();withTimeout(5000){caller.join()};assertTrue(caller.isCancelled)}finally{parent.cancelAndJoin()}
            f.editor.settleUnstartedInputPreparation(id).reservedOk()
            assertEquals(1,f.settlements);assertTrue(f.editor.inputPreparationAttention(f.draft).isEmpty())
            assertEquals("original",Files.readString(f.target))
        }finally{f.close()}
    }
    @Test fun failedOuterPublicationNeverBecomesNoOpSuccessOrContextRetirement()=runBlocking {
        val f=Fixture();f.open()
        try{
            val id=f.cancelBeforeProduction();f.failReceipt=true
            assertTrue(f.editor.settleUnstartedInputPreparation(id) is Outcome.Failed)
            assertTrue(f.editor.settleUnstartedInputPreparation(id) is Outcome.Failed)
            assertEquals(1,f.settlements);assertTrue(f.editor.beginRetirement() is Outcome.Failed)
            assertEquals(1,f.editor.inputPreparationAttention(f.draft).size)
            assertEquals("original",Files.readString(f.target))
        }finally{f.close(held=true)} // Logical held fixture is not asserted retired by Native teardown.
    }
    @Test fun explicitUnsupportedWithoutOpeningCannotFallbackOrProveNoEffect()=runBlocking {
        val f=Fixture();f.open();f.refuseOpening=true
        try{
            assertEquals(FailureCode.UNSUPPORTED,(f.editor.save(f.draft,SavePolicy.EXPLICIT_NON_ATOMIC_RISK) as Outcome.Failed).failure.code)
            val attention=f.editor.inputPreparationAttention(f.draft).single()
            assertNull(attention.input)
            assertEquals(FailureCode.AMBIGUOUS_OUTCOME,(f.editor.settleUnstartedInputPreparation(attention.id) as Outcome.Failed).failure.code)
            assertEquals(0,f.prepares);assertEquals(0,f.legacy);assertEquals(0,f.settlements)
            assertTrue(f.editor.beginRetirement() is Outcome.Failed)
        }finally{f.close(held=true)}
    }
}
