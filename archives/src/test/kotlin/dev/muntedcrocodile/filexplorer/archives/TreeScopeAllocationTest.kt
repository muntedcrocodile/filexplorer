package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class TreeScopeAllocationTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private inner class Fixture {
        val bytes=ByteArrayOutputStream().also{out->ZipOutputStream(out).use{z->z.putNextEntry(ZipEntry("file"));z.write(byteArrayOf(3,5,8));z.closeEntry()}}.toByteArray()
        val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true,includeTreeCatalog=true)
        var producer:PrivateArchiveTreeProducer?=null;var manifest:PrivateArchiveTreeManifest?=null
        val trees=ArchivePrivateTrees.open(f.treeNamespace!!,f.pool,{},onManifestCaptured={_,p,m,_->producer=p;manifest=m})
        lateinit var session:ArchiveSession
        suspend fun open(){session=ArchiveService(f.files,f.pool).openObserved(f.request(bytes.size.toLong()+1),ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={})}
        suspend fun stage(retain:(ArchivePrivateTreeStage)->Unit)=session.stageNativeTree(session.selectForExtraction(listOf(Location.Archive(session.container,""))),"tree",ExtractionOptions(),trees,retain)
        suspend fun finish(){
            if(trees.inspect().entry==null){trees.closeAndJoin().ok();f.teardown()}
            else ArchiveHeldTestOwners.retain(this) // Dedicated fault fork retains original owners; no raw reset/deletion.
        }
    }
    private fun pure(stage:ArchivePrivateTreeStage){
        val fact=stage.inspectScopeAllocation();assertEquals(ArchiveTreeScopeAllocation.NOT_ATTEMPTED,fact.allocation)
        assertEquals(false,fact.actualJobCaptured);assertEquals(false,fact.actualScopeCaptured);assertFalse(fact.actualTaskCaptured);assertEquals(false,fact.actualJobUnsettled)
    }
    @Test fun originalStageRetainerPrecedesActualScopeAndNormalDispositionJoinsSameCapturedJob()=runBlocking {
        val x=Fixture()
        try{x.open();var retained:ArchivePrivateTreeStage?=null
            val stage=x.stage{retained=it;pure(it);assertTrue(hasArchiveRetirementDependencyOnCurrentThread());assertFalse(Files.exists(x.f.root.resolve("private/tree-slot/tree")))}
            assertSame(retained,stage);val allocated=stage.inspectScopeAllocation()
            assertEquals(ArchiveTreeScopeAllocation.CAPTURED,allocated.allocation)
            assertEquals(true,allocated.actualJobCaptured);assertEquals(true,allocated.actualScopeCaptured);assertTrue(allocated.actualTaskCaptured)
            val native=x.f.treeCatalog!!;val identity=x.f.treeCatalogIdentity
            native.freezeForDisposition(identity,x.producer!!,x.manifest!!).ok();var actor:ManagedTreeDisposition?=null
            native.disposeTree(identity,x.producer!!,x.manifest!!,Any()){actor=it}.ok();stage.acknowledgeDisposition(actor!!).ok()
            assertEquals(false,stage.inspectScopeAllocation().actualJobUnsettled);assertTrue(stage.fact().resourcesJoined)
            (x.session as AsyncContentClose).closeAndJoin().ok()
        }finally{x.finish()}
    }
    internal fun preAllocationRetainerFailurePreservesOriginalStageAndNeverInfersClosedFromMissingScope()=runBlocking {
        val x=Fixture();val original=IOException("Controlled before-scope retainer failure");var stage:ArchivePrivateTreeStage?=null
        try{x.open();try{x.stage{stage=it;pure(it);throw original};fail("Original callback failure")}
            catch(error:IOException){assertTrue(generateSequence<Throwable>(error){it.cause}.take(16).any{it===original})}
            pure(stage!!);assertTrue(stage!!.inspectFailedSource().callbackUncertain)
            repeat(2){assertTrue(x.trees.closeAndJoin() is Outcome.Failed)}
            pure(stage!!);assertFalse(stage!!.fact().resourcesJoined);assertNotNull(x.trees.inspect().entry)
            assertTrue(stage!!.failedSourceSettlement() is Outcome.Failed)
            assertFalse(Files.exists(x.f.root.resolve("private/tree-slot/tree")));assertArrayEquals(x.bytes,Files.readAllBytes(x.f.input))
        }finally{x.finish()}
    }
    internal fun retainerCancellationBeforeAllocationPreservesOriginalCauseAndNoScopeOrNativeStart()=runBlocking {
        val x=Fixture();val original=CancellationException("Original before-scope cancellation")
        var stage:ArchivePrivateTreeStage?=null;var caught:Throwable?=null
        try{x.open();val caller=launch{val actual=currentCoroutineContext()[Job]!!
                try{x.stage{stage=it;pure(it);actual.cancel(original)}}catch(error:CancellationException){caught=error;throw error}}
            withTimeout(3000){caller.join()};assertTrue(generateSequence(caught){it.cause}.take(16).any{it===original})
            pure(stage!!);assertTrue(x.trees.closeAndJoin() is Outcome.Failed);assertFalse(stage!!.fact().resourcesJoined)
            assertNotNull(x.trees.inspect().entry);assertFalse(Files.exists(x.f.root.resolve("private/tree-slot/tree")))
        }finally{x.finish()}
    }
    internal fun nativeWorkCaptureFailureRetainsUnallocatedOriginalOwnerWithoutTaskOrRoot()=runBlocking {
        val x=Fixture();var stage:ArchivePrivateTreeStage?=null
        try{x.open();try{x.stage{stage=it;pure(it);it.failSourceWorkCaptureForTests()};fail("Actual allocation fault")}
            catch(_:IOException){}
            val fact=stage!!.inspectScopeAllocation();assertEquals(ArchiveTreeScopeAllocation.NOT_ATTEMPTED,fact.allocation)
            assertEquals(false,fact.actualJobCaptured);assertEquals(false,fact.actualJobUnsettled);assertEquals(false,fact.actualScopeCaptured);assertFalse(fact.actualTaskCaptured)
            repeat(2){assertTrue(x.trees.closeAndJoin() is Outcome.Failed)}
            assertEquals(ArchiveTreeScopeAllocation.NOT_ATTEMPTED,stage!!.inspectScopeAllocation().allocation)
            assertEquals(ArchiveFailedSourceResources.UNCERTAIN,stage!!.inspectFailedSource().resources)
            assertTrue(stage!!.failedSourceSettlement() is Outcome.Failed);assertFalse(stage!!.fact().resourcesJoined)
            assertNotNull(x.trees.inspect().entry);assertFalse(Files.exists(x.f.root.resolve("private/tree-slot/tree")))
            assertArrayEquals(x.bytes,Files.readAllBytes(x.f.input))
        }finally{x.finish()}
    }
}

class TreeScopeFaultCase1Test { @Test fun preAllocationRetainerFailurePreservesOriginalStageAndNeverInfersClosedFromMissingScope(){TreeScopeAllocationTest().preAllocationRetainerFailurePreservesOriginalStageAndNeverInfersClosedFromMissingScope()} }

class TreeScopeFaultCase2Test { @Test fun retainerCancellationBeforeAllocationPreservesOriginalCauseAndNoScopeOrNativeStart(){TreeScopeAllocationTest().retainerCancellationBeforeAllocationPreservesOriginalCauseAndNoScopeOrNativeStart()} }

class TreeScopeFaultCase3Test { @Test fun nativeWorkCaptureFailureRetainsUnallocatedOriginalOwnerWithoutTaskOrRoot(){TreeScopeAllocationTest().nativeWorkCaptureFailureRetainsUnallocatedOriginalOwnerWithoutTaskOrRoot()} }
