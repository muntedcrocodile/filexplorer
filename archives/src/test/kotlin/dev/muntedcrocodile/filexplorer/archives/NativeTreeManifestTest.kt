package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Actual native manifest and bytes, with archive target intent kept separate. */
class NativeTreeManifestTest {
    private val originalTime=Instant.parse("2001-02-03T04:05:06Z")
    private fun tar()=ByteArrayOutputStream().also{output->TarArchiveOutputStream(output).use{tar->
        for((name,mode,bytes) in listOf(Triple("locked/",0,byteArrayOf()),
            Triple("locked/file",0,byteArrayOf(3,5,8)),Triple("special",0x9ed,byteArrayOf(13)))){
            tar.putArchiveEntry(TarArchiveEntry(name).apply{this.mode=mode;size=bytes.size.toLong();setModTime(originalTime.toEpochMilli())})
            tar.write(bytes);tar.closeArchiveEntry()
        }
    }}.toByteArray()
    private fun zip()=ByteArrayOutputStream().also{output->ZipOutputStream(output).use{zip->
        zip.putNextEntry(ZipEntry("implicit/file"));zip.write(byteArrayOf(21));zip.closeEntry()
    }}.toByteArray()
    private suspend fun open(f:ArchiveSourcesTest.Fixture,bytes:ByteArray,format:ArchiveFormat)=
        ArchiveService(f.files,f.pool).openObserved(f.request(bytes.size.toLong()+1),format,
            ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={}) as NativeArchiveSession
    private suspend fun all(session:ArchiveSession)=session.selectForExtraction(listOf(Location.Archive(session.container,"")))
    @Test fun restrictiveOriginalModesAreTargetIntentWhileActualCacheStaysReadableAndManifestIsExact()=runBlocking {
        val bytes=tar();val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true)
        var manifest:PrivateArchiveTreeManifest?=null;var intent:List<ArchiveTreeTargetMetadata>?=null
        var actualProducer:PrivateArchiveTreeProducer?=null
        val trees=ArchivePrivateTrees.open(f.treeNamespace!!,f.pool,{},onProducerCaptured={_,p->actualProducer=p},
            onManifestCaptured={_,p,m,target->assertSame(actualProducer,p);manifest=m;intent=target})
        try{
            val session:ArchiveSession=open(f,bytes,ArchiveFormat.TAR)
            val options=ExtractionOptions(metadata=ExtractionMetadataPolicy.REQUIRE_EXACT)
            val plan=(session as NativeArchiveSession).prepareNativeExtraction(all(session),"tree",options)
            assertTrue(plan.knownMetadataLosses.isEmpty()) // Cache readability is not a target loss/refusal.
            session.stageNativeTree(all(session),"tree",options,trees){}
            val m=manifest!!;val target=intent!!.associateBy{it.nativeIndex};val paths=HashMap<Int,java.nio.file.Path>()
            for(entry in m.entries){
                val path=if(entry.parentIndex<0)f.root.resolve("private/tree-slot").resolve(entry.rawName)
                    else paths.getValue(entry.parentIndex).resolve(entry.rawName)
                paths[entry.index]=path
                val mode=(Files.getAttribute(path,"unix:mode") as Number).toInt() and 0xfff
                assertEquals(if(entry.directory)0x1c0 else 0x180,mode)
                assertEquals(mode,entry.nativeStat[2].toInt() and 0xfff)
                assertEquals(Files.size(path),entry.nativeStat[6]) // Directory's real size, never payload sum.
                val desired=target.getValue(entry.index)
                assertEquals(options,desired.options);assertTrue(desired.knownSourceLosses.isEmpty())
                if(entry.parentIndex<0){assertTrue(desired.syntheticDirectory);assertNull(desired.archiveLocation)}
                else{
                    assertFalse(desired.syntheticDirectory)
                    assertEquals(Metadata.Reported(PosixMode(if(entry.rawName=="special")0x9ed else 0)),desired.archiveMetadata.mode)
                    assertEquals(Metadata.Reported(originalTime),desired.archiveMetadata.modified)
                    assertNotEquals(originalTime,Files.getLastModifiedTime(path).toInstant())
                }
            }
            assertArrayEquals(byteArrayOf(3,5,8),Files.readAllBytes(f.root.resolve("private/tree-slot/tree/locked/file")))
            assertEquals(ArchiveTreePhase.AWAITING_ADMISSION,trees.inspect().entry!!.phase)
            assertTrue(trees.inspect().entry!!.manifestCaptured);assertEquals(m.sha256,trees.inspect().entry!!.manifestSha256)
            try{(intent as MutableList).clear();fail("Frozen target plan")}catch(_:UnsupportedOperationException){}
            assertTrue(trees.closeAndJoin() is Outcome.Failed)
        }finally{trees.closeAndJoin();f.teardown(false)}
    }
    @Test fun reportedLossesAndSyntheticParentsRemainSeparateFromActualNativeFacts()=runBlocking {
        val bytes=zip();val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true)
        var manifest:PrivateArchiveTreeManifest?=null;var intent:List<ArchiveTreeTargetMetadata>?=null
        val trees=ArchivePrivateTrees.open(f.treeNamespace!!,f.pool,{},onManifestCaptured={_,_,m,target->manifest=m;intent=target})
        try{
            val session=open(f,bytes,ArchiveFormat.ZIP)
            session.stageNativeTree(all(session),"tree",ExtractionOptions(),trees){}
            val m=manifest!!;val target=intent!!.associateBy{it.nativeIndex}
            val implicit=target.getValue(m.entries.single{it.rawName=="implicit"}.index)
            assertTrue(implicit.syntheticDirectory);assertEquals(unknown<PosixMode>(),implicit.archiveMetadata.mode)
            assertEquals(unknown<Instant>(),implicit.archiveMetadata.modified);assertTrue(implicit.knownSourceLosses.isEmpty())
            val file=target.getValue(m.entries.single{it.rawName=="file"}.index)
            assertFalse(file.syntheticDirectory);assertEquals(unknown<PosixMode>(),file.archiveMetadata.mode)
            assertTrue(file.knownSourceLosses.any{it.field==ExtractionMetadataField.POSIX_MODE&&it.reason==ExtractionLossReason.NOT_REPORTED})
            assertEquals(0x180,m.entries.single{it.rawName=="file"}.nativeStat[2].toInt() and 0xfff)
            assertFalse(trees.inspect().entry!!.workerRunning)
        }finally{trees.closeAndJoin();f.teardown(false)}
    }
    @Test fun explicitNoMetadataChoiceStillRetainsOriginalArchiveFactsWithoutApplyingThemToCache()=runBlocking {
        val bytes=tar();val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true);var intent:List<ArchiveTreeTargetMetadata>?=null
        val trees=ArchivePrivateTrees.open(f.treeNamespace!!,f.pool,{},onManifestCaptured={_,_,_,target->intent=target})
        try{
            val session:ArchiveSession=open(f,bytes,ArchiveFormat.TAR)
            val options=ExtractionOptions(metadata=ExtractionMetadataPolicy.REQUIRE_EXACT,preservePosixMode=false,preserveModificationTime=false)
            session.stageNativeTree(all(session),"tree",options,trees){}
            val file=intent!!.single{it.archiveLocation?.memberPath=="locked/file"}
            assertEquals(options,file.options);assertEquals(Metadata.Reported(PosixMode(0)),file.archiveMetadata.mode)
            assertEquals(Metadata.Reported(originalTime),file.archiveMetadata.modified);assertTrue(file.knownSourceLosses.isEmpty())
            assertArrayEquals(byteArrayOf(3,5,8),Files.readAllBytes(f.root.resolve("private/tree-slot/tree/locked/file")))
        }finally{trees.closeAndJoin();f.teardown(false)}
    }
    @Test fun manifestIsRetainedBeforeConsumerCallbackFailureWithoutSuccessfulArtifactOrReplay()=runBlocking {
        val bytes=zip();val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true)
        val original=IOException("Controlled post-manifest capture failure");var captured:PrivateArchiveTreeManifest?=null
        val trees=ArchivePrivateTrees.open(f.treeNamespace!!,f.pool,{},onManifestCaptured={_,_,m,_->captured=m;throw original})
        try{
            val session=open(f,bytes,ArchiveFormat.ZIP);var actual:ArchivePrivateTreeStage?=null
            try{session.stageNativeTree(all(session),"tree",ExtractionOptions(),trees){actual=it};fail("Original callback failure")}
            catch(error:IOException){assertTrue(generateSequence<Throwable>(error){it.cause}.take(16).any{it===original})}
            val fact=trees.inspect().entry!!
            assertEquals(ArchiveTreePhase.ATTENTION,fact.phase);assertTrue(fact.manifestCaptured)
            assertEquals(captured!!.sha256,fact.manifestSha256);assertTrue(fact.resourcesJoined);assertFalse(fact.workerRunning)
            assertNotNull(actual);assertFalse((actual as Any) is PreparedArchiveOutput)
            assertArrayEquals(byteArrayOf(21),Files.readAllBytes(f.root.resolve("private/tree-slot/tree/implicit/file")))
            try{session.stageNativeTree(all(session),"retry",ExtractionOptions(),trees){};fail("No new authority on failure")}
            catch(_:ArchiveException){}
            assertFalse(Files.exists(f.root.resolve("private/tree-slot/retry")));assertTrue(trees.closeAndJoin() is Outcome.Failed)
        }finally{trees.closeAndJoin();f.teardown(false)}
    }
    @Test fun cancelledManifestDeliveryRetainsActualResultAndJoinsSameBlockedWorkerBeforeResourceRetirement()=runBlocking {
        val bytes=zip();val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true)
        val entered=CompletableDeferred<Unit>();val release=CountDownLatch(1)
        var manifest:PrivateArchiveTreeManifest?=null;var caught:Throwable?=null
        val trees=ArchivePrivateTrees.open(f.treeNamespace!!,f.pool,{},onManifestCaptured={_,_,m,_->
            manifest=m;entered.complete(Unit);check(release.await(3,TimeUnit.SECONDS))
        })
        val original=CancellationException("Original actual manifest delivery cancellation")
        try{
            val session:ArchiveSession=open(f,bytes,ArchiveFormat.ZIP)
            val caller=launch{try{session.stageNativeTree(all(session),"tree",ExtractionOptions(),trees){}}
                catch(e:CancellationException){caught=e;throw e}}
            withTimeout(3000){entered.await()}
            val fact=trees.inspect().entry!!;assertTrue(fact.manifestCaptured);assertEquals(manifest!!.sha256,fact.manifestSha256)
            assertTrue(fact.workerRunning);assertFalse(fact.resourcesJoined)
            caller.cancel(original);trees.abort()
            val closing=async(Dispatchers.IO){trees.closeAndJoin()}
            try{assertNull(withTimeoutOrNull(100){closing.await()})}finally{release.countDown()}
            withTimeout(3000){caller.join();assertTrue(closing.await() is Outcome.Failed)}
            assertTrue(generateSequence(caught){it.cause}.take(16).any{it===original})
            val retained=trees.inspect().entry!!;assertEquals(ArchiveTreePhase.ATTENTION,retained.phase)
            assertTrue(retained.manifestCaptured);assertEquals(manifest!!.sha256,retained.manifestSha256)
            assertFalse(retained.workerRunning);assertTrue(retained.resourcesJoined)
            assertArrayEquals(byteArrayOf(21),Files.readAllBytes(f.root.resolve("private/tree-slot/tree/implicit/file")))
        }finally{release.countDown();trees.closeAndJoin();f.teardown(false)}
    }
}
