package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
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

internal class ArchiveIncompleteProofFixture(val limits:ArchiveLimits=ArchiveLimits(),corrupt:Boolean=true,
    onManifest:(ArchivePrivateTreeStage)->Unit={},includeEngine:Boolean=false){
    val data=byteArrayOf(3,5,8,13)
    val bytes=ByteArrayOutputStream().also{out->ZipOutputStream(out).use{z->
        z.putNextEntry(ZipEntry("file").apply{method=ZipEntry.STORED;size=4;compressedSize=4;crc=CRC32().also{it.update(data)}.value})
        z.write(data);z.closeEntry()
    }}.toByteArray().also{array->val b=ByteBuffer.wrap(array).order(ByteOrder.LITTLE_ENDIAN)
        val at=array.indices.first{it+4<array.size&&b.getInt(it)==0x02014b50};if(corrupt)b.putInt(at+16,b.getInt(at+16) xor 1)}
    val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true,includeEngine=includeEngine)
    var p:PrivateArchiveTreeProducer?=null;var stage:ArchivePrivateTreeStage?=null
    val trees=f.nativeTrees({},onProducerCaptured={_,actual->p=actual},onManifestCaptured={s,_,_,_->onManifest(s)})
    lateinit var session:ArchiveSession
    suspend fun failed(){
        session=ArchiveService(f.files,f.pool,limits).openObserved(f.request(bytes.size.toLong()+1),ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={})
        try{session.stageNativeTree(session.selectForExtraction(listOf(Location.Archive(session.container,""))),"partial",ExtractionOptions(),trees){stage=it};fail("Actual CRC failure")}
        catch(e:ArchiveException){assertEquals(ArchiveCode.CORRUPT_OR_PASSWORD,e.code)}
    }
    fun hold(){ArchiveHeldTestOwners.retain(this)} // No incomplete disposal method; exit is not typed retirement.
    fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Actual fixture ${failure.code}")}
}
class ArchiveIncompleteProofTest {
    @Test fun actualCrcPartialProducesOriginalProofButKeepsEveryByteIndexAndDebit()=runBlocking {
        val x=ArchiveIncompleteProofFixture()
        try{with(x){failed();val actual=stage!!
            assertEquals(PrivateArchiveTreeState.INCOMPLETE_STOPPED,p!!.snapshot().state)
            val settlement=actual.settleFailedSource{}.ok();var opening:NativeIncompleteTreeOpening?=null;var retained:ArchiveIncompleteTreeProof?=null
            val proof=actual.prepareIncompleteDispositionProof(settlement,{o->
                opening=o;assertEquals(NativeIncompleteProofState.OPENING,o.snapshot().state);assertNull(o.confirmedPermit())
                assertTrue(hasArchiveRetirementDependencyOnCurrentThread())
            },{value->retained=value;assertSame(value,actual.retainedIncompleteProof().ok());actual.verifiesIncompleteProof(value).ok()}).ok()
            assertSame(retained,proof);assertSame(opening,proof.opening);assertSame(proof.permit,opening!!.confirmedPermit())
            val facts=f.treeCatalog!!.inspectIncompleteProof(f.treeCatalogIdentity,proof.work,proof.permit).ok()
            assertEquals("partial",facts.rawRootName);assertEquals(2,facts.entriesIncludingRoot)
            assertEquals(PrivateArchiveTreeState.INCOMPLETE_PROVEN,p!!.snapshot().state)
            assertTrue(actual.extractionReport() is Outcome.Failed);assertFalse(proof.deliveryUncertain)
            assertTrue(actual.prepareIncompleteDispositionProof(settlement,{fail("No freeze replay")},{fail("No new wrapper")}) is Outcome.Failed)
            assertNotNull(trees.inspect().entry);assertEquals(4L,trees.inspect().entry!!.reservedBytes)
            assertArrayEquals(data,Files.readAllBytes(f.root.resolve("private/tree-slot/partial/file")))
            assertArrayEquals(bytes,Files.readAllBytes(f.input));assertTrue(trees.closeAndJoin() is Outcome.Failed)
        }}finally{x.hold()}
    }
}
class ArchiveIncompleteProofDeliveryFaultTest {
    @Test fun thrownWrapperDeliveryRetainsExactConfirmedPointerWithoutDisposalAuthority()=runBlocking {
        val x=ArchiveIncompleteProofFixture();val original=IOException("Controlled proof delivery failure")
        try{with(x){failed();val actual=stage!!;val settled=actual.settleFailedSource{}.ok();var escaped:ArchiveIncompleteTreeProof?=null
            try{actual.prepareIncompleteDispositionProof(settled,{},{escaped=it;throw original});fail("Original Root callback failure")}
            catch(e:IOException){assertTrue(generateSequence<Throwable>(e){it.cause}.take(16).any{it===original})}
            val retained=actual.retainedIncompleteProof().ok();assertSame(escaped,retained);assertTrue(retained.deliveryUncertain)
            actual.verifiesIncompleteProof(retained).ok();assertTrue(actual.inspectIncompleteProof().deliveryUncertain)
            assertNotNull(trees.inspect().entry);assertArrayEquals(data,Files.readAllBytes(f.root.resolve("private/tree-slot/partial/file")))
        }}finally{x.hold()}
    }
}
class ArchiveIncompleteProofOpeningFaultTest {
    @Test fun failedOpeningCaptureRetainsSameUnknownOpeningAndNeverRetries()=runBlocking {
        val x=ArchiveIncompleteProofFixture();val original=IOException("Controlled proof-opening retention failure")
        try{with(x){failed();val actual=stage!!;val settled=actual.settleFailedSource{}.ok();var opening:NativeIncompleteTreeOpening?=null
            try{actual.prepareIncompleteDispositionProof(settled,{opening=it;throw original},{fail("No proof")});fail("Original capture failure")}
            catch(e:IOException){assertTrue(generateSequence<Throwable>(e){it.cause}.take(16).any{it===original})}
            assertEquals(NativeIncompleteProofState.UNKNOWN,opening!!.snapshot().state);assertNull(opening!!.confirmedPermit())
            assertTrue(actual.retainedIncompleteProof() is Outcome.Failed)
            assertTrue(actual.prepareIncompleteDispositionProof(settled,{fail("No retry")},{fail("No proof")}) is Outcome.Failed)
            assertNotNull(trees.inspect().entry);assertArrayEquals(data,Files.readAllBytes(f.root.resolve("private/tree-slot/partial/file")))
        }}finally{x.hold()}
    }
}

