package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

class ManagedIncompleteTreeCodecTest {
    private fun row()=ManagedIncompleteTreeRecord(ManagedIncompleteTreeRef("original"),ManagedIncompleteTreePhase.PROVEN,"partial 界",2,"native-incomplete-v1:7")
    @Test fun fifteenPreservesIncompleteFactsAndEveryOlderProjectionRefusesToDropThem(){
        val image=JobJournalImage(emptyList(),emptyList(),incompleteTrees=listOf(row()))
        assertEquals(image,JournalCodec.decodeImage(JournalCodec.encodeImage(image,15)))
        for(version in 9..14)assertThrows(IllegalArgumentException::class.java){JournalCodec.encodeImage(image,version)}
        assertThrows(IllegalArgumentException::class.java){JournalCodec.decode(JournalCodec.encodeImage(image,15))}
        val old=JournalCodec.encodeImage(JobJournalImage(emptyList(),emptyList()),14)
        assertTrue(JournalCodec.decodeImage(old).incompleteTrees.isEmpty())
        assertArrayEquals(old,JournalCodec.encodeImage(JournalCodec.decodeImage(old),14))
    }
    @Test fun malformedAndIncoherentIncompleteFactsNeverBecomeRecords(){
        val valid=row()
        for(invalid in listOf(valid.copy(rawRootName="../outside"),valid.copy(rawRootName="\uD800"),
            valid.copy(entriesIncludingRoot=10002),valid.copy(proofSerial="bad\u0000serial"),
            valid.copy(phase=ManagedIncompleteTreePhase.RESERVED),valid.copy(phase=ManagedIncompleteTreePhase.INCOMPLETE_DISPOSING),
            valid.copy(phase=ManagedIncompleteTreePhase.INCOMPLETE_DISPOSED,acceptedAt=Instant.EPOCH))){
            assertThrows(Exception::class.java){JournalCodec.encodeImage(JobJournalImage(emptyList(),emptyList(),incompleteTrees=listOf(invalid)),15)}
        }
        val duplicate=JobJournalImage(emptyList(),emptyList(),incompleteTrees=listOf(valid,valid))
        assertThrows(IllegalArgumentException::class.java){JournalCodec.encodeImage(duplicate,15)}
    }
    @Test fun reopenedProofAndIntentFactsAreUnknownAndNeverLiveCapabilities(){
        val proof=row();val intent=proof.copy(phase=ManagedIncompleteTreePhase.INCOMPLETE_DISPOSING,acceptedAt=Instant.EPOCH)
        assertEquals(ManagedIncompleteTreePhase.UNKNOWN,proof.afterRestart().phase)
        assertEquals(ManagedIncompleteTreePhase.UNKNOWN,intent.afterRestart().phase)
        assertEquals(intent.acceptedAt,intent.afterRestart().acceptedAt)
        val complete=intent.copy(phase=ManagedIncompleteTreePhase.INCOMPLETE_DISPOSED,completedAt=Instant.EPOCH.plusSeconds(1))
        assertEquals(complete,complete.afterRestart()) // Historical facts, never an actual Native actor/event.
    }
}

/** Actual original Native journal/catalog/work/proof. Effects remain absent, so
 * this dedicated JVM retains the original root/bytes; exit is NOT retirement. */
