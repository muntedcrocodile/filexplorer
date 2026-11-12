package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.time.Instant
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

class ObservedViewerTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture failed ${failure.code}: ${failure.message}")}
    private class Caller:CoroutineDispatcher() {
        private val pending=LinkedBlockingQueue<Runnable>()
        override fun dispatch(context:CoroutineContext,block:Runnable){pending.put(block)}
        fun next()=pending.poll(5,TimeUnit.SECONDS) ?: error("Controlled caller delivery did not arrive")
    }
    private inner class Fixture(bytes:ByteArray) {
        val root=Files.createTempDirectory("owned-observed-viewer-")
        val target=Files.write(root.resolve("source"),bytes)
        val disk=DiskBackend()
        val files=OwnedReadDiskWorkspace(disk,BackendFileWorkspace(BackendRegistry(listOf(disk))))
        val editor=EditorService(files,FileDraftStore(root.resolve("drafts")))
        suspend fun request(cap:Long):ObservedReadRequest {
            val actual=files.observation(disk.location(target))
            return ObservedReadRequest(ObservedPathSource(actual.location,PathObservation.from(actual)),Instant.EPOCH,cap)
        }
        suspend fun open(cap:Long)=editor.openObservedViewer(request(cap)){}.ok()
    }
    private suspend fun fixture(bytes:ByteArray,block:suspend(Fixture)->Unit) {
        val f=Fixture(bytes)
        try{block(f)}finally{
            f.files.failClose=false;f.files.falseCloseSuccess=false;f.editor.close();f.root.toFile().deleteRecursively()
        }
    }
    @Test fun actualUtf8LimitRetainsCompletePrefixWithoutReplacementAndCannotResetOrReopen()=runBlocking {
        fixture("safe€suffix".toByteArray()){f->
            val viewer=f.open(6);val output=StringBuilder();val progress=mutableListOf<Long>()
            val result=viewer.text(onReadBytes={progress+=it}){output.append(it.text)}.ok()
            assertEquals("safe",output.toString());assertEquals(ObservedViewerTermination.BYTE_LIMIT,result.termination)
            assertFalse(result.complete);assertFalse(result.receipt.eofObserved);assertEquals(6L,result.receipt.observedBytes)
            assertEquals(6L,progress.last());assertEquals(ObservedViewerState.CLOSED,viewer.snapshot().state)
            val calls=viewer.snapshot().readCalls
            assertEquals(FailureCode.UNSUPPORTED,(viewer.bytes{} as Outcome.Failed).failure.code)
            assertEquals(calls,viewer.snapshot().readCalls);assertEquals(1,f.files.opens)
            assertTrue(f.files.live.isEmpty());assertTrue(f.editor.observedViewerSessions().isEmpty())
            assertTrue(f.editor.drafts().ok().isEmpty())
        }
    }
    @Test fun actualPartialBomPrefixesAreLimitsNotFalseEncodingOrDecodedNul()=runBlocking {
        val examples=listOf(byteArrayOf(0xef.toByte(),0xbb.toByte(),0xbf.toByte(),65) to 1L,
            byteArrayOf(0xff.toByte(),0xfe.toByte(),65,0) to 1L,
            byteArrayOf(0xfe.toByte(),0xff.toByte(),0,65) to 1L,
            byteArrayOf(0,0,0xfe.toByte(),0xff.toByte(),0,0,0,65) to 2L)
        for((bytes,cap) in examples)fixture(bytes){f->
            val viewer=f.open(cap);val chunks=mutableListOf<ViewerTextChunk>()
            val result=viewer.text{chunks+=it}.ok()
            assertEquals(ObservedViewerTermination.BYTE_LIMIT,result.termination);assertEquals(cap,result.receipt.observedBytes)
            assertTrue(chunks.isEmpty());assertTrue(f.files.live.isEmpty())
        }
    }
    @Test fun actualEofIncludesBomAndReadCallsWithoutPromotingOriginalEvidence()=runBlocking {
        val raw=byteArrayOf(0xef.toByte(),0xbb.toByte(),0xbf.toByte())+"café\n".toByteArray()
        fixture(raw){f->
            val request=f.request(1024).let{it.copy(source=it.source.copy(expected=it.source.expected.copy(evidence=it.source.expected.evidence.copy(objectToken=null,revisionToken=null))))}
            val viewer=f.editor.openObservedViewer(request){}.ok();val output=StringBuilder()
            val result=viewer.text{output.append(it.text)}.ok()
            assertEquals("café\n",output.toString());assertTrue(result.complete)
            assertEquals(raw.size.toLong(),result.receipt.observedBytes);assertTrue(result.receipt.readCalls>=2)
            assertEquals(request,result.receipt.request);assertNull(result.receipt.request.source.expected.evidence.objectToken)
            assertNotNull(result.receipt.before!!.evidence.objectToken)
            assertTrue(f.editor.drafts().ok().isEmpty())
        }
    }
    @Test fun exactCapNeverInventsEofAndZeroCapDoesNotAcquire()=runBlocking {
        fixture("actual".toByteArray()){f->
            var retained=false
            assertEquals(FailureCode.UNSUPPORTED,(f.editor.openObservedViewer(f.request(0)){retained=true} as Outcome.Failed).failure.code)
            assertFalse(retained);assertEquals(0,f.files.opens)
            val viewer=f.open(6);val result=viewer.bytes{}.ok()
            assertEquals(ObservedViewerTermination.BYTE_LIMIT,result.termination);assertEquals(1L,result.receipt.readCalls)
            assertFalse(result.receipt.eofObserved)
        }
    }
    @Test fun serviceShutdownCancelsActualConsumerBlockedOnUiAckWithoutTakingCallerScope()=runBlocking {
        fixture("actual bytes".toByteArray()){f->
            val viewer=f.open(1024);val emitted=CompletableDeferred<Unit>()
            val consumer=launch { viewer.bytes { emitted.complete(Unit);awaitCancellation() } }
            emitted.await();assertEquals(1,f.files.live.size)
            withTimeout(5000){f.editor.close();consumer.join()}
            assertTrue(currentCoroutineContext().isActive);assertTrue(consumer.isCancelled)
            assertTrue(f.files.live.isEmpty());assertEquals(ObservedViewerState.CLOSED,viewer.snapshot().state)
            assertEquals(FailureCode.IO,(f.editor.openObservedViewer(f.request(1024)){} as Outcome.Failed).failure.code)
        }
    }
    @Test fun invalidReaderCountsStopWithoutFakeByteChargesOrLaterRead()=runBlocking {
        for(count in listOf(-2,0,65537))fixture("actual bytes".toByteArray()){f->
            val viewer=f.open(1024);f.files.invalidCount=count;var emitted=false
            assertEquals(FailureCode.IO,(viewer.bytes{emitted=true} as Outcome.Failed).failure.code)
            assertFalse(emitted);assertEquals(0L,viewer.snapshot().observedBytes);assertEquals(1L,viewer.snapshot().readCalls)
            assertTrue(f.files.live.isEmpty());assertEquals(1,f.files.opens)
            assertEquals(FailureCode.UNSUPPORTED,(viewer.text{} as Outcome.Failed).failure.code)
        }
    }
    @Test fun cancellationBeforeIoDispatchStillClosesAlreadyAcquiredViewer()=runBlocking {
        fixture("actual bytes".toByteArray()){f->
            val viewer=f.open(1024)
            val consumer=launch(start=CoroutineStart.UNDISPATCHED){
                currentCoroutineContext().cancel()
                viewer.bytes{fail("Cancelled viewer emitted")}
            }
            consumer.join();assertTrue(consumer.isCancelled)
            assertEquals(0L,viewer.snapshot().observedBytes);assertEquals(0L,viewer.snapshot().readCalls)
            assertEquals(ObservedViewerState.CLOSED,viewer.snapshot().state);assertTrue(f.files.live.isEmpty())
        }
    }
    @Test fun failedCloseRetainsExactHolderAndSuccessfulNoopCannotClearIt()=runBlocking {
        fixture("actual bytes".toByteArray()){f->
            val viewer=f.open(1024);f.files.failClose=true
            assertEquals(FailureCode.IO,(viewer.bytes{} as Outcome.Failed).failure.code)
            assertEquals(ObservedViewerState.CLOSE_FAILED,viewer.snapshot().state)
            assertEquals(viewer.id,f.editor.observedViewerSessions().single().id);assertEquals(1,f.files.live.size)
            f.files.falseCloseSuccess=true
            assertEquals(FailureCode.IO,(viewer.closeAndJoin() as Outcome.Failed).failure.code)
            assertEquals(ObservedViewerState.CLOSE_FAILED,viewer.snapshot().state)
            assertEquals(1,f.files.live.size);assertEquals(1,f.files.opens)
            f.files.falseCloseSuccess=false;f.files.failClose=false
            viewer.closeAndJoin().ok();assertTrue(f.files.live.isEmpty());assertTrue(f.editor.observedViewerSessions().isEmpty())
        }
    }
    @Test fun closingOneActualConsumerDoesNotCancelAnotherExplicitViewOrCaller()=runBlocking {
        fixture("actual bytes".toByteArray()){f->
            val first=f.open(1024);val second=f.open(1024)
            val one=CompletableDeferred<Unit>();val two=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
            val a=launch{first.bytes{one.complete(Unit);awaitCancellation()}}
            val b=async{second.bytes{two.complete(Unit);release.await()}}
            one.await();two.await();first.closeAndJoin().ok();a.join()
            assertTrue(a.isCancelled);assertTrue(b.isActive);assertTrue(currentCoroutineContext().isActive)
            assertEquals(1,f.files.live.size);assertEquals(second.id,f.editor.observedViewerSessions().single().id)
            release.complete(Unit);assertTrue(b.await().ok().complete);assertTrue(f.files.live.isEmpty())
        }
    }
    @Test fun simultaneousOwnershipIsBoundedButClosedViewsDoNotConsumeLifetimeCapacity()=runBlocking {
        fixture("actual bytes".toByteArray()){f->
            val live=mutableListOf<ObservedViewerSession>();repeat(16){live+=f.open(1024)}
            var callback=false
            assertEquals(FailureCode.UNSUPPORTED,(f.editor.openObservedViewer(f.request(1024)){callback=true} as Outcome.Failed).failure.code)
            assertFalse(callback);assertEquals(16,f.files.opens)
            for(viewer in live)viewer.closeAndJoin().ok()
            repeat(33){f.open(1024).closeAndJoin().ok()}
            assertEquals(49,f.files.opens);assertTrue(f.files.live.isEmpty());assertTrue(f.editor.observedViewerSessions().isEmpty())
        }
    }
    @Test fun cancelledReadyDeliveryClosesActualOpeningWithoutLosingFailedCustody()=runBlocking {
        fixture("actual bytes".toByteArray()){f->
            val acquiring=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
            f.files.beforeAcquire={acquiring.complete(Unit);release.await()}
            val request=f.request(1024);val caller=Caller();var retained:ObservedViewerSession?=null
            val opening=async(caller){f.editor.openObservedViewer(request){retained=it}}
            caller.next().run();acquiring.await() // caller first dispatch RETURNED while IO is still gated
            release.complete(Unit);val delivery=caller.next()
            assertEquals(ObservedViewerState.READY,retained!!.snapshot().state)
            f.files.failClose=true;opening.cancel();delivery.run()
            while(!opening.isCompleted)caller.next().run()
            try{opening.await();fail("Cancelled opening delivered")}catch(_:CancellationException){}
            assertEquals(ObservedViewerState.CLOSE_FAILED,retained.snapshot().state)
            assertEquals(retained.id,f.editor.observedViewerSessions().single().id);assertEquals(1,f.files.live.size)
            f.files.failClose=false;f.editor.closeObservedViewer(retained.id).ok();assertTrue(f.files.live.isEmpty())
            assertEquals(FailureCode.NOT_FOUND,(f.editor.closeObservedViewer(retained.id) as Outcome.Failed).failure.code)
        }
    }
    @Test fun changedSelectedSourceRefusesBeforeContentAndPostReadChangePreservesPartialOnly()=runBlocking {
        fixture("actual bytes".toByteArray()){f->
            val request=f.request(1024);Files.writeString(f.target,"changed before acquisition")
            assertEquals(FailureCode.CHANGED,(f.editor.openObservedViewer(request){} as Outcome.Failed).failure.code)
            assertTrue(f.files.live.isEmpty())
            val viewer=f.open(1024);var emitted=false
            val result=viewer.bytes{emitted=true;Files.writeString(f.target,"changed during read and grew")}
            assertTrue(emitted);assertEquals(FailureCode.CHANGED,(result as Outcome.Failed).failure.code)
            assertNull(viewer.snapshot().result);assertTrue(f.files.live.isEmpty())
        }
    }
}
