package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext

class ManagedPreparationTest {
    private suspend fun disposeOriginal(engine:DurableJobEngine,actual:PreparedManagedInput) {
        val review=(engine.reviewManagedInputDiscard(actual) as Outcome.Success).value
        assertTrue(engine.discardManagedInput(review,ManagedInputDiscardChoice(java.time.Instant.EPOCH,true)) is Outcome.Success)
    }
    private class CompletionFence(val caller:Thread,
        val captured:java.util.concurrent.atomic.AtomicReference<ManagedInputPreparation>,
        val task:java.util.concurrent.atomic.AtomicReference<Job>,
        val known:java.util.concurrent.CountDownLatch,val release:java.util.concurrent.CountDownLatch):
        ThreadContextElement<Unit>,kotlin.coroutines.AbstractCoroutineContextElement(Key),NegativeRetirementContext {
        companion object Key:CoroutineContext.Key<CompletionFence>
        override fun updateThreadContext(context:CoroutineContext){
            if(Thread.currentThread()!==caller&&captured.get()!=null&&task.compareAndSet(null,context[Job])){
                // Actual structured child of the captured Deferred. Cancellation has
                // been observed, but task completion still waits for real cleanup.
                CoroutineScope(checkNotNull(context[Job])+Dispatchers.IO).launch(start=CoroutineStart.UNDISPATCHED){
                    try{awaitCancellation()}finally{withContext(NonCancellable+Dispatchers.IO){
                        known.countDown();check(release.await(5,java.util.concurrent.TimeUnit.SECONDS))
                    }}
                }
            }
        }
        override fun restoreThreadContext(context:CoroutineContext,oldState:Unit){}
    }
    private class ProductionFence(val caller:Thread,val ready:java.util.concurrent.CountDownLatch,
        val captured:java.util.concurrent.atomic.AtomicReference<ManagedInputPreparation>):
        ThreadContextElement<Unit>,kotlin.coroutines.AbstractCoroutineContextElement(Key),NegativeRetirementContext {
        companion object Key:CoroutineContext.Key<ProductionFence>
        override fun updateThreadContext(context:CoroutineContext){
            if(Thread.currentThread()!==caller&&captured.get()!=null)check(ready.await(5,java.util.concurrent.TimeUnit.SECONDS))
        }
        override fun restoreThreadContext(context:CoroutineContext,oldState:Unit){}
    }
    private suspend fun fixture(action: suspend (DurableJobEngine, OwnedFileJobJournal, BackendFileWorkspace) -> Unit) {
        val root = Files.createTempDirectory("managed-preparation-")
        val gate = PrivateIoGate.open {}
        var engine: DurableJobEngine? = null
        try {
            val member = gate.enrollRoot(root) {}; val context = gate.initializeEvidence {}
            val journal = OwnedFileJobJournal.open(member) {}
            val registry = BackendRegistry(emptyList())
            engine = DurableJobEngine.openManaged(registry, journal, journal.managedInputs(context))
            action(engine, journal, BackendFileWorkspace(registry, engine))
            engine.shutdown(); engine = null
            assertTrue(gate.closeAndJoin() is Outcome.Success)
        } finally { engine?.shutdown(); gate.closeAndJoin(); Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
    @Test fun actualNativePreparationCapturesBeforeIntentAndFreezesBytesBeforeCallbackMutation() = runBlocking {
        fixture { engine, journal, files ->
            val original = "frozen actual managed input 界".toByteArray()
            val digest = MessageDigest.getInstance("SHA-256").digest(original).joinToString("") { "%02x".format(it) }
            var actual: ManagedInputPreparation? = null
            val prepared = engine.prepareManagedInput(original) { captured ->
                actual = captured
                assertEquals(ManagedPreparationPhase.RESERVED, captured.snapshot().phase)
                assertTrue(JournalCodec.decodeImage(journal.load()!!).managedInputs.isEmpty())
                original.fill(0)
            } as Outcome.Success
            assertNotNull(actual); assertEquals(actual!!.ref, prepared.value.seal.ref)
            assertEquals(digest, prepared.value.seal.sha256)
            assertEquals(ManagedPreparationPhase.SEALED, actual!!.snapshot().phase)
            val image = JournalCodec.decodeImage(journal.load()!!)
            val row = image.managedInputs.single()
            assertEquals(ManagedInputPhase.SEALED, row.phase)
            assertEquals(prepared.value.seal.source, row.source)
            assertEquals(digest, row.sha256); assertTrue(image.jobs.isEmpty())
            assertEquals(actual!!.ref, (files.managedInputs() as Outcome.Success).value.single().ref)
            assertTrue((engine.jobs() as Outcome.Success).value.isEmpty())
            actual!!.abort() // Completed preparation has no active task to abort or retarget.
            assertEquals(ManagedPreparationPhase.SEALED, actual!!.snapshot().phase)
            disposeOriginal(engine,prepared.value)
        }
    }
    @Test fun retainCancellationBeforeTaskCreatesNoInputRowOrNativeContent() = runBlocking {
        fixture { engine, journal, _ ->
            val before = journal.load()!!; var captured: ManagedInputPreparation? = null
            val cancel = CancellationException("actual preparation callback")
            try { engine.prepareManagedInput(byteArrayOf(1, 2, 3)) { captured = it; throw cancel }; fail() }
            catch (actual: CancellationException) {
                var cause: Throwable? = actual; var original = false
                repeat(16) { if (cause === cancel) original = true; cause = cause?.cause?.takeUnless { it === cause } }
                assertTrue(original)
            }
            assertNotNull(captured); assertArrayEquals(before, journal.load())
            assertTrue((engine.managedInputs() as Outcome.Success).value.isEmpty())
        }
    }
    @Test fun facadeCopiesInputAndLegacyEngineRefusesWithoutInvokingCallback() = runBlocking {
        val root = Files.createTempDirectory("legacy-managed-refusal-")
        var engine: DurableJobEngine? = null
        try {
            val registry = BackendRegistry(emptyList())
            engine = DurableJobEngine.open(registry, FileJobJournal(root.resolve("journal")))
            var callbacks = 0
            val files = BackendFileWorkspace(registry, engine)
            assertEquals(FailureCode.UNSUPPORTED, (files.prepareManagedInput(byteArrayOf(1)) { callbacks++ } as Outcome.Failed).failure.code)
            val source=StrictReadRequest(SourceObject(Location.Local(AbsolutePath("/unused/private-source")),ObjectEvidence("object","revision",Metadata.Reported(0L))),1)
            assertEquals(FailureCode.UNSUPPORTED,(files.prepareManagedInputFrom(source,object:PrivateReadAdmission{}){callbacks++} as Outcome.Failed).failure.code)
            assertEquals(0, callbacks); assertTrue((engine.jobs() as Outcome.Success).value.isEmpty())
        } finally { engine?.shutdown(); Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }
    @Test fun discardedSealedReturnRetainsSameActualPreparationAndNoJobIsInvented() = runBlocking {
        fixture { engine, journal, files ->
            val executor = Executors.newSingleThreadExecutor()
            val pending = ConcurrentLinkedQueue<Runnable>()
            val lock = Any(); var held = false
            val dispatcher = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) = synchronized(lock) {
                    if (held) pending.add(block) else executor.execute(block)
                    Unit
                }
            }
            val parent = SupervisorJob()
            val actual = java.util.concurrent.atomic.AtomicReference<ManagedInputPreparation>()
            val releaseProducer=java.util.concurrent.CountDownLatch(1)
            val callerThread=executor.submit<Thread>{Thread.currentThread()}.get(5,java.util.concurrent.TimeUnit.SECONDS)
            val callerScope = CoroutineScope(parent + dispatcher + ProductionFence(callerThread,releaseProducer,actual))
            val caller = callerScope.launch {
                engine.prepareManagedInput("discarded actual return".toByteArray()) {
                    actual.set(it); synchronized(lock) { held = true }
                }
            }
            // Queued behind the original caller. The producer cannot finish until that
            // caller has suspended in await and this exact executor runs the fence.
            executor.execute{releaseProducer.countDown()}
            try {
                withTimeout(5000) { while (actual.get()?.snapshot()?.phase != ManagedPreparationPhase.SEALED) delay(2) }
                assertFalse(caller.isCompleted)
                caller.cancel()
            } finally {
                releaseProducer.countDown()
                synchronized(lock) { held = false; while (true) executor.execute(pending.poll() ?: break) }
                withTimeout(5000) { caller.cancelAndJoin() }
                parent.cancel(); executor.shutdown()
            }
            assertEquals(ManagedPreparationPhase.SEALED, actual.get()!!.snapshot().phase)
            val durable = JournalCodec.decodeImage(journal.load()!!).managedInputs.single()
            assertEquals(actual.get()!!.ref, durable.ref); assertEquals(ManagedInputPhase.SEALED, durable.phase)
            assertEquals(actual.get()!!.ref, (engine.managedInputs() as Outcome.Success).value.single().ref)
            assertTrue((engine.jobs() as Outcome.Success).value.isEmpty())
            assertTrue(engine.quiesceWorkAndJoin() is Outcome.Success)
            var recovered:PreparedManagedInput?=null
            assertTrue(files.recoverPreparedManagedInput(actual.get()!!){recovered=it} is Outcome.Success)
            assertSame(actual.get(),recovered)
            assertEquals(durable.source,recovered!!.seal.source)
            assertEquals(1,JournalCodec.decodeImage(journal.load()!!).managedInputs.size)
            assertTrue(JournalCodec.decodeImage(journal.load()!!).jobs.isEmpty())
            disposeOriginal(engine,checkNotNull(recovered))
        }
    }
    @Test fun copiedPreparationAndDisposedOriginalRefuseBeforeCapabilityDelivery()=runBlocking {
        fixture { engine, journal, files ->
            var original:ManagedInputPreparation?=null
            val prepared=(engine.prepareManagedInput(byteArrayOf(1,2,3)){original=it} as Outcome.Success).value
            val copied=object:ManagedInputPreparation {
                override val ref=original!!.ref
                override fun snapshot()=original!!.snapshot()
                override fun abort()=Unit
            }
            var callbacks=0
            assertEquals(FailureCode.INVALID_INPUT,(files.recoverPreparedManagedInput(copied){callbacks++} as Outcome.Failed).failure.code)
            val before=journal.load()!!
            assertTrue(files.recoverPreparedManagedInput(original!!){assertSame(prepared,it);callbacks++} is Outcome.Success)
            assertArrayEquals(before,journal.load());assertEquals(1,callbacks)
            val review=(engine.reviewManagedInputDiscard(prepared) as Outcome.Success).value
            assertTrue(engine.discardManagedInput(review,ManagedInputDiscardChoice(java.time.Instant.EPOCH,true)) is Outcome.Success)
            assertTrue(files.recoverPreparedManagedInput(original!!){callbacks++} is Outcome.Failed)
            assertEquals(1,callbacks);assertTrue((engine.jobs() as Outcome.Success).value.isEmpty())
        }
    }
    @Test fun cancelledActualDeferredAfterPrivateNativeAndDurableAcknowledgementStillRequiresJoinBeforeRecovery()=runBlocking {
        fixture { engine, journal, files ->
            val executor=Executors.newSingleThreadExecutor();val dispatcher=executor.asCoroutineDispatcher()
            val callerThread=executor.submit<Thread>{Thread.currentThread()}.get(5,java.util.concurrent.TimeUnit.SECONDS)
            val captured=java.util.concurrent.atomic.AtomicReference<ManagedInputPreparation>()
            val actualTask=java.util.concurrent.atomic.AtomicReference<Job>()
            val known=java.util.concurrent.CountDownLatch(1);val release=java.util.concurrent.CountDownLatch(1)
            val parent=SupervisorJob()
            val caller=CoroutineScope(parent+dispatcher+CompletionFence(callerThread,captured,actualTask,known,release)).launch {
                engine.prepareManagedInput("known exact Native bytes".toByteArray()){captured.set(it)}
            }
            try{
                withTimeout(5000){while(captured.get()?.snapshot()?.phase!=ManagedPreparationPhase.SEALED)delay(2)}
                caller.cancel(CancellationException("lost original prepared delivery"))
                assertTrue(withContext(Dispatchers.IO){known.await(5,java.util.concurrent.TimeUnit.SECONDS)})
                assertTrue(actualTask.get().isCancelled)
                assertFalse(caller.isCompleted);assertFalse(actualTask.get().isCompleted)
                var recovered:PreparedManagedInput?=null
                val recovery=async{files.recoverPreparedManagedInput(captured.get()){recovered=it}}
                yield();assertFalse(recovery.isCompleted)
                release.countDown();withTimeout(5000){caller.join()}
                assertTrue(withTimeout(5000){recovery.await()} is Outcome.Success)
                assertTrue(actualTask.get().isCancelled);assertTrue(actualTask.get().isCompleted)
                assertSame(captured.get(),recovered)
                assertEquals(ManagedInputPhase.SEALED,JournalCodec.decodeImage(journal.load()!!).managedInputs.single().phase)
                assertTrue(JournalCodec.decodeImage(journal.load()!!).jobs.isEmpty())
                disposeOriginal(engine,checkNotNull(recovered))
            }finally{release.countDown();caller.cancelAndJoin();parent.cancel();dispatcher.close()}
        }
    }
}
