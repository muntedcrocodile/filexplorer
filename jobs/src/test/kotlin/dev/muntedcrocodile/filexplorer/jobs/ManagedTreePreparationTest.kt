package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Instant

/** Actual original native journal/namespace; no caller-created catalog ticket fixture. */
class ManagedTreePreparationTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
    /** Denial-only context is copied into the actual independent preparation task.
     * Hold that task before its first metadata operation so caller await MUST suspend. */
    private class PreparationGate(val caller:java.util.concurrent.atomic.AtomicReference<Thread>,
        val entered:java.util.concurrent.CountDownLatch,val release:java.util.concurrent.CountDownLatch):
        ThreadContextElement<Unit>,kotlin.coroutines.AbstractCoroutineContextElement(Key),NegativeRetirementContext {
        companion object Key:kotlin.coroutines.CoroutineContext.Key<PreparationGate>
        override fun updateThreadContext(context:kotlin.coroutines.CoroutineContext){
            if(Thread.currentThread()!==caller.get()){
                entered.countDown();check(release.await(5,java.util.concurrent.TimeUnit.SECONDS))
            }
        }
        override fun restoreThreadContext(context:kotlin.coroutines.CoroutineContext,oldState:Unit){}
    }
    private inner class Fixture {
        val root=Files.createTempDirectory("job-tree-prepare-")
        val privateRoot=Files.createDirectory(root.resolve("private"))
        val user=Files.createDirectory(root.resolve("user"))
        val gate=PrivateIoGate.open{}
        val base=gate.enrollRoot(privateRoot){}
        val member=base.child("jobs",true){}
        val tree=base.child("tree-slot",true){}
        val context=gate.initializeEvidence{}
        val owner=Any()
        val lock=tree.claimFile(".tree:owner",PrivateIoFilePurpose.OWNER_LOCK){}
        val namespace=PrivateArchiveTreeNamespace.open(tree,tree.bindStore(lock,owner),owner,context){}
        val journal=OwnedFileJobJournal.open(member){}
        val events=ArrayList<ManagedTreeRetirement>()
        var eventHook:suspend(ManagedTreeRetirement)->Unit={}
        val disk=DiskBackend()
        var selected:StorageBackend?=null
        var genericPrivateCalls=0
        var beforeDestination:(()->Unit)?=null
        val backend=object:StorageBackend by disk {
            override suspend fun create(parent:DirectoryBinding,rawName:String,kind:CreationKind,guarantee:MutationGuarantee):Outcome<MutationReceipt>{
                beforeDestination?.invoke();return disk.create(parent,rawName,kind,guarantee)
            }
            override fun supportsPrivateOwnedStrictRead()=selected?.supportsPrivateOwnedStrictRead()==true
            override suspend fun openReadPrivateOwnedStrict(request:StrictReadRequest,admission:PrivateReadAdmission,retain:(OwnedStrictRead)->Unit)=
                checkNotNull(selected).openReadPrivateOwnedStrict(request,admission,retain)
            override suspend fun inspect(location:Location):Outcome<DirectoryEntry>{
                if(disk.path(location).startsWith(privateRoot)){genericPrivateCalls++;error("Generic private inspect forbidden")}
                return disk.inspect(location)
            }
            override suspend fun openRead(location:Location,expected:ObjectEvidence?,offset:Long):Outcome<ContentReader>{
                if(disk.path(location).startsWith(privateRoot)){genericPrivateCalls++;error("Generic private read forbidden")}
                return disk.openRead(location,expected,offset)
            }
        }
        lateinit var engine:DurableJobEngine
        suspend fun open(){
            engine=DurableJobEngine.openManaged(BackendRegistry(listOf(backend)),journal,
                journal.managedInputs(context,onSessionReady={managed->
                    val routes=LocalPrivateReadRouter.create(gate,context);routes.register(namespace);routes.register(managed)
                    selected=LocalStorageBackend.configuredPrivateOnly(gate,context,routes)
                }).withTrees(namespace,onTreeRetired={event->
                    val row=JournalCodec.decodeImage(journal.load()!!).managedTrees.single{it.ref==event.admission.ref}
                    assertEquals(ManagedTreePhase.DISPOSED,row.phase)
                    assertNotNull(row.discardCompletedAt)
                    assertTrue(engine.recognizesManagedTreeRetirement(event,event.admission))
                    assertTrue(event.disposition.closeAndJoin() is Outcome.Success)
                    events+=event;eventHook(event)
                }),JobPolicy(MutationGuarantee.CHECKED))
        }
        fun source(bytes:ByteArray=byteArrayOf(1,2,3)):Triple<PrivateArchiveTreeProducer,PrivateArchiveTreeManifest,List<ManagedTreeTargetMetadata>> {
            val p=namespace.begin("exact 界",PrivateArchiveTreeBounds(maxNameBytes=10_000,maxTotalBytes=maxOf(100L,bytes.size.toLong()),
                deadlineNanos=System.nanoTime()+60_000_000_000L)){}
            val directory=p.directory(p.root,"sub"){}
            val writer=p.file(directory,"file",bytes.size.toLong()){}
            var offset=0;while(offset<bytes.size){offset+=writer.write(bytes,offset,minOf(32768,bytes.size-offset))}
            writer.sealAndClose{}
            val manifest=p.sealManifest{}.ok()
            val targets=manifest.entries.map{entry->ManagedTreeTargetMetadata(entry.index,null,entry.directory,
                if(entry.directory)EntryMetadata()else EntryMetadata(mode=Metadata.Reported(PosixMode(0)),modified=Metadata.Reported(Instant.EPOCH)),
                preservePosixMode=false,preserveModificationTime=false)}
            return Triple(p,manifest,targets)
        }
        suspend fun dispose(prepared:PreparedManagedTree):ManagedTreeDiscardReceipt {
            val review=engine.reviewManagedTreeDiscard(prepared).ok()
            return engine.discardManagedTree(review,ManagedTreeDiscardChoice(true,Instant.EPOCH)).ok()
        }
        suspend fun close(){engine.shutdown();gate.closeAndJoin().ok();Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::delete)}}
    }
    @Test fun originalNativePreparationPersistsBeforeDeliveryAndOnlyDurableDispositionHandoffReleasesReuse()=runBlocking {
        val f=Fixture();f.open()
        try{
            repeat(3){
                val(p,m,targets)=f.source()
                var captured:PreparedManagedTree?=null
                val prepared=f.engine.prepareManagedTree(p,m,targets){actual->
                    captured=actual
                    assertEquals(ManagedTreePhase.RESERVED,actual.snapshot().phase)
                    assertTrue(JournalCodec.decodeImage(f.journal.load()!!).managedTrees.none{it.ref==actual.ref})
                    assertTrue(runBlocking(NonCancellable){f.engine.quiesceWorkAndJoin()} is Outcome.Failed)
                }.ok()
                assertSame(captured,prepared)
                val row=JournalCodec.decodeImage(f.journal.load()!!).managedTrees.single{it.ref==prepared.ref}
                assertEquals(ManagedTreePhase.SEALED,row.phase);assertEquals(m.sha256,row.manifestSha256)
                assertEquals(3,row.nodeCount);assertEquals(3L,row.regularBytes);assertNull(row.job)
                assertTrue(f.engine.jobs().ok().isEmpty())
                assertTrue(f.engine.prepareManagedTree(p,m,targets){} is Outcome.Failed)
                val review=f.engine.reviewManagedTreeDiscard(prepared).ok()
                assertTrue(f.engine.closeManagedTreeDiscardReview(review) is Outcome.Success)
                assertTrue(f.engine.discardManagedTree(review,ManagedTreeDiscardChoice(true,Instant.EPOCH)) is Outcome.Failed)
                val receipt=f.dispose(prepared)
                assertEquals(prepared.ref,receipt.ref);assertEquals(m.sha256,receipt.manifestSha256)
                assertEquals(ManagedTreePhase.DISPOSED,prepared.snapshot().phase)
                assertTrue(p.verifyDisposition(f.events.last().disposition) is Outcome.Success)
                assertFalse(Files.exists(rootPath(row.root)))
                assertTrue(f.engine.inspectManagedTree(prepared) is Outcome.Failed)
            }
            assertEquals(3,f.events.size)
            assertEquals(3,JournalCodec.decodeImage(f.journal.load()!!).managedTrees.size)
        }finally{f.close()}
    }
    @Test fun copiedMetadataOrManifestFactsCannotAdmitOrdinaryCopyOrMintRetirementAndCallbackCannotCloseOwnEngine()=runBlocking {
        val f=Fixture();f.open()
        try{
            val(p,m,targets)=f.source()
            val prepared=f.engine.prepareManagedTree(p,m,targets){}.ok()
            val status=prepared.snapshot()
            val request=OperationRequest.Copy(listOf(checkNotNull(status.root)),Location.Local(AbsolutePath("/not-a-target")))
            assertTrue(f.engine.submit(request) is Outcome.Failed)
            f.eventHook={event->
                assertTrue(f.engine.recognizesManagedTreeRetirement(event,prepared))
                val refused=runBlocking(NonCancellable){try{f.engine.shutdown();false}catch(_:Exception){true}}
                assertTrue(refused)
            }
            f.dispose(prepared)
            assertTrue(f.engine.jobs().ok().isEmpty())
        }finally{f.close()}
    }
    @Test fun atomicOriginalPlanClaimAndPerFileReadIntentsExecuteWithNoGenericPrivateIOThenVerifiedDisposition()=runBlocking {
        val f=Fixture();f.open()
        try {
            val bytes=ByteArray(70_001){(it%251).toByte()}
            val(p,m,targets)=f.source(bytes)
            val prepared=f.engine.prepareManagedTree(p,m,targets){}.ok()
            val source=checkNotNull(prepared.snapshot().root)
            val destination=f.disk.location(f.user)
            val actual=f.disk.inspect(destination).ok()
            val request=OperationRequest.Copy(listOf(source),destination,TransferOptions(CopyVerification.SHA256_READ_BACK,false,false),
                DirectoryBinding(DirectoryIdentity(destination,checkNotNull(actual.evidence.objectToken))))
            var destinationEffects=0
            f.beforeDestination={
                destinationEffects++
                val image=JournalCodec.decodeImage(f.journal.load()!!)
                val row=image.managedTrees.single()
                assertEquals(ManagedTreePhase.CLAIMED,row.phase)
                assertEquals(image.jobs.single().id,row.job)
                assertEquals(request,image.jobs.single().request)
                assertEquals(3,image.jobs.single().plan!!.nodes.size)
                assertEquals(m.entries.last().sha256,image.jobs.single().plan!!.nodes.last().sourceSha256)
            }
            val id=f.engine.submitManagedTree(request,prepared).ok()
            val result=withTimeout(15_000){
                while(true){
                    val job=f.engine.jobs().ok().single{it.id==id}
                    if(job.state !in setOf(JobState.QUEUED,JobState.RUNNING))return@withTimeout job
                    delay(2)
                };error("unreachable")
            }
            assertEquals(result.items.flatMap{it.failures}.toString(),JobState.COMPLETED,result.state)
            withTimeout(5000){while(f.engine.inspectManagedTree(prepared).ok().phase!=ManagedTreePhase.SETTLED)delay(2)}
            assertArrayEquals(bytes,Files.readAllBytes(f.user.resolve("exact 界/sub/file")))
            assertTrue(destinationEffects>0);assertEquals(0,f.genericPrivateCalls)
            val row=JournalCodec.decodeImage(f.journal.load()!!).managedTrees.single()
            assertTrue(row.jobScopeJoined&&row.futureReadsFrozen)
            assertEquals(1,row.reads.size)
            assertEquals(ManagedReadPhase.CLOSE_CONFIRMED,row.reads.single().actual.phase)
            assertTrue(row.reads.single().actual.eofObserved)
            assertEquals(bytes.size.toLong(),row.reads.single().actual.observedBytes)
            assertTrue(row.reads.single().actual.readCalls>=4)
            assertTrue(f.engine.submitManagedTree(request,prepared) is Outcome.Failed)
            f.dispose(prepared)
            assertFalse(Files.exists(rootPath(source)))
            assertEquals(1,f.events.size)
        }catch(primary:Throwable){try{f.close()}catch(cleanup:Throwable){primary.addSuppressed(cleanup)};throw primary}
        f.close()
    }
    @Test fun unavailableExactMetadataRefusesBeforeDestinationEffectsAndPreservesOriginalNativeFactsAndAdmission()=runBlocking {
        val f=Fixture();f.open()
        try {
            val(p,m,targets)=f.source()
            val exact=targets.map{it.copy(preservePosixMode=true,policy=ManagedTreeMetadataPolicy.REQUIRE_EXACT)}
            val prepared=f.engine.prepareManagedTree(p,m,exact){}.ok()
            val destination=f.disk.location(f.user)
            val actual=f.disk.inspect(destination).ok()
            val request=OperationRequest.Copy(listOf(checkNotNull(prepared.snapshot().root)),destination,
                TransferOptions(CopyVerification.SHA256_READ_BACK,false,true),DirectoryBinding(DirectoryIdentity(destination,actual.evidence.objectToken!!)))
            f.beforeDestination={error("Unavailable exact metadata must refuse before destination effects")}
            val refusal=f.engine.submitManagedTree(request,prepared) as Outcome.Failed
            assertEquals(FailureCode.UNSUPPORTED,refusal.failure.code)
            assertTrue(f.engine.jobs().ok().isEmpty())
            assertEquals(ManagedTreePhase.SEALED,f.engine.inspectManagedTree(prepared).ok().phase)
            assertEquals(0,Files.list(f.user).use{it.count()}.toInt())
            f.dispose(prepared)
            Unit
        }finally{f.close()}
    }
    @Test fun oneHundredTwentyEightActualNativeFilesUseOriginalPerFileIntentsAndCompleteRealTargetCopy()=runBlocking {
        val f=Fixture();f.open()
        try{
            val count=128
            val producer=f.namespace.begin("many",PrivateArchiveTreeBounds(maxNameBytes=100_000,maxTotalBytes=count.toLong(),
                deadlineNanos=System.nanoTime()+120_000_000_000L)){}
            repeat(count){index->
                val writer=producer.file(producer.root,"file-$index",1){}
                assertEquals(1,writer.write(byteArrayOf((index%251).toByte())))
                writer.sealAndClose{}
            }
            val manifest=producer.sealManifest{}.ok()
            val targets=manifest.entries.map{entry->ManagedTreeTargetMetadata(entry.index,null,entry.directory,
                EntryMetadata(),preservePosixMode=false,preserveModificationTime=false)}
            val prepared=f.engine.prepareManagedTree(producer,manifest,targets){}.ok()
            val source=checkNotNull(prepared.snapshot().root)
            val destination=f.disk.location(f.user);val actual=f.disk.inspect(destination).ok()
            val request=OperationRequest.Copy(listOf(source),destination,TransferOptions(CopyVerification.SHA256_READ_BACK,false,false),
                DirectoryBinding(DirectoryIdentity(destination,actual.evidence.objectToken!!)))
            val start=System.nanoTime()
            val id=f.engine.submitManagedTree(request,prepared).ok()
            val done=withTimeout(60_000){
                while(true){val job=f.engine.jobs().ok().single{it.id==id}
                    if(job.state !in setOf(JobState.QUEUED,JobState.RUNNING))return@withTimeout job
                    delay(5)
                };error("unreachable")
            }
            assertEquals(done.items.flatMap{it.failures}.toString(),JobState.COMPLETED,done.state)
            withTimeout(5000){while(f.engine.inspectManagedTree(prepared).ok().phase!=ManagedTreePhase.SETTLED)delay(2)}
            repeat(count){index->assertArrayEquals(byteArrayOf((index%251).toByte()),Files.readAllBytes(f.user.resolve("many/file-$index")))}
            val row=JournalCodec.decodeImage(f.journal.load()!!).managedTrees.single()
            assertEquals(count,row.reads.size);assertTrue(row.jobScopeJoined&&row.futureReadsFrozen)
            assertTrue(row.reads.all{it.actual.phase==ManagedReadPhase.CLOSE_CONFIRMED&&it.actual.eofObserved&&it.actual.observedBytes==1L})
            assertEquals(0,f.genericPrivateCalls)
            println("ACTUAL_NATIVE_TREE_PIPELINE files=$count elapsedNanos=${System.nanoTime()-start} journalBytes=${f.journal.load()!!.size}")
            f.dispose(prepared)
            assertFalse(Files.exists(rootPath(source)))
            repeat(count){index->assertArrayEquals(byteArrayOf((index%251).toByte()),Files.readAllBytes(f.user.resolve("many/file-$index")))}
        }finally{f.close()}
    }
    @Test fun lostReturnRetainsSameActuallySealedCapabilityWithoutReconstructingItFromFacts()=runBlocking {
        val f=Fixture();f.open()
        val callerThread=java.util.concurrent.atomic.AtomicReference<Thread>()
        val executor=java.util.concurrent.Executors.newSingleThreadExecutor{work->Thread(work,"tree-preparation-caller").also(callerThread::set)}
        val dispatcher=executor.asCoroutineDispatcher()
        val blocked=java.util.concurrent.CountDownLatch(1);val release=java.util.concurrent.CountDownLatch(1)
        val taskEntered=java.util.concurrent.CountDownLatch(1);val taskRelease=java.util.concurrent.CountDownLatch(1)
        try {
            val(p,m,targets)=f.source();val retained=CompletableDeferred<PreparedManagedTree>()
            val caller=async(dispatcher+PreparationGate(callerThread,taskEntered,taskRelease)){f.engine.prepareManagedTree(p,m,targets){prepared->
                retained.complete(prepared)
                executor.execute{blocked.countDown();release.await()}
            }}
            val actual=retained.await()
            withContext(Dispatchers.IO){
                check(taskEntered.await(5,java.util.concurrent.TimeUnit.SECONDS))
                check(blocked.await(5,java.util.concurrent.TimeUnit.SECONDS))
            }
            // Caller is now suspended on the actual task and its dispatcher is
            // blocked. Only the original preparation may finish before cancellation.
            taskRelease.countDown()
            withTimeout(5000){while(actual.snapshot().phase!=ManagedTreePhase.SEALED)delay(1)}
            val cancel=CancellationException("Lost original prepared-tree delivery")
            caller.cancel(cancel);release.countDown()
            try{caller.await();fail("Original cancellation expected")}catch(received:CancellationException){
                assertTrue(generateSequence<Throwable>(received){it.cause}.any{it===cancel})
            }
            caller.join()
            assertEquals(ManagedTreePhase.SEALED,f.engine.inspectManagedTree(actual).ok().phase)
            assertNull(JournalCodec.decodeImage(f.journal.load()!!).managedTrees.single().job)
            assertTrue(f.engine.jobs().ok().isEmpty())
            f.dispose(actual)
            Unit
        }catch(primary:Throwable){
            taskRelease.countDown();release.countDown()
            try{f.close()}catch(cleanup:Throwable){primary.addSuppressed(cleanup)}
            throw primary
        }finally{taskRelease.countDown();release.countDown();dispatcher.close();executor.shutdown()}
        f.close()
    }
    @Test fun selectedGenerationLimitRefusesBeforeDestinationEffectsAndLeavesOriginalPreparationReviewable()=runBlocking {
        val f=Fixture();f.open()
        try {
            val(p,m,targets)=f.source();val prepared=f.engine.prepareManagedTree(p,m,targets){}.ok()
            val destination=f.disk.location(f.user);val actual=f.disk.inspect(destination).ok()
            val request=OperationRequest.Copy(listOf(checkNotNull(prepared.snapshot().root)),destination,
                TransferOptions(CopyVerification.SHA256_READ_BACK,false,false),DirectoryBinding(DirectoryIdentity(destination,actual.evidence.objectToken!!)))
            f.beforeDestination={error("Chosen generation limits must refuse before effects")}
            val result=f.engine.submitManagedTree(request,prepared,JobPolicy(MutationGuarantee.CHECKED,RecursiveJobLimits(maxItems=1))) as Outcome.Failed
            assertEquals(FailureCode.UNSUPPORTED,result.failure.code)
            assertTrue(f.engine.jobs().ok().isEmpty())
            assertEquals(ManagedTreePhase.SEALED,f.engine.inspectManagedTree(prepared).ok().phase)
            f.dispose(prepared)
            Unit
        }finally{f.close()}
    }
    @Test fun workQuiescencePreservesOnlyActualTreeRecoveryReviewAndDispositionNotNewAdmissions()=runBlocking {
        val f=Fixture();f.open()
        try {
            val(p,m,metadata)=f.source();val prepared=f.engine.prepareManagedTree(p,m,metadata){}.ok()
            f.engine.quiesceWorkAndJoin().ok()
            assertEquals(ManagedTreePhase.SEALED,f.engine.inspectManagedTree(prepared).ok().phase)
            assertTrue(f.engine.prepareManagedTree(p,m,metadata){} is Outcome.Failed)
            val unused=f.engine.reviewManagedTreeDiscard(prepared).ok()
            f.engine.closeManagedTreeDiscardReview(unused).ok()
            f.dispose(prepared)
            assertEquals(1,f.events.size)
            Unit
        }finally{f.close()}
    }
    @Test fun actualSourceWorkSeekDescendantSurvivesOriginalEngineClaimReadAndDurableDispositionAcrossReuse()=runBlocking {
        val f=Fixture();f.open()
        try {
            val sourceMember=f.base.child("source-slot",true){}
            val sourceOwner=Any()
            val sourceLock=sourceMember.claimFile(".source:owner",PrivateIoFilePurpose.OWNER_LOCK){}
            val sourceNamespace=PrivateContentNamespace.openArchive(sourceMember,sourceMember.bindStore(sourceLock,sourceOwner),sourceOwner,f.context){}
            val source=sourceNamespace.createArchiveOutput("payload",3,1000){}
            source.write(byteArrayOf(11,22,33));source.seal()
            repeat(2){cycle->
                var producer:PrivateArchiveTreeProducer?=null
                val work=f.namespace.prepareSourceWork("owned",PrivateArchiveTreeBounds(maxNameBytes=10000,maxTotalBytes=3,
                    deadlineNanos=System.nanoTime()+60_000_000_000L),{producer=it}){}
                val manifest=work.run{actual->
                    assertSame(producer,actual)
                    var seek:OwnedPrivateSeekable?=null
                    source.openBorrowedSeekable(PrivateSeekBounds(10,10,10,System.nanoTime()+60_000_000_000L)){
                        seek=it;work.attachSeek(it)
                    }.ok()
                    seek!!.io{channel->
                        val bytes=java.nio.ByteBuffer.allocate(3)
                        assertEquals(3,channel.read(bytes))
                        val writer=actual.file(actual.root,"file",3){}
                        assertEquals(3,writer.write(bytes.array()));writer.sealAndClose{}
                    }
                    work.settleSeek(seek!!).ok()
                    work.io{it.sealManifest{}.ok()}
                }
                assertTrue(work.snapshot().manifestAttempted)
                assertFalse(work.snapshot().sourceJoined)
                val metadata=manifest.entries.map{entry->ManagedTreeTargetMetadata(entry.index,null,entry.directory,
                    EntryMetadata(),preservePosixMode=false,preserveModificationTime=false)}
                val prepared=f.engine.prepareManagedTree(producer!!,manifest,metadata){}.ok()
                val targetPath=Files.createDirectory(f.user.resolve("copy-$cycle"))
                val destination=f.disk.location(targetPath);val actual=f.disk.inspect(destination).ok()
                val request=OperationRequest.Copy(listOf(checkNotNull(prepared.snapshot().root)),destination,
                    TransferOptions(CopyVerification.SHA256_READ_BACK,false,false),
                    DirectoryBinding(DirectoryIdentity(destination,actual.evidence.objectToken!!)))
                val id=f.engine.submitManagedTree(request,prepared).ok()
                val done=withTimeout(15000){
                    while(true){
                        val result=f.engine.jobs().ok().single{it.id==id}
                        if(result.state !in setOf(JobState.QUEUED,JobState.RUNNING))return@withTimeout result
                        delay(2)
                    };error("unreachable")
                }
                assertEquals(done.items.flatMap{it.failures}.toString(),JobState.COMPLETED,done.state)
                withTimeout(5000){while(f.engine.inspectManagedTree(prepared).ok().phase!=ManagedTreePhase.SETTLED)delay(2)}
                assertTrue(work.snapshot().claimAttempted&&work.snapshot().readAttempted)
                val row=JournalCodec.decodeImage(f.journal.load()!!).managedTrees.single{it.ref==prepared.ref}
                assertTrue(row.jobScopeJoined&&row.futureReadsFrozen)
                assertEquals(ManagedReadPhase.CLOSE_CONFIRMED,row.reads.single().actual.phase)
                assertTrue(row.reads.single().actual.eofObserved)
                assertArrayEquals(byteArrayOf(11,22,33),Files.readAllBytes(targetPath.resolve("owned/file")))
                f.dispose(prepared)
                // Consumer/job joins above are separate from the source-work
                // retirement performed by the original disposition freeze.
                assertTrue(work.snapshot().sourceJoined)
                assertTrue(producer!!.verifyDisposition(f.events.last().disposition) is Outcome.Success)
                assertTrue(f.gate.inspectTreeSourceWorks().isEmpty())
                assertArrayEquals(byteArrayOf(11,22,33),Files.readAllBytes(targetPath.resolve("owned/file")))
            }
            assertEquals(0,f.genericPrivateCalls)
            source.dispose{}.ok()
        }catch(primary:Throwable){try{f.close()}catch(cleanup:Throwable){primary.addSuppressed(cleanup)};throw primary}
        f.close()
    }
    /** Kept in a separate test JVM class: intentionally held source/stage bytes and
     * original native owner must survive this failed execution. No forced reset. */
    internal suspend fun interruptedScopeProof() {
        val f=Fixture();f.open()
        val(p,m,metadata)=f.source();val prepared=f.engine.prepareManagedTree(p,m,metadata){}.ok()
        val destination=f.disk.location(f.user);val actual=f.disk.inspect(destination).ok()
        val entered=CompletableDeferred<Unit>()
        f.disk.beforeRead={_,_->entered.complete(Unit);awaitCancellation()}
        val request=OperationRequest.Copy(listOf(checkNotNull(prepared.snapshot().root)),destination,
            TransferOptions(CopyVerification.SHA256_READ_BACK,false,false),DirectoryBinding(DirectoryIdentity(destination,actual.evidence.objectToken!!)))
        val id=f.engine.submitManagedTree(request,prepared).ok()
        withTimeout(5000){entered.await()}
        f.engine.quiesceWorkAndJoin().ok() // Joins actual worker; its finally freezes exact consumer AFTER scope completion.
        val image=JournalCodec.decodeImage(f.journal.load()!!);val row=image.managedTrees.single()
        assertEquals(id,row.job);assertEquals(ManagedTreePhase.SETTLED,row.phase)
        assertTrue(row.futureReadsFrozen&&row.jobScopeJoined)
        assertEquals(ManagedReadPhase.CLOSE_CONFIRMED,row.reads.single().actual.phase)
        assertTrue(row.reads.single().actual.eofObserved)
        assertEquals(JobState.NEEDS_ATTENTION,image.jobs.single().state)
        assertTrue(f.engine.reviewManagedTreeDiscard(prepared) is Outcome.Failed) // Incomplete destination is not verified-completed disposal.
        assertTrue(Files.exists(rootPath(row.root)))
        assertTrue(Files.list(f.user.resolve("exact 界/sub")).use{it.anyMatch{path->path.fileName.toString().startsWith(".stage-")}})
        try{f.engine.shutdown();fail("Original source recovery custody must remain held")}catch(_:java.io.IOException){}
        assertTrue(Files.exists(rootPath(row.root)))
        assertTrue(f.events.isEmpty())
        // Exact native/root/journal references intentionally retained to JVM exit.
    }
    private fun rootPath(source:SourceObject)=java.nio.file.Path.of((source.location as Location.Local).navigationPath.value)
}

class ManagedTreeInterruptedScopeTest {
    @Test fun interruptedOriginalScopeIsJoinedBeforeNativeConsumerFreezeWithoutClaimingSuccessfulCopyOrDisposal()=runBlocking {
        ManagedTreePreparationTest().interruptedScopeProof()
    }
}
