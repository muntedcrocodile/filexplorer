package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Actual Native physical ACK + archive ownership/quota seam ONLY. The opaque
 * private catalog fixture does not prove schema13/durable DISPOSED/Engine handoff. */
class ArchiveTreeRetirementTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Actual fixture ${failure.code}: ${failure.message}")}
    private val bytes=ByteArrayOutputStream().also{out->ZipOutputStream(out).use{zip->
        zip.putNextEntry(ZipEntry("dir/file"));zip.write(byteArrayOf(3,5,8));zip.closeEntry()
    }}.toByteArray()
    private class Original(val producer:PrivateArchiveTreeProducer,val manifest:PrivateArchiveTreeManifest)
    private inner class Fixture(failPublication:Boolean,failManifest:Boolean){
        val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true,includeTreeCatalog=true)
        val originals=IdentityHashMap<ArchivePrivateTreeStage,Original>()
        val manifestFailure=java.io.IOException("Controlled known manifest delivery failure")
        val trees=f.nativeTrees({},onManifestCaptured={stage,p,m,_->
            originals[stage]=Original(p,m);if(failManifest)throw manifestFailure
        })
            .also{if(failPublication){f.holdTreeFixtures();it.publicationFaultForTests()}}
        lateinit var session:ArchiveSession
        val catalog get()=f.treeCatalogIdentity
        val native get()=f.treeCatalog!!
        suspend fun open(){session=ArchiveService(f.files,f.pool).openObserved(f.request(bytes.size.toLong()+1),ArchiveFormat.ZIP,
            ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={})}
        suspend fun stage(name:String="tree")=session.stageNativeTree(session.selectForExtraction(listOf(Location.Archive(session.container,""))),
            name,ExtractionOptions(),trees){}
        suspend fun nativeDispose(stage:ArchivePrivateTreeStage):ManagedTreeDisposition{
            val o=originals.getValue(stage);native.freezeForDisposition(catalog,o.producer,o.manifest).ok()
            assertEquals(PrivateArchiveTreeState.FROZEN,o.producer.snapshot().state) // Catalog, not archive source-close, owns freeze.
            var actor:ManagedTreeDisposition?=null
            native.disposeTree(catalog,o.producer,o.manifest,Any()){actor=it}.ok()
            return checkNotNull(actor)
        }
    }
    private suspend fun fixture(failPublication:Boolean=false,failManifest:Boolean=false,action:suspend(Fixture)->Unit){
        val x=Fixture(failPublication,failManifest)
        try{x.open();action(x)}finally{x.trees.closeAndJoin();x.f.teardown(false)}
    }
    @Test fun fullActualAckRetiresOriginalStageAndQuotaAndReusesSameNamespaceWithoutOldActorAdoption()=runBlocking {fixture{x->
        val sourceReservation=x.f.pool.inspect().ok().entries.single().reservedBytes
        x.f.pool.setAdmissionBudget(sourceReservation+3)
        var previous:ManagedTreeDisposition?=null
        repeat(3){
            val stage=x.stage();val original=x.originals.getValue(stage)
            previous?.let{old->
                assertTrue(stage.acknowledgeDisposition(old) is Outcome.Failed)
                assertEquals(ArchiveTreePhase.AWAITING_ADMISSION,x.trees.inspect().entry!!.phase)
                assertArrayEquals(byteArrayOf(3,5,8),Files.readAllBytes(x.f.root.resolve("private/tree-slot/tree/dir/file")))
            }
            val actor=x.nativeDispose(stage);original.producer.verifyDisposition(actor).ok()
            assertFalse(Files.exists(x.f.root.resolve("private/tree-slot/tree")))
            assertNotNull(x.trees.inspect().entry) // Native ACK alone does not clear the archive owner/quota.
            try{x.stage("blocked");fail("Original tree remains owned before acknowledgement")}
            catch(e:ArchiveException){assertEquals(ArchiveCode.LIMIT,e.code)}
            stage.acknowledgeDisposition(actor).ok()
            assertEquals(ArchiveTreePhase.DISPOSED,stage.fact().phase);assertTrue(stage.fact().resourcesJoined)
            assertNull(x.trees.inspect().entry);stage.acknowledgeDisposition(actor).ok()
            assertArrayEquals(bytes,Files.readAllBytes(x.f.input));previous=actor
        }
        x.trees.closeAndJoin().ok();(x.session as AsyncContentClose).closeAndJoin().ok();x.f.pool.closeAndJoin().ok()
    }}
    @Test fun pendingActualDispositionCannotChangeStageOrClearQuotaBeforeSameTaskAndRegistryAck()=runBlocking {fixture{x->
        val stage=x.stage();val o=x.originals.getValue(stage)
        x.native.freezeForDisposition(x.catalog,o.producer,o.manifest).ok()
        val entered=CompletableDeferred<Unit>();val release=CountDownLatch(1);var actor:ManagedTreeDisposition?=null
        val disposal=async(Dispatchers.IO){x.native.disposeTree(x.catalog,o.producer,o.manifest,Any()){
            actor=it;entered.complete(Unit);check(release.await(3,TimeUnit.SECONDS))
        }}
        try{
            withTimeout(3000){entered.await()}
            assertTrue(stage.acknowledgeDisposition(actor!!) is Outcome.Failed)
            assertEquals(ArchiveTreePhase.AWAITING_ADMISSION,x.trees.inspect().entry!!.phase)
            assertArrayEquals(byteArrayOf(3,5,8),Files.readAllBytes(x.f.root.resolve("private/tree-slot/tree/dir/file")))
        }finally{release.countDown()}
        withTimeout(3000){disposal.await().ok()};stage.acknowledgeDisposition(actor!!).ok()
        assertNull(x.trees.inspect().entry);(x.session as AsyncContentClose).closeAndJoin().ok()
    }}
    internal fun failedQuotaPublicationRestoresExactOriginalDebitAndOwnerAndNeverUpgradesOnRepeat()=runBlocking {fixture(true){x->
        val source=x.f.pool.inspect().ok().entries.single().reservedBytes
        x.f.pool.setAdmissionBudget(source+3)
        val stage=x.stage();val actor=x.nativeDispose(stage)
        assertTrue(stage.acknowledgeDisposition(actor) is Outcome.Failed)
        val retained=x.trees.inspect().entry!!;assertEquals(ArchiveTreePhase.ATTENTION,retained.phase)
        assertTrue(retained.resourcesJoined);assertFalse(Files.exists(x.f.root.resolve("private/tree-slot/tree")))
        assertTrue(stage.acknowledgeDisposition(actor) is Outcome.Failed)
        assertEquals(retained.id,x.trees.inspect().entry!!.id)
        var debit:ArchiveExternalCacheDebit?=null
        try{x.f.pool.reserveManagedCopyBytes(1){debit=it};fail("Failed metadata publication must retain quota")}
        catch(e:ArchiveException){assertEquals(ArchiveCode.LIMIT,e.code)}finally{debit?.let{x.f.pool.releaseManagedCopyBytes(it)}}
        assertTrue(x.trees.closeAndJoin() is Outcome.Failed)
        assertTrue((x.session as AsyncContentClose).closeAndJoin() is Outcome.Failed)
        assertArrayEquals(bytes,Files.readAllBytes(x.f.input))
    }}
    @Test fun knownManifestCallbackFailureCanRetireOnlyAfterActualFrozenProducerAndFullDispositionAck()=runBlocking {fixture(failManifest=true){x->
        try{x.stage();fail("Original callback failure")}
        catch(error:java.io.IOException){assertTrue(generateSequence<Throwable>(error){it.cause}.take(16).any{it===x.manifestFailure})}
        val stage=x.originals.keys.single();val original=x.originals.getValue(stage)
        assertEquals(ArchiveTreePhase.ATTENTION,stage.fact().phase);assertTrue(stage.fact().resourcesJoined)
        assertEquals(PrivateArchiveTreeState.SEALED,original.producer.snapshot().state)
        val actor=x.nativeDispose(stage);stage.acknowledgeDisposition(actor).ok()
        assertEquals(ArchiveTreePhase.DISPOSED,stage.fact().phase);assertNull(x.trees.inspect().entry)
        assertFalse(Files.exists(x.f.root.resolve("private/tree-slot/tree")))
        x.trees.closeAndJoin().ok();(x.session as AsyncContentClose).closeAndJoin().ok()
    }}
}

class ArchiveTreeRetirementHeldCase1Test { @Test fun failedQuotaPublicationRestoresExactOriginalDebitAndOwnerAndNeverUpgradesOnRepeat(){ArchiveTreeRetirementTest().failedQuotaPublicationRestoresExactOriginalDebitAndOwnerAndNeverUpgradesOnRepeat()} }
