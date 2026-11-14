package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FailedTreeSourceSettlementTest {
    private val data=byteArrayOf(3,5,8,13)
    private fun zip(corrupt:Boolean=false)=ByteArrayOutputStream().also{out->ZipOutputStream(out).use{z->
        z.putNextEntry(ZipEntry("file").apply{method=ZipEntry.STORED;size=data.size.toLong();compressedSize=size;crc=CRC32().also{it.update(data)}.value})
        z.write(data);z.closeEntry()
    }}.toByteArray().also{if(corrupt){val b=ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN);val at=30+(b.getShort(26).toInt() and 65535)+(b.getShort(28).toInt() and 65535);it[at]=(it[at].toInt() xor 1).toByte()}}
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private inner class Fixture(corrupt:Boolean=false,callbackFailure:Boolean=false,fixtureParent:java.nio.file.Path?=null){
        val bytes=zip(corrupt);val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true,includeTreeCatalog=true,fixtureParent=fixtureParent)
        val callbackError=IOException("Controlled actual retained manifest callback failure")
        var actualStage:ArchivePrivateTreeStage?=null;var actualProducer:dev.muntedcrocodile.filexplorer.storage.PrivateArchiveTreeProducer?=null
        var actualManifest:dev.muntedcrocodile.filexplorer.storage.PrivateArchiveTreeManifest?=null
        val trees=ArchivePrivateTrees.open(f.treeNamespace!!,f.pool,{},onProducerCaptured={s,_->actualStage=s},onManifestCaptured={s,p,m,_->
            actualStage=s;actualProducer=p;actualManifest=m;if(callbackFailure)throw callbackError
        })
        lateinit var session:ArchiveSession
        suspend fun open(){session=ArchiveService(f.files,f.pool).openObserved(f.request(bytes.size.toLong()+1),ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={})}
        suspend fun selection()=session.selectForExtraction(listOf(Location.Archive(session.container,"")))
        suspend fun finish(){
            val p=actualProducer;val m=actualManifest;val s=actualStage
            if(p!=null&&m!=null&&s!=null){
                try{
                    val native=f.treeCatalog!!;val c=f.treeCatalogIdentity
                    native.freezeForDisposition(c,p,m).ok();var actor:dev.muntedcrocodile.filexplorer.storage.ManagedTreeDisposition?=null
                    native.disposeTree(c,p,m,Any()){actor=it}.ok();s.acknowledgeDisposition(actor!!).ok()
                    trees.closeAndJoin().ok();(session as AsyncContentClose).closeAndJoin().ok();f.teardown()
                }catch(error:Throwable){ArchiveHeldTestOwners.retain(this);throw error}
            }else ArchiveHeldTestOwners.retain(this)
        }
    }
    internal fun crcPrimarySurvivesActualResourceSettlementWithoutManifestCleanupOrQuotaRelease()=runBlocking {
        val x=Fixture(true);var stage:ArchivePrivateTreeStage?=null
        try{x.open();try{x.session.stageNativeTree(x.selection(),"partial",ExtractionOptions(),x.trees){stage=it};fail("Real CRC failure")}
            catch(error:ArchiveException){assertEquals(ArchiveCode.CORRUPT_OR_PASSWORD,error.code)}
            val actual=stage!!;val fact=actual.inspectFailedSource()
            assertEquals(ArchiveTreePrimaryFailureKind.ARCHIVE,fact.primaryKind);assertEquals(ArchiveCode.CORRUPT_OR_PASSWORD,fact.archiveCode)
            assertEquals(ArchiveFailedSourceResources.CONFIRMED,fact.resources);assertTrue(actual.failedSourceSettlement() is Outcome.Failed)
            var retained:ArchiveFailedTreeSourceSettlement?=null
            val token=actual.settleFailedSource{retained=it;assertTrue(actual.verifiesFailedSourceSettlement(it) is Outcome.Failed)}.ok()
            assertSame(retained,token);assertSame(token,actual.failedSourceSettlement().ok());actual.verifiesFailedSourceSettlement(token).ok()
            assertEquals(fact.primaryKind,actual.inspectFailedSource().primaryKind)
            assertTrue(actual.extractionReport() is Outcome.Failed)
            assertTrue(x.session.detachPreparedTreeSource(actual){fail("No normal-source upgrade")} is Outcome.Failed)
            assertNotNull(x.trees.inspect().entry);assertTrue((x.session as AsyncContentClose).closeAndJoin() is Outcome.Failed)
            assertTrue(Files.exists(x.f.root.resolve("private/tree-slot/partial/file")))
            assertArrayEquals(x.bytes,Files.readAllBytes(x.f.input))
        }finally{x.finish()}
    }
    internal fun actualCancelledPartialWriterJoinsBeforeFailedSourceTokenAndPreservesOriginalCause()=runBlocking {
        val x=Fixture();val entered=CompletableDeferred<Unit>();val wait=CompletableDeferred<Unit>()
        val original=CancellationException("Original partial tree cancellation");var caught:Throwable?=null;var stage:ArchivePrivateTreeStage?=null
        try{x.open();val budget=Budget(ArchiveLimits(),null)
            val plan=(x.session as NativeArchiveSession).prepareNativeExtraction(x.selection(),"partial",ExtractionOptions())
            val caller=launch{try{x.trees.produce(plan,budget,x.session.sourceOrigins,{stage=it}){
                io{val target=sink(plan.files.single());target.write(data,0,2)};entered.complete(Unit);wait.await()
            }}catch(error:CancellationException){caught=error;throw error}}
            withTimeout(3000){entered.await()};assertEquals(ArchiveFailedSourceResources.UNSETTLED,stage!!.inspectFailedSource().resources)
            caller.cancel(original);withTimeout(3000){caller.join()}
            assertTrue(generateSequence(caught){it.cause}.take(16).any{it===original})
            val actual=stage!!;assertEquals(ArchiveTreePrimaryFailureKind.CANCELLED,actual.inspectFailedSource().primaryKind)
            val token=actual.settleFailedSource{}.ok();actual.verifiesFailedSourceSettlement(token).ok()
            assertEquals(ArchiveFailedSourceResources.CONFIRMED,actual.inspectFailedSource().resources)
            assertArrayEquals(data.copyOf(2),Files.readAllBytes(x.f.root.resolve("private/tree-slot/partial/file")))
            assertNotNull(x.trees.inspect().entry);assertTrue(x.trees.closeAndJoin() is Outcome.Failed)
        }finally{wait.complete(Unit);x.finish()}
    }
    internal fun callbackUncertaintyCannotMintTokenEvenAfterActualResourceJoins()=runBlocking {
        val x=Fixture(callbackFailure=true);var stage:ArchivePrivateTreeStage?=null
        try{x.open();try{x.session.stageNativeTree(x.selection(),"tree",ExtractionOptions(),x.trees){stage=it};fail("Actual callback failure")}
            catch(error:IOException){assertTrue(generateSequence<Throwable>(error){it.cause}.take(16).any{it===x.callbackError})}
            val actual=stage!!;assertTrue(actual.inspectFailedSource().callbackUncertain)
            assertEquals(ArchiveFailedSourceResources.CONFIRMED,actual.inspectFailedSource().resources)
            assertTrue(actual.settleFailedSource{fail("No callback-unknown upgrade")} is Outcome.Failed)
            assertTrue(actual.failedSourceSettlement() is Outcome.Failed);assertNotNull(x.trees.inspect().entry)
        }finally{x.finish()}
    }
    internal fun normalPreparationIsNotFailedResourceAuthorityAndFailedTokenDeliveryStaysHeld()=runBlocking {
        val normal=Fixture()
        try{normal.open();val stage=normal.session.stageNativeTree(normal.selection(),"tree",ExtractionOptions(),normal.trees){}
            assertNull(stage.inspectFailedSource().primaryKind)
            assertTrue(stage.settleFailedSource{fail("No normal to failed conversion")} is Outcome.Failed)
        }finally{normal.finish()}
        val x=Fixture(true);var stage:ArchivePrivateTreeStage?=null;var token:ArchiveFailedTreeSourceSettlement?=null
        val original=IOException("Controlled settlement retention failure")
        try{x.open();try{x.session.stageNativeTree(x.selection(),"partial",ExtractionOptions(),x.trees){stage=it}}catch(_:ArchiveException){}
            try{stage!!.settleFailedSource{token=it;throw original};fail("Original retainer failure")}
            catch(error:IOException){assertTrue(generateSequence<Throwable>(error){it.cause}.take(16).any{it===original})}
            assertNotNull(token);assertTrue(stage!!.verifiesFailedSourceSettlement(token!!) is Outcome.Failed)
            assertTrue(stage!!.settleFailedSource{fail("No repeated delivery after uncertainty")} is Outcome.Failed)
            assertTrue(stage!!.failedSourceSettlement() is Outcome.Failed);assertNotNull(x.trees.inspect().entry)
        }finally{x.finish()}
    }
    @Test fun actualCapturedCloserFailureRemainsHeldAndCannotMintFailedSourceSettlement(){
        val directory=Files.createTempDirectory("failed-tree-close-probe-")
        val process=ProcessBuilder(System.getProperty("java.home")+"/bin/java","-Xmx128m",
            "-Djava.library.path="+System.getProperty("java.library.path"),"-cp",System.getProperty("archive.test.classpath"),
            FailedTreeCloseProbe::class.java.name,directory.toString()).redirectErrorStream(true).start()
        try{
            if(!process.waitFor(10,java.util.concurrent.TimeUnit.SECONDS)){
                process.destroyForcibly();check(process.waitFor(3,java.util.concurrent.TimeUnit.SECONDS));fail("Actual close-fault test worker did not exit")
            }
            val text=process.inputStream.readBytes().toString(Charsets.UTF_8).trim()
            assertEquals(text,0,process.exitValue());assertEquals("ACTUAL_FAILED_CLOSER_AND_TREE_HELD",text)
        }finally{
            if(process.isAlive){process.destroyForcibly();check(process.waitFor(3,java.util.concurrent.TimeUnit.SECONDS))}
            Files.walk(directory).use{it.sorted(Comparator.reverseOrder()).forEach(Files::delete)}
        }
    }
    internal suspend fun actualCloseProbe(directory:java.nio.file.Path){
        val x=Fixture(fixtureParent=directory);x.open()
        val inputProducer=x.f.sourceNamespace.createArchiveOutput("codec-input",x.bytes.size.toLong(),1024*1024){}
        inputProducer.write(x.bytes);val seal=inputProducer.seal()
        val codecs=OwnedArchiveCodecs(inputProducer,seal,ArchiveLimits())
        val budget=Budget(ArchiveLimits(),null);val plan=(x.session as NativeArchiveSession).prepareNativeExtraction(x.selection(),"partial",ExtractionOptions())
        var stage:ArchivePrivateTreeStage?=null;var actual:java.nio.channels.FileChannel?=null;var closes=0
        val original=IOException("Controlled actual channel closer failure")
        try{x.trees.produce(plan,budget,x.session.sourceOrigins,{stage=it}){
            codecs.zip(dev.muntedcrocodile.filexplorer.storage.PrivateSeekBounds(1024*1024,100000,100000,budget.deadlineNanos),operation,::retainCodec,sourceWork()){_,work->
                work.input({
                    val fd=java.nio.channels.FileChannel.open(x.f.input);actual=fd
                    object:java.io.FilterInputStream(java.nio.channels.Channels.newInputStream(fd)){
                        override fun close(){closes++;super.close();throw original}
                    }
                }){assertTrue(it.read()>=0)}
            }
        };fail("Actual closer failure")}
        catch(error:IOException){assertTrue(generateSequence<Throwable>(error){it.cause}.take(16).any{it===original})}
        assertEquals(1,closes);assertFalse(actual!!.isOpen)
        val held=stage!!;assertEquals(ArchiveFailedSourceResources.UNCERTAIN,held.inspectFailedSource().resources)
        repeat(2){assertTrue(held.settleFailedSource{fail("No unknown-close upgrade")} is Outcome.Failed)}
        assertEquals(1,closes);assertTrue(held.failedSourceSettlement() is Outcome.Failed)
        assertTrue(held.retainedIncompleteProof() is Outcome.Failed);assertFalse(held.inspectIncompleteProof().attempted)
        assertNotNull(x.trees.inspect().entry);assertTrue(Files.exists(x.f.root.resolve("private/tree-slot/partial")))
        assertArrayEquals(x.bytes,Files.readAllBytes(x.f.input))
        FailedTreeCloseProbe.hold(x,inputProducer,codecs,stage,actual)
        // Retain UNKNOWN owner/bytes through test-worker exit. Exit is NOT typed retirement.
    }

}

