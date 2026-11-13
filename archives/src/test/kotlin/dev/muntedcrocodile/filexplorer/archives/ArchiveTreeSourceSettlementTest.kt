package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Actual Native source/tree/consumer resources, not an Engine/journal handoff.
 * Detach releases only the parent's source index, never the retained tree. */
class ArchiveTreeSourceSettlementTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private val payload=ByteArray(70001){(it%251).toByte()}
    private fun zip()=ByteArrayOutputStream().also{out->ZipOutputStream(out).use{z->
        z.putNextEntry(ZipEntry("file"));z.write(payload);z.closeEntry()
    }}.toByteArray()
    private suspend fun open(f:ArchiveSourcesTest.Fixture,bytes:ByteArray)=
        ArchiveService(f.files,f.pool).openObserved(f.request(bytes.size.toLong()+1),ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={})
    private suspend fun all(session:ArchiveSession)=session.selectForExtraction(listOf(Location.Archive(session.container,"")))
    @Test fun exactSourceSettlementAllowsParentCloseThenSameTreeCatalogClaimAndActualPrivateRead()=runBlocking {
        val bytes=zip();val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true,includeTreeCatalog=true)
        var p:PrivateArchiveTreeProducer?=null;var m:PrivateArchiveTreeManifest?=null
        val trees=ArchivePrivateTrees.open(f.treeNamespace!!,f.pool,{},onManifestCaptured={_,producer,manifest,_->p=producer;m=manifest})
        try{
            val parent=open(f,bytes);val foreign=open(f,bytes)
            val stage=parent.stageNativeTree(all(parent),"tree",ExtractionOptions(),trees){}
            var foreignCaptured=false
            assertTrue(foreign.detachPreparedTreeSource(stage){foreignCaptured=true} is Outcome.Failed);assertFalse(foreignCaptured)
            var retained:ArchivePreparedTreeSourceSettlement?=null
            val token=parent.detachPreparedTreeSource(stage){actual->
                retained=actual;assertTrue(parent.verifiesPreparedTreeSourceSettlement(stage,actual) is Outcome.Failed)
            }.ok()
            assertSame(retained,token);parent.verifiesPreparedTreeSourceSettlement(stage,token).ok()
            assertTrue(foreign.verifiesPreparedTreeSourceSettlement(stage,token) is Outcome.Failed)
            assertEquals(PrivateArchiveTreeState.SEALED,p!!.snapshot().state) // Detach MUST NOT quiesce/freeze Native p.
            assertFalse(stage.fact().resourcesJoined);assertNotNull(trees.inspect().entry)
            (parent as AsyncContentClose).closeAndJoin().ok();parent.verifiesPreparedTreeSourceSettlement(stage,token).ok()
            (foreign as AsyncContentClose).closeAndJoin().ok()
            assertTrue(f.pool.inspect().ok().entries.isEmpty()) // Original source artifacts disposed, tree debit still independent.
            assertArrayEquals(payload,Files.readAllBytes(f.root.resolve("private/tree-slot/tree/file")))
            val native=f.treeCatalog!!;val catalog=f.treeCatalogIdentity
            val file=native.inspectManifest(catalog,p!!,m!!).ok().single{it.file!=null}.file!!
            val claim=Any();val consumer=native.claim(catalog,claim,p!!,m!!,payload.size.toLong()+1){}
            val grant=consumer.readIntent(catalog,claim,file,Any(),payload.size.toLong()+1)
            var reader:OwnedStrictRead?=null;f.files.openReadPrivateStrict(grant.request,grant.admission){reader=it}.ok()
            val out=ByteArrayOutputStream();val buffer=ByteArray(32768)
            while(true){val n=reader!!.read(buffer);if(n == -1)break;out.write(buffer,0,n)}
            assertTrue(reader!!.finish().ok().eofObserved);consumer.settleRead(reader!!).ok()
            assertArrayEquals(payload,out.toByteArray());assertArrayEquals(bytes,Files.readAllBytes(f.input))
            native.freezeForDisposition(catalog,p!!,m!!).ok();var disposition:ManagedTreeDisposition?=null
            native.disposeTree(catalog,p!!,m!!,Any()){disposition=it}.ok();stage.acknowledgeDisposition(disposition!!).ok()
            parent.verifiesPreparedTreeSourceSettlement(stage,token).ok();assertNull(trees.inspect().entry)
        }finally{trees.closeAndJoin();f.teardown(false)}
    }
    @Test fun actualNestedSourceDelegatesSettlementAndCanCloseWithoutFreezingPreparedTree()=runBlocking {
        val inner=zip();val bytes=ByteArrayOutputStream().also{out->ZipOutputStream(out).use{z->
            z.putNextEntry(ZipEntry("inner.zip"));z.write(inner);z.closeEntry()
        }}.toByteArray()
        val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true)
        var producer:PrivateArchiveTreeProducer?=null
        val trees=ArchivePrivateTrees.open(f.treeNamespace!!,f.pool,{},onProducerCaptured={_,p->producer=p})
        try{
            val parent=open(f,bytes);val rows=ArrayList<ArchiveMember>();parent.list{rows+=it}
            val child=parent.openNestedOwned(rows.single(),ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING,retainSession={})
            val stage=child.stageNativeTree(all(child),"tree",ExtractionOptions(),trees){}
            var retained:ArchivePreparedTreeSourceSettlement?=null
            val token=child.detachPreparedTreeSource(stage){retained=it}.ok();assertSame(retained,token)
            child.verifiesPreparedTreeSourceSettlement(stage,token).ok()
            assertTrue(parent.verifiesPreparedTreeSourceSettlement(stage,token) is Outcome.Failed)
            (child as AsyncContentClose).closeAndJoin().ok();child.verifiesPreparedTreeSourceSettlement(stage,token).ok()
            (parent as AsyncContentClose).closeAndJoin().ok()
            assertEquals(PrivateArchiveTreeState.SEALED,producer!!.snapshot().state)
            assertArrayEquals(payload,Files.readAllBytes(f.root.resolve("private/tree-slot/tree/file")))
            assertEquals(2,stage.sourceOrigins.size);assertTrue(stage.sourceOrigins.last() is ArchiveSourceOrigin.Member)
            assertNotNull(trees.inspect().entry);assertTrue(f.pool.inspect().ok().entries.isEmpty())
        }finally{trees.closeAndJoin();f.teardown(false)}
    }
    @Test fun manifestCallbackAndNakedNonCancellableCannotMintNormalSourceSettlementOrJoinOwnSource()=runBlocking {
        val bytes=zip();val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true)
        lateinit var parent:ArchiveSession;var callbackAttempt=false
        val trees=ArchivePrivateTrees.open(f.treeNamespace!!,f.pool,{},onManifestCaptured={stage,_,_,_->
            val actual=runBlocking(NonCancellable){parent.detachPreparedTreeSource(stage){callbackAttempt=true}}
            assertTrue(actual is Outcome.Failed);assertFalse(callbackAttempt)
        })
        try{
            parent=open(f,bytes);val stage=parent.stageNativeTree(all(parent),"tree",ExtractionOptions(),trees){}
            val caller=currentCoroutineContext()[Job]!!
            val token=parent.detachPreparedTreeSource(stage){pending->
                assertTrue(hasArchiveRetirementDependencyOnCurrentThread())
                runBlocking(NonCancellable){
                    assertTrue(parent.detachPreparedTreeSource(stage){fail("No reentrant source detach")} is Outcome.Failed)
                    assertTrue((parent as AsyncContentClose).closeAndJoin() is Outcome.Failed)
                }
                assertTrue(caller.isActive);assertTrue(parent.verifiesPreparedTreeSourceSettlement(stage,pending) is Outcome.Failed)
            }.ok()
            parent.verifiesPreparedTreeSourceSettlement(stage,token).ok();(parent as AsyncContentClose).closeAndJoin().ok()
            assertNotNull(trees.inspect().entry);assertArrayEquals(payload,Files.readAllBytes(f.root.resolve("private/tree-slot/tree/file")))
        }finally{trees.closeAndJoin();f.teardown(false)}
    }
    @Test fun failedRetainerKeepsActualSourceIndexAndEscapedPendingTokenCannotAuthorizeClosureOrRetry()=runBlocking {
        val bytes=zip();val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true)
        val trees=ArchivePrivateTrees.open(f.treeNamespace!!,f.pool,{})
        val original=IOException("Controlled source detach retention failure");var escaped:ArchivePreparedTreeSourceSettlement?=null
        try{
            val parent=open(f,bytes);val stage=parent.stageNativeTree(all(parent),"tree",ExtractionOptions(),trees){}
            try{parent.detachPreparedTreeSource(stage){escaped=it;throw original};fail("Actual receiver failure")}
            catch(error:IOException){assertTrue(generateSequence<Throwable>(error){it.cause}.take(16).any{it===original})}
            assertNotNull(escaped);assertTrue(parent.verifiesPreparedTreeSourceSettlement(stage,escaped!!) is Outcome.Failed)
            assertTrue(parent.detachPreparedTreeSource(stage){fail("No replay of failed index delivery")} is Outcome.Failed)
            assertTrue((parent as AsyncContentClose).closeAndJoin() is Outcome.Failed)
            assertNotNull(trees.inspect().entry);assertArrayEquals(payload,Files.readAllBytes(f.root.resolve("private/tree-slot/tree/file")))
            assertArrayEquals(bytes,Files.readAllBytes(f.input))
        }finally{trees.closeAndJoin();f.teardown(false)}
    }
    @Test fun cancelledTokenRetentionPreservesOriginalCancellationAndUnconfirmedIndex()=runBlocking {
        val bytes=zip();val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true);val trees=ArchivePrivateTrees.open(f.treeNamespace!!,f.pool,{})
        val original=CancellationException("Original source index cancellation");var escaped:ArchivePreparedTreeSourceSettlement?=null;var caught:Throwable?=null
        try{
            val parent=open(f,bytes);val stage=parent.stageNativeTree(all(parent),"tree",ExtractionOptions(),trees){}
            val caller=launch{
                val actualCaller=currentCoroutineContext()[Job]!!
                try{parent.detachPreparedTreeSource(stage){escaped=it;actualCaller.cancel(original)}}
                catch(error:CancellationException){caught=error;throw error}
            }
            withTimeout(3000){caller.join()}
            assertTrue(generateSequence(caught){it.cause}.take(16).any{it===original})
            assertNotNull(escaped);assertTrue(parent.verifiesPreparedTreeSourceSettlement(stage,escaped!!) is Outcome.Failed)
            assertTrue(parent.detachPreparedTreeSource(stage){fail("No source index replay")} is Outcome.Failed)
            assertTrue((parent as AsyncContentClose).closeAndJoin() is Outcome.Failed)
            assertArrayEquals(payload,Files.readAllBytes(f.root.resolve("private/tree-slot/tree/file")))
        }finally{trees.closeAndJoin();f.teardown(false)}
    }
    @Test fun cancelledPreparationWithKnownReportAndJoinedFrozenResourcesStillCannotDetachSource()=runBlocking {
        val bytes=zip();val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true)
        val entered=CompletableDeferred<Unit>();val release=CountDownLatch(1);var captured:ArchivePrivateTreeStage?=null
        val trees=ArchivePrivateTrees.open(f.treeNamespace!!,f.pool,{},onManifestCaptured={stage,_,_,_->
            captured=stage;stage.extractionReport().ok();entered.complete(Unit);check(release.await(3,TimeUnit.SECONDS))
        })
        val original=CancellationException("Original preparation cancellation");var caught:Throwable?=null
        try{
            val parent=open(f,bytes)
            val caller=launch{try{parent.stageNativeTree(all(parent),"tree",ExtractionOptions(),trees){}}
                catch(error:CancellationException){caught=error;throw error}}
            try{withTimeout(3000){entered.await()};caller.cancel(original)}finally{release.countDown()}
            withTimeout(3000){caller.join()};assertTrue(generateSequence(caught){it.cause}.take(16).any{it===original})
            val stage=captured!!;assertTrue(stage.fact().resourcesJoined);stage.extractionReport().ok()
            var retained=false;assertTrue(parent.detachPreparedTreeSource(stage){retained=true} is Outcome.Failed);assertFalse(retained)
            assertTrue((parent as AsyncContentClose).closeAndJoin() is Outcome.Failed)
            assertArrayEquals(payload,Files.readAllBytes(f.root.resolve("private/tree-slot/tree/file")))
        }finally{release.countDown();trees.closeAndJoin();f.teardown(false)}
    }
}
