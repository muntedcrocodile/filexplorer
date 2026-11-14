package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Instant

class ManagedIncompleteTreeEffectTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
    @Test fun originalIntentPrecedesNativeAndWholeAcknowledgementPrecedesDurableEventAcrossReuse()=runBlocking<Unit> {
        val path=Files.createTempDirectory("original-incomplete-effect-")
        val gate=PrivateIoGate.open{};val base=gate.enrollRoot(path){}
        val member=base.child("jobs",true){};val tree=base.child("tree",true){}
        val context=gate.initializeEvidence{};val store=Any()
        val lock=tree.claimFile(".tree:owner",PrivateIoFilePurpose.OWNER_LOCK){}
        val ns=PrivateArchiveTreeNamespace.open(tree,tree.bindStore(lock,store),store,context){}
        val journal=OwnedFileJobJournal.open(member){}
        val events=ArrayList<ManagedIncompleteTreeRetirement>()
        var cap:PreparedIncompleteTree?=null;var work:NativeTreeSourceWork?=null
        var cancelAtEvent:Job?=null
        lateinit var engine:DurableJobEngine
        engine=DurableJobEngine.openManaged(BackendRegistry(emptyList()),journal,journal.managedInputs(context).withTrees(ns,
            onIncompleteTreeRetired={event->
                assertSame(cap,event.admission);assertTrue(engine.recognizesIncompleteTreeRetirement(event,checkNotNull(cap)))
                checkNotNull(work).verifyIncompleteDisposition(event.disposition).ok()
                val record=JournalCodec.decodeImage(journal.load()!!).incompleteTrees.single{it.ref==event.admission.ref}
                assertEquals(ManagedIncompleteTreePhase.INCOMPLETE_DISPOSED,record.phase)
                assertEquals(record.completedAt,event.receipt.completedAt)
                assertFalse(Files.exists(path.resolve("tree/partial 界")))
                assertTrue(hasIncompleteTreeRetirementDependencyOnCurrentThread())
                try{runBlocking(NonCancellable){engine.shutdown()};fail("Own retirement closed Engine") }catch(_:java.io.IOException){}
                events+=event
                cancelAtEvent?.cancel(CancellationException("Lost original completed delivery"))
            }))
        repeat(2){cycle->
            work=ns.prepareSourceWork("partial 界",PrivateArchiveTreeBounds(maxNameBytes=10000,maxTotalBytes=10,
                deadlineNanos=System.nanoTime()+60_000_000_000L),{},{},{})
            val original=checkNotNull(work)
            original.run{original.io{p->p.file(p.root,"file",10){}.write(byteArrayOf(3,7,11))}}
            val permit=original.freezeIncompleteForDisposition{}.ok()
            cap=engine.prepareIncompleteTree(original,permit){}.ok()
            val actual=checkNotNull(cap)
            val intent=engine.beginIncompleteTreeDisposition(actual,ManagedIncompleteTreeDiscardChoice(Instant.EPOCH,true)){}.ok()
            assertArrayEquals(byteArrayOf(3,7,11),Files.readAllBytes(path.resolve("tree/partial 界/file")))
            assertNull(original.incompleteDisposition())
            if(cycle==0){
                val receipt=engine.disposeIncompleteTree(actual,intent).ok()
                assertEquals(actual.ref,receipt.ref)
            }else{
                val parent=SupervisorJob();val scope=CoroutineScope(parent+Dispatchers.IO)
                val caller=scope.async(start=CoroutineStart.LAZY){engine.disposeIncompleteTree(actual,intent);currentCoroutineContext().ensureActive();fail("Cancelled delivery consumed receipt")}
                cancelAtEvent=caller
                try{caller.start();withTimeout(5000){caller.join()};assertTrue(caller.isCancelled)}finally{parent.cancelAndJoin()}
                cancelAtEvent=null
            }
            assertEquals(cycle+1,events.size)
            original.verifyIncompleteDisposition(events.last().disposition).ok()
            assertTrue(engine.disposeIncompleteTree(actual,intent) is Outcome.Failed)
            assertTrue(engine.jobs().ok().isEmpty())
        }
        assertEquals(2,JournalCodec.decodeImage(journal.load()!!).incompleteTrees.size)
        engine.shutdown();gate.closeAndJoin().ok()
        path.toFile().deleteRecursively() // Only AFTER actual original gate close ACK.
    }
}

/** Intentionally retained original publication failure; fork exit is not retirement. */
class ManagedIncompleteTreePublicationHeldTest {
    private companion object {val held=ArrayList<Any>()}
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
    @Test fun postDurableEventFailureRetainsOriginalOwnerAndNeverReplaysNativeOrPublisher()=runBlocking {
        val path=Files.createTempDirectory("incomplete-event-held-")
        val gate=PrivateIoGate.open{};val base=gate.enrollRoot(path){}
        val member=base.child("jobs",true){};val tree=base.child("tree",true){}
        val context=gate.initializeEvidence{};val store=Any()
        val lock=tree.claimFile(".tree:owner",PrivateIoFilePurpose.OWNER_LOCK){}
        val ns=PrivateArchiveTreeNamespace.open(tree,tree.bindStore(lock,store),store,context){}
        val journal=OwnedFileJobJournal.open(member){}
        var publications=0;var event:ManagedIncompleteTreeRetirement?=null
        val engine=DurableJobEngine.openManaged(BackendRegistry(emptyList()),journal,journal.managedInputs(context).withTrees(ns,
            onIncompleteTreeRetired={actual->event=actual;publications++;throw java.io.IOException("Controlled original event publication failure")}))
        held.addAll(listOf(path,gate,ns,journal,engine))
        val work=ns.prepareSourceWork("partial",PrivateArchiveTreeBounds(maxNameBytes=10000,maxTotalBytes=10,
            deadlineNanos=System.nanoTime()+60_000_000_000L),{},{},{})
        work.run{work.io{p->p.file(p.root,"file",10){}.write(byteArrayOf(1))}}
        val permit=work.freezeIncompleteForDisposition{}.ok()
        val cap=engine.prepareIncompleteTree(work,permit){}.ok();held.addAll(listOf(work,permit,cap))
        val intent=engine.beginIncompleteTreeDisposition(cap,ManagedIncompleteTreeDiscardChoice(Instant.EPOCH,true)){}.ok()
        assertTrue(engine.disposeIncompleteTree(cap,intent) is Outcome.Failed)
        val actual=checkNotNull(event);held.add(actual)
        work.verifyIncompleteDisposition(actual.disposition).ok()
        assertEquals(ManagedIncompleteTreePhase.INCOMPLETE_DISPOSED,JournalCodec.decodeImage(journal.load()!!).incompleteTrees.single().phase)
        assertEquals(ManagedIncompleteTreePhase.UNKNOWN,engine.inspectIncompleteTree(cap).ok().phase)
        assertFalse(Files.exists(path.resolve("tree/partial")))
        assertTrue(engine.disposeIncompleteTree(cap,intent) is Outcome.Failed);assertEquals(1,publications)
        var failure:Throwable?=null
        try{engine.shutdown();fail("Publication failure falsely retired original Engine")}catch(actualFailure:Exception){failure=actualFailure}
        assertFalse(failure is JobOwnerCloseDeferred);assertNotNull(journal.load())
        // Root must honor the actual Engine close failure. The physical gate
        // cannot certify logical publisher retirement; do not force-close it.
        assertNotNull(journal.load())
    }
}