class ArchiveIncompleteProofCancelledDeliveryTest {
    @Test fun originalCallerCancellationAfterProofRetainsExactNativePointerAndNoImplicitIntent()=runBlocking {
        val x=ArchiveIncompleteProofFixture();val original=CancellationException("Original confirmed-proof delivery cancellation")
        var escaped:ArchiveIncompleteTreeProof?=null;var caught:Throwable?=null
        try{with(x){failed();val actual=stage!!;val settled=actual.settleFailedSource{}.ok()
            val caller=launch{val actualCaller=currentCoroutineContext()[Job]!!
                try{actual.prepareIncompleteDispositionProof(settled,{},{escaped=it;actualCaller.cancel(original)})}
                catch(e:CancellationException){caught=e;throw e}}
            withTimeout(3000){caller.join()};assertTrue(generateSequence(caught){it.cause}.take(16).any{it===original})
            val retained=actual.retainedIncompleteProof().ok();assertSame(escaped,retained)
            assertTrue(retained.deliveryUncertain);actual.verifiesIncompleteProof(retained).ok()
            assertNotNull(trees.inspect().entry);assertArrayEquals(data,Files.readAllBytes(f.root.resolve("private/tree-slot/partial/file")))
        }}finally{x.hold()}
    }
}
internal suspend fun controlledCancelledPartial(x:ArchiveIncompleteProofFixture,budget:Budget):Pair<ArchivePrivateTreeStage,ArchiveFailedTreeSourceSettlement> = with(x){
    session=ArchiveService(f.files,f.pool).openObserved(f.request(bytes.size.toLong()+1),ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={})
    val plan=(session as NativeArchiveSession).prepareNativeExtraction(session.selectForExtraction(listOf(Location.Archive(session.container,""))),"partial",ExtractionOptions())
    val original=CancellationException("Original controlled Native partial-writer cancellation")
    try{trees.produce(plan,budget,session.sourceOrigins,{stage=it}){
        io{val target=sink(plan.files.single());target.write(data,0,2)};throw original
    };fail("Original cancellation")}
    catch(e:CancellationException){assertTrue(generateSequence<Throwable>(e){it.cause}.take(16).any{it===original})}
    val actual=stage!!;assertEquals(ArchiveTreePrimaryFailureKind.CANCELLED,actual.inspectFailedSource().primaryKind)
    assertEquals(PrivateArchiveTreeState.INCOMPLETE_STOPPED,p!!.snapshot().state)
    actual to actual.settleFailedSource{}.ok()
}
class ArchiveIncompleteProofOriginalBudgetTest {
    @Test fun originalSharedWorkExhaustionCannotGetFreshProofAllowance()=runBlocking {
        val x=ArchiveIncompleteProofFixture();val limits=ArchiveLimits(workBytes=1024)
        try{with(x){val budget=Budget(limits,null);val(actual,settled)=controlledCancelledPartial(x,budget)
            var exhausted=false
            repeat(1025){if(!exhausted)try{budget.check(1)}catch(e:ArchiveException){assertEquals(ArchiveCode.LIMIT,e.code);exhausted=true}}
            assertTrue(exhausted);var opening:NativeIncompleteTreeOpening?=null
            assertTrue(actual.prepareIncompleteDispositionProof(settled,{opening=it},{fail("No reset")}) is Outcome.Failed)
            assertEquals(NativeIncompleteProofState.UNKNOWN,opening!!.snapshot().state)
            assertTrue(actual.retainedIncompleteProof() is Outcome.Failed)
            try{budget.forOperation(null).check(1);fail("No allowance refund")}catch(e:ArchiveException){assertEquals(ArchiveCode.LIMIT,e.code)}
            assertArrayEquals(data.copyOf(2),Files.readAllBytes(f.root.resolve("private/tree-slot/partial/file")))
        }}finally{x.hold()}
    }
}
class ArchiveIncompleteProofOriginalDeadlineTest {
    @Test fun cancelledSourceCleanupViewKeepsOriginalEndAndExpiredProofRefuses()=runBlocking {
        val x=ArchiveIncompleteProofFixture()
        try{with(x){val budget=Budget(ArchiveLimits(milliseconds=1000),null)
            val(actual,settled)=controlledCancelledPartial(x,budget)
            val wait=(budget.deadlineNanos-System.nanoTime()).coerceAtLeast(0)/1_000_000+2
            delay(wait);assertTrue(System.nanoTime()>=budget.deadlineNanos)
            var opening:NativeIncompleteTreeOpening?=null
            assertTrue(actual.prepareIncompleteDispositionProof(settled,{opening=it},{fail("No fresh end")}) is Outcome.Failed)
            assertEquals(NativeIncompleteProofState.UNKNOWN,opening!!.snapshot().state)
            assertTrue(actual.retainedIncompleteProof() is Outcome.Failed)
            assertArrayEquals(data.copyOf(2),Files.readAllBytes(f.root.resolve("private/tree-slot/partial/file")))
        }}finally{x.hold()}
    }
}
class ArchiveIncompleteProofNormalManifestRefusalTest {
    @Test fun failedDeliveryOfNormalManifestNeverBecomesIncompleteEligibility()=runBlocking {
        val original=CancellationException("Original post-manifest caller cancellation")
        var callerJob:Job?=null
        val x=ArchiveIncompleteProofFixture(corrupt=false,onManifest={callerJob!!.cancel(original)})
        var caught:Throwable?=null
        try{with(x){session=ArchiveService(f.files,f.pool).openObserved(f.request(bytes.size.toLong()+1),ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={})
            val selected=session.selectForExtraction(listOf(Location.Archive(session.container,"")))
            val caller=launch{callerJob=currentCoroutineContext()[Job]
                try{session.stageNativeTree(selected,"partial",ExtractionOptions(),trees){stage=it}}
                catch(e:CancellationException){caught=e;throw e}}
            withTimeout(3000){caller.join()};assertTrue(generateSequence(caught){it.cause}.take(16).any{it===original})
            val actual=stage!!;actual.extractionReport().ok();val settled=actual.settleFailedSource{}.ok()
            assertTrue(actual.prepareIncompleteDispositionProof(settled,{fail("Native must refuse before opening")},{fail("No incomplete proof")}) is Outcome.Failed)
            assertNull(actual.inspectIncompleteProof().opening);assertTrue(actual.retainedIncompleteProof() is Outcome.Failed)
            assertNotNull(trees.inspect().entry)
        }}finally{x.f.teardown(false)} // SAME actual normal manifest host catalog ACK, never incomplete effect.
    }
}