object FailedTreeCloseProbe {
    private var held:List<Any?> = emptyList()
    internal fun hold(vararg actual:Any?){held=actual.toList()}
    @JvmStatic fun main(args:Array<String>)=runBlocking{
        FailedTreeSourceSettlementTest().actualCloseProbe(java.nio.file.Path.of(args.single()))
        check(held.isNotEmpty());println("ACTUAL_FAILED_CLOSER_AND_TREE_HELD")
    }
}

class FailedTreeSourceFaultCase1Test { @Test fun crcPrimarySurvivesActualResourceSettlementWithoutManifestCleanupOrQuotaRelease(){FailedTreeSourceSettlementTest().crcPrimarySurvivesActualResourceSettlementWithoutManifestCleanupOrQuotaRelease()} }

class FailedTreeSourceFaultCase2Test { @Test fun actualCancelledPartialWriterJoinsBeforeFailedSourceTokenAndPreservesOriginalCause(){FailedTreeSourceSettlementTest().actualCancelledPartialWriterJoinsBeforeFailedSourceTokenAndPreservesOriginalCause()} }

class FailedTreeSourceFaultCase3Test { @Test fun callbackUncertaintyCannotMintTokenEvenAfterActualResourceJoins(){FailedTreeSourceSettlementTest().callbackUncertaintyCannotMintTokenEvenAfterActualResourceJoins()} }

class FailedTreeSourceFaultCase4Test { @Test fun normalPreparationIsNotFailedResourceAuthorityAndFailedTokenDeliveryStaysHeld(){FailedTreeSourceSettlementTest().normalPreparationIsNotFailedResourceAuthorityAndFailedTokenDeliveryStaysHeld()} }
