package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Instant

/** Actual native archive grant -> distinct catalog production -> real worker/readback.
 * The remote adapter is a controlled host disk projection, not protocol acceptance. */
class ManagedCopyTest {
    private companion object { val held=ArrayList<Any>() } // Dedicated held class; exit is NOT closure.
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
    private inner class Fixture {
        val root=Files.createTempDirectory("managed-copy-")
        val privateRoot=Files.createDirectory(root.resolve("private"))
        val user=Files.createDirectory(root.resolve("user"))
        val gate=PrivateIoGate.open{}
        val parent=gate.enrollRoot(privateRoot){}
        val member=parent.child("jobs",true){}
        val context=gate.initializeEvidence{}
        val archiveMember=parent.child("archive",true){}
        val archiveOwner=Any()
        val archiveLock=archiveMember.claimFile(".archive:owner",PrivateIoFilePurpose.OWNER_LOCK){}
        val archive=PrivateContentNamespace.openArchive(archiveMember,archiveMember.bindStore(archiveLock,archiveOwner),archiveOwner,context){}
        val journal=OwnedFileJobJournal.open(member){}
        val disk=InterpretedDiskBackend(user,RemoteProtocol.SMB3).apply{maxReadChunk=32768}
        val remote=OwnedInterpretedDiskBackend(disk)
        var selected:StorageBackend?=null
        var genericCalls=0
        var beforePrivateRead:(suspend ()->Unit)?=null
        val local=object:StorageBackend by LocalStorageBackend(){
            override fun supportsPrivateOwnedStrictRead()=selected?.supportsPrivateOwnedStrictRead()==true
            override suspend fun openReadPrivateOwnedStrict(request:StrictReadRequest,admission:PrivateReadAdmission,retain:(OwnedStrictRead)->Unit):Outcome<Unit>{
                beforePrivateRead?.invoke()
                return checkNotNull(selected).openReadPrivateOwnedStrict(request,admission,retain)
            }
            override suspend fun inspect(location:Location):Outcome<DirectoryEntry>{genericCalls++;return checkNotNull(selected).inspect(location)}
            override suspend fun openRead(location:Location,expected:ObjectEvidence?,offset:Long):Outcome<ContentReader>{genericCalls++;return checkNotNull(selected).openRead(location,expected,offset)}
        }
        val registry=BackendRegistry(listOf(local,remote))
        var source:PrivateContentProducer?=null
        lateinit var engine:DurableJobEngine
        suspend fun open(){
            engine=DurableJobEngine.openManaged(registry,journal,journal.managedInputs(context,onSessionReady={actual->
                val routes=LocalPrivateReadRouter.create(gate,context);routes.register(archive);routes.register(actual)
                selected=LocalStorageBackend.configuredPrivateOnly(gate,context,routes)
            }))
        }
        suspend fun done(id:JobId):JobSnapshot=withTimeout(30_000){
            while(true){
                val job=engine.jobs().ok().single{it.id==id}
                if(job.state !in setOf(JobState.QUEUED,JobState.RUNNING))return@withTimeout job
                delay(2)
            };error("unreachable")
        }
        fun request(prepared:PreparedManagedInput,name:String):OperationRequest.Copy {
            val parent=disk.entry(disk.location(user))
            return OperationRequest.Copy(listOf(prepared.seal.source),parent.location,
                TransferOptions(CopyVerification.SHA256_READ_BACK,false,false),observedPath=ObservedPathConsent(emptyList(),
                    ObservedPathDirectory(parent.location,PathObservation.from(parent)),Instant.EPOCH,
                    ObservedPathLimits(maxBytes=1_000_000),disk.kind),destinationRawName=name)
        }
        suspend fun close(){source?.dispose{}?.ok();source=null;engine.shutdown();gate.closeAndJoin().ok();Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
        suspend fun disposeOriginal(actual:PreparedManagedInput) {
            withTimeout(5000){while(JournalCodec.decodeImage(journal.load()!!).managedInputs.single{it.ref==actual.seal.ref}.phase !in setOf(ManagedInputPhase.SEALED,ManagedInputPhase.SETTLED))delay(2)}
            engine.discardManagedInput(engine.reviewManagedInputDiscard(actual).ok(),ManagedInputDiscardChoice(Instant.EPOCH,true)).ok()
        }
    }
    @Test fun originalArchiveGrantCopiesToSeparateProductionAndExactChosenNameWithNoGenericPrivateIO()=runBlocking {
        val f=Fixture();f.open()
        try{
            val bytes=ByteArray(70_001){(it%251).toByte()}
            val source=f.archive.createArchiveOutput("original 界.zip",bytes.size.toLong(),maxBorrowBytes=bytes.size+1L){f.source=it}
            var offset=0;while(offset<bytes.size){val n=source.write(bytes,offset,minOf(32768,bytes.size-offset));offset+=n}
            val seal=source.seal()
            val prepared=f.engine.prepareManagedInputFrom(StrictReadRequest(seal.source,bytes.size+1L),source.borrowReadAdmission(bytes.size+1L)){
                assertEquals(ManagedPreparationPhase.RESERVED,it.snapshot().phase)
                assertTrue(JournalCodec.decodeImage(f.journal.load()!!).managedInputs.isEmpty())
            }.ok()
            assertNotEquals(seal.source.location,prepared.seal.source.location)
            assertEquals(seal.sha256,prepared.seal.sha256)
            assertEquals(FailureCode.NOT_FOUND,(f.engine.inspectManagedInputClaim(prepared) as Outcome.Failed).failure.code)
            val request=f.request(prepared,"chosen 界.zip")
            assertEquals(FailureCode.DENIED,(f.engine.submit(request) as Outcome.Failed).failure.code)
            f.remote.beforeEffect={
                val image=JournalCodec.decodeImage(f.journal.load()!!)
                assertEquals(request,image.jobs.single().request)
                assertEquals(ManagedInputPhase.CLAIMED,image.managedInputs.single().phase)
                assertEquals(image.jobs.single().id,image.managedInputs.single().jobId)
                assertEquals(listOf(ManagedReadPhase.CLOSE_CONFIRMED,ManagedReadPhase.OPEN),image.managedInputs.single().reads.map{it.phase})
            }
            val id=f.engine.submitManagedInput(request,prepared).ok()
            val result=f.done(id)
            assertEquals(result.items.flatMap{it.failures}.toString(),JobState.COMPLETED,result.state)
            val claim=f.engine.inspectManagedInputClaim(prepared).ok()
            assertSame(prepared.seal,claim.seal);assertEquals(id,claim.actualJob);assertEquals(request,claim.request)
            assertTrue(f.engine.inspectManagedInputClaim(object:PreparedManagedInput{override val seal=prepared.seal}) is Outcome.Failed)
            withTimeout(5000){while(JournalCodec.decodeImage(f.journal.load()!!).managedInputs.single().phase!=ManagedInputPhase.SETTLED)delay(2)}
            assertArrayEquals(bytes,Files.readAllBytes(f.user.resolve("chosen 界.zip")))
            assertEquals(1,Files.list(f.user).use{it.count()})
            assertArrayEquals(bytes,Files.readAllBytes(java.nio.file.Path.of((seal.source.location as Location.Local).navigationPath.value)))
            assertEquals(0,f.genericCalls)
            val image=JournalCodec.decodeImage(f.journal.load()!!)
            assertEquals(2,image.managedInputs.single().reads.size)
            assertTrue(image.managedInputs.single().reads.all{it.eofObserved&&it.observedBytes==bytes.size.toLong()&&it.phase==ManagedReadPhase.CLOSE_CONFIRMED})
            assertEquals(seal.sha256,result.items.single().checkpoint!!.verification!!.digest.hex)
            assertFalse(result.items.single().checkpoint!!.sourceDeletionConfirmed)
            assertTrue(f.engine.submitManagedInput(request,prepared) is Outcome.Failed)
            assertEquals(1,f.engine.jobs().ok().size)
            f.disposeOriginal(prepared)
        }catch(primary:Throwable){try{f.close()}catch(cleanup:Throwable){primary.addSuppressed(cleanup)};throw primary}
        f.close()
    }
    @Test fun recoveryJoinsOriginalSourceTaskAndRefusesNakedNonCancellableSelfJoinBeforeCustodyMutex()=runBlocking {
        val f=Fixture();f.open()
        try{
            val bytes="original Native source 界".toByteArray()
            val source=f.archive.createArchiveOutput("recovery source",bytes.size.toLong(),maxBorrowBytes=bytes.size+1L){f.source=it}
            source.write(bytes);val seal=source.seal()
            val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
            var actual:ManagedInputPreparation?=null;var recovered:PreparedManagedInput?=null
            f.beforePrivateRead={
                // Original producer is already executing; even a fresh runBlocking(NC)
                // must see its thread-bound negative dependency before taking the mutex.
                runBlocking(NonCancellable){
                    val self=f.engine.recoverPreparedManagedInput(checkNotNull(actual)){fail("Own producer recovered itself")}
                    assertEquals(FailureCode.CONFLICT,(self as Outcome.Failed).failure.code)
                }
                entered.complete(Unit);release.await()
            }
            val preparing=async{f.engine.prepareManagedInputFrom(StrictReadRequest(seal.source,bytes.size+1L),source.borrowReadAdmission(bytes.size+1L)){actual=it}.ok()}
            try{
                withTimeout(5000){entered.await()}
                val recoveryEntered=CompletableDeferred<Unit>()
                val recovering=async{recoveryEntered.complete(Unit);f.engine.recoverPreparedManagedInput(checkNotNull(actual)){recovered=it}}
                recoveryEntered.await();yield();assertFalse(recovering.isCompleted)
                release.complete(Unit)
                val prepared=withTimeout(5000){preparing.await()}
                assertTrue(withTimeout(5000){recovering.await()} is Outcome.Success)
                assertSame(actual,prepared);assertSame(prepared,recovered)
                assertEquals(seal.sha256,recovered!!.seal.sha256)
                assertEquals(1,JournalCodec.decodeImage(f.journal.load()!!).managedInputs.size)
                assertTrue(f.engine.jobs().ok().isEmpty());assertEquals(0,f.genericCalls)
                f.disposeOriginal(prepared)
            }finally{release.complete(Unit);preparing.cancelAndJoin()}
        }catch(primary:Throwable){try{f.close()}catch(cleanup:Throwable){primary.addSuppressed(cleanup)};throw primary}
        f.close()
    }
    internal suspend fun interruptedActualWorkerProof() {
        val f=Fixture();f.open()
        try{
            val actual=f.engine.prepareManagedInput(ByteArray(70_001){(it%251).toByte()}){}.ok()
            val entered=CompletableDeferred<Unit>()
            f.remote.beforeEffect={entered.complete(Unit);awaitCancellation()}
            f.engine.submitManagedInput(f.request(actual,"interrupted.zip"),actual).ok()
            withTimeout(5000){entered.await()}
            f.engine.quiesceWorkAndJoin().ok() // Actual resource signals + same worker/structured scope join.
            val row=JournalCodec.decodeImage(f.journal.load()!!).managedInputs.single()
            assertTrue("No actual reader remains open",row.reads.all{it.phase==ManagedReadPhase.CLOSE_CONFIRMED})
            assertTrue("Durable future read admission is frozen",row.futureReadsFrozen)
            assertTrue("Same original structured execution scope actually joined: ${f.engine.managedInputs().ok()} / $row",row.jobScopeJoined)
            assertEquals(ManagedInputPhase.SETTLED,row.phase)
            assertTrue(f.engine.reviewManagedInputDiscard(actual) is Outcome.Failed) // Interrupted target has no completed-byte proof.
            assertTrue(Files.exists(java.nio.file.Path.of((actual.seal.source.location as Location.Local).navigationPath.value)))
            assertEquals(0,f.genericCalls)
            try{f.engine.shutdown();fail("Interrupted unverified input must retain its original journal")}catch(_:java.io.IOException){}
            assertNotNull(f.journal.load())
        }finally{held+=f} // Actual original source/journal retained; no fixture reset/delete.
    }
    @Test fun emptyOriginalArchiveRequiresRealEofAndRejectedPreparationCallbackCreatesNoCatalogRow()=runBlocking {
        val f=Fixture();f.open()
        try{
            val source=f.archive.createArchiveOutput("empty.zip",0,maxBorrowBytes=2){f.source=it}
            val seal=source.seal();val cancellation=CancellationException("original retained callback")
            try{f.engine.prepareManagedInputFrom(StrictReadRequest(seal.source,1),source.borrowReadAdmission(1)){throw cancellation};fail()}
            catch(actual:CancellationException){var found=false;var cause:Throwable?=actual;repeat(16){if(cause===cancellation)found=true;cause=cause?.cause?.takeUnless{it===cause}};assertTrue(found)}
            assertTrue(JournalCodec.decodeImage(f.journal.load()!!).managedInputs.isEmpty())
            val prepared=f.engine.prepareManagedInputFrom(StrictReadRequest(seal.source,1),source.borrowReadAdmission(1)){}.ok()
            assertEquals(0L,prepared.seal.sizeBytes)
            val request=f.request(prepared,"empty selected.zip")
            assertTrue(f.engine.submitManagedInput(request.copy(destinationRawName=null),prepared) is Outcome.Failed)
            assertTrue(f.engine.submitManagedInput(request,object:ManagedInputAdmission{}) is Outcome.Failed)
            assertTrue(f.engine.jobs().ok().isEmpty())
            val id=f.engine.submitManagedInput(request,prepared).ok()
            assertEquals(JobState.COMPLETED,f.done(id).state)
            withTimeout(5000){while(JournalCodec.decodeImage(f.journal.load()!!).managedInputs.single().phase!=ManagedInputPhase.SETTLED)delay(2)}
            val row=JournalCodec.decodeImage(f.journal.load()!!).managedInputs.single()
            assertTrue(row.reads.all{it.eofObserved&&it.readCalls==1L&&it.observedBytes==0L})
            assertEquals(0L,Files.size(f.user.resolve("empty selected.zip")))
            assertEquals(0,f.genericCalls)
            f.disposeOriginal(prepared)
        }catch(primary:Throwable){try{f.close()}catch(cleanup:Throwable){primary.addSuppressed(cleanup)};throw primary}
        f.close()
    }
    @Test fun explicitRegularCopyNameUsesOriginalStrongSourceAndSurvivesActualJournalReopen()=runBlocking {
        val root=Files.createTempDirectory("named-copy-");val disk=DiskBackend()
        val source=disk.location(Files.writeString(root.resolve("source"),"original bytes"))
        val dest=disk.location(Files.createDirectory(root.resolve("destination")));val registry=BackendRegistry(listOf(disk))
        val journal=root.resolve("journal");var engine=DurableJobEngine.open(registry,FileJobJournal(journal),JobPolicy(MutationGuarantee.CHECKED))
        try{
            val original=SourceObject(source,disk.inspect(source).ok().evidence)
            val request=OperationRequest.Copy(listOf(original),dest,TransferOptions(CopyVerification.SHA256_READ_BACK),destinationRawName="actual selected.zip")
            val id=engine.submit(request).ok()
            val result=withTimeout(5000){while(true){val row=engine.jobs().ok().single();if(row.state !in setOf(JobState.QUEUED,JobState.RUNNING))return@withTimeout row;delay(2)};error("unreachable")}
            assertEquals(result.items.toString(),JobState.COMPLETED,result.state)
            assertEquals("original bytes",Files.readString(root.resolve("destination/actual selected.zip")))
            assertEquals("original bytes",Files.readString(root.resolve("source")))
            engine.shutdown()
            engine=DurableJobEngine.open(registry,FileJobJournal(journal),JobPolicy(MutationGuarantee.CHECKED))
            assertEquals(result.request,engine.jobs().ok().single{it.id==id}.request)
            assertEquals(request.destinationRawName,(result.request as OperationRequest.Copy).destinationRawName)
            assertEquals(request.sources,(result.request as OperationRequest.Copy).sources)
            assertEquals(JobState.COMPLETED,engine.jobs().ok().single().state)
            assertEquals(1L,Files.list(root.resolve("destination")).use{it.count()})
        }finally{engine.shutdown();Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
    }
    @Test fun explicitOutputNameRoundTripsOnlyInEnvelopeTwelveAndNeverChangesOriginalSource() {
        val source=SourceObject(Location.Local(AbsolutePath("/private/managed-original")),ObjectEvidence("object","revision",Metadata.Reported(0L),unknown()))
        val request=OperationRequest.Copy(listOf(source),Location.Local(AbsolutePath("/destination")),destinationRawName="archive 界.zip")
        val job=WorkJob(JobId("job"),request,MutationGuarantee.CONDITIONAL,JobState.PAUSED,mutableListOf(WorkItem(ItemSnapshot(ItemId("item"),source.location,null,ItemState.PENDING,0,0,null,emptyList(),emptyList()))))
        val bytes=JournalCodec.encode(listOf(job),12)
        assertEquals(request,JournalCodec.decode(bytes).single().request)
        val effects=JournalCodec.decodeImage(JournalCodec.encodeImage(JobJournalImage(listOf(job),emptyList(),requiresEffectCustody=true),12))
        assertTrue(effects.requiresEffectCustody)
        try{JournalCodec.encodeImage(effects,10);fail()}catch(_:IllegalArgumentException){}
        val malformed=bytes.copyOf();malformed[36]=2
        java.security.MessageDigest.getInstance("SHA-256").digest(malformed.copyOfRange(32,malformed.size)).copyInto(malformed)
        try{JournalCodec.decodeImage(malformed);fail()}catch(_:IllegalStateException){}
        assertEquals(source,(JournalCodec.decode(bytes).single().request as OperationRequest.Copy).sources.single())
        for(version in listOf(10,11))try{JournalCodec.encode(listOf(job),version);fail("Dropped explicit output name")}catch(_:IllegalArgumentException){}
        for(name in listOf("../escape","", ".", "a/child", "\uD800"))try{request.copy(destinationRawName=name);fail(name)}catch(_:IllegalArgumentException){}
        try{request.copy(sources=listOf(source,source));fail()}catch(_:IllegalArgumentException){}
    }
}

class ManagedCopyInterruptedTest {
    @Test fun interruptedActualWorkerStillFreezesAndRecordsOnlyJoinedNativeConsumers()=runBlocking {
        ManagedCopyTest().interruptedActualWorkerProof()
    }
}