class ArchiveIncompleteProofCancelledSourceTest {
    @Test fun originalCancelledPartialCanProveOnlyAfterTypedSourceJoinsAndCallbackCannotRetireItself()=runBlocking {
        val x=ArchiveIncompleteProofFixture()
        try{with(x){
            val(actual,settled)=controlledCancelledPartial(x,Budget(ArchiveLimits(),null))
            val caller=currentCoroutineContext()[Job]!!
            val proof=actual.prepareIncompleteDispositionProof(settled,{opening->
                assertNull(opening.confirmedPermit())
                runBlocking(NonCancellable){
                    assertTrue(actual.prepareIncompleteDispositionProof(settled,{fail("No self freeze")},{fail("No wrapper")}) is Outcome.Failed)
                }
                assertTrue(caller.isActive)
            },{value->assertSame(value,actual.retainedIncompleteProof().ok())}).ok()
            actual.verifiesIncompleteProof(proof).ok()
            assertEquals(ArchiveTreePrimaryFailureKind.CANCELLED,actual.inspectFailedSource().primaryKind)
            assertEquals(PrivateArchiveTreeState.INCOMPLETE_PROVEN,p!!.snapshot().state)
            assertEquals(2,f.treeCatalog!!.inspectIncompleteProof(f.treeCatalogIdentity,proof.work,proof.permit).ok().entriesIncludingRoot)
            assertArrayEquals(data.copyOf(2),Files.readAllBytes(f.root.resolve("private/tree-slot/partial/file")))
            assertNotNull(trees.inspect().entry);assertTrue(actual.extractionReport() is Outcome.Failed)
        }}finally{x.hold()}
    }
}