class ManagedIncompleteTreeIntentTest {
    private companion object {val held=ArrayList<Any>()}
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
    @Test fun originalNativeProofBindsBeforeDeliveryAndLostIntentReplyKeepsOnlySameDurableIntent()=runBlocking {
        val path=Files.createTempDirectory("original-incomplete-intent-")
        val gate=PrivateIoGate.open{}
        val base=gate.enrollRoot(path){};val member=base.child("jobs",true){};val tree=base.child("tree",true){}
        val context=gate.initializeEvidence{};val store=Any()
        val lock=tree.claimFile(".tree:owner",PrivateIoFilePurpose.OWNER_LOCK){}
        val ns=PrivateArchiveTreeNamespace.open(tree,tree.bindStore(lock,store),store,context){}
        val journal=OwnedFileJobJournal.open(member){}
        val engine=DurableJobEngine.openManaged(BackendRegistry(emptyList()),journal,journal.managedInputs(context).withTrees(ns))
        held.addAll(listOf(path,gate,engine,journal,ns)) // Before any source/proof work.
        val charged=AtomicLong()
        val work=ns.prepareSourceWork("partial 界",PrivateArchiveTreeBounds(maxNameBytes=10000,maxTotalBytes=10,
            deadlineNanos=System.nanoTime()+60_000_000_000L),{charged.addAndGet(it.toLong());Unit},{},{})
        work.run{work.io{p->p.file(p.root,"file",10){}.write(byteArrayOf(3,7,11))}}
        var opening:NativeIncompleteTreeOpening?=null
        val permit=work.freezeIncompleteForDisposition{opening=it}.ok()
        assertSame(permit,opening!!.confirmedPermit());assertTrue(charged.get()>0)
        var captured:PreparedIncompleteTree?=null
        val cap=engine.prepareIncompleteTree(work,permit){actual->
            captured=actual;assertEquals(ManagedIncompleteTreePhase.RESERVED,actual.snapshot().phase)
            assertTrue(JournalCodec.decodeImage(journal.load()!!).incompleteTrees.isEmpty())
            try{runBlocking(NonCancellable){engine.shutdown()};fail("Own metadata callback closed Engine") }catch(_:java.io.IOException){}
        }.ok()
        assertSame(captured,cap)
        val proven=JournalCodec.decodeImage(journal.load()!!).incompleteTrees.single()
        assertEquals(ManagedIncompleteTreePhase.PROVEN,proven.phase)
        assertEquals("partial 界",proven.rawRootName);assertEquals(2,proven.entriesIncludingRoot)
        assertTrue(engine.prepareIncompleteTree(work,permit){fail("Duplicate binding callback")} is Outcome.Failed)
        assertTrue(engine.beginIncompleteTreeDisposition(cap,ManagedIncompleteTreeDiscardChoice(Instant.EPOCH,false)){fail()} is Outcome.Failed)
        var intent:ManagedIncompleteTreeDispositionIntent?=null
        val primary=CancellationException("Lost original durable intent delivery")
        val parent=SupervisorJob();val scope=CoroutineScope(parent+Dispatchers.IO)
        lateinit var caller:Deferred<Unit>
        caller=scope.async(start=CoroutineStart.LAZY){
            engine.beginIncompleteTreeDisposition(cap,ManagedIncompleteTreeDiscardChoice(Instant.EPOCH,true)){actual->
                intent=actual;assertSame(cap,actual.admission)
                assertEquals(ManagedIncompleteTreePhase.PROVEN,JournalCodec.decodeImage(journal.load()!!).incompleteTrees.single().phase)
                caller.cancel(primary)
            }
            currentCoroutineContext().ensureActive();fail("Cancelled caller consumed intent")
        }
        try{caller.start();withTimeout(5000){caller.join()};assertTrue(caller.isCancelled)}finally{parent.cancelAndJoin()}
        assertSame(intent,engine.retainedIncompleteTreeIntent(cap).ok())
        engine.verifyIncompleteTreeIntent(cap,checkNotNull(intent)).ok()
        val durable=JournalCodec.decodeImage(journal.load()!!).incompleteTrees.single()
        assertEquals(ManagedIncompleteTreePhase.INCOMPLETE_DISPOSING,durable.phase);assertEquals(Instant.EPOCH,durable.acceptedAt)
        assertNull(durable.completedAt);assertTrue(engine.jobs().ok().isEmpty())
        assertTrue(engine.beginIncompleteTreeDisposition(cap,ManagedIncompleteTreeDiscardChoice(Instant.EPOCH,true)){fail("No replay")} is Outcome.Failed)
        assertArrayEquals(byteArrayOf(3,7,11),Files.readAllBytes(path.resolve("tree/partial 界/file")))
        val deferred=try{engine.shutdown();error("Original incomplete owner retired without Native effects")}catch(actual:JobOwnerCloseDeferred){actual}
        assertTrue(engine.recognizesCloseDeferral(deferred));assertNotNull(journal.load())
        assertTrue(gate.closeAndJoin() is Outcome.Failed)
    }
}
