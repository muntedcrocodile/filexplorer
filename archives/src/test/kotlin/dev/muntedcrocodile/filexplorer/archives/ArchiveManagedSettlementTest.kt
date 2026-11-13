package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path

/** Actual native source grant/reader/index settlement, not an Engine preparation,
 * catalog commit, job acknowledgement or permission to submit/replay. */
class ArchiveManagedSettlementTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private suspend fun output(f:ArchiveSourcesTest.Fixture)=ArchiveCreator(f.files,f.pool,
        ArchiveLimits(compressedBytes=1024*1024,cacheBytes=1024*1024)).createOwned(
        listOf(CreationReadSource.Observed("data",f.request(4))),ArchiveFormat.ZIP,"chosen.zip",ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING){}
    private suspend fun read(f:ArchiveSourcesTest.Fixture,source:ArchiveManagedCopySource,retain:(OwnedStrictRead)->Unit={}):ByteArray{
        var reader:OwnedStrictRead?=null
        f.files.openReadPrivateStrict(source.request,source.admission){reader=it;retain(it)}.ok()
        val out=ByteArrayOutputStream();val buffer=ByteArray(32768)
        while(true){val n=reader!!.read(buffer);if(n == -1)break;out.write(buffer,0,n)}
        assertTrue(reader!!.finish().ok().eofObserved)
        return out.toByteArray() // Original source scope owns actual typed close/issuer settlement.
    }
    @Test fun receiptBelongsOnlyToSameActuallyIssuedScopeAndNeverClosedPreOpeningFacts()=runBlocking {
        val f=ArchiveSourcesTest().Fixture(byteArrayOf(3,5,8))
        try{
            val output=output(f);val bytes=f.bytes(f.captures.single().first)
            var first:ArchiveManagedCopySource?=null;var reader:OwnedStrictRead?=null
            val copied=output.withManagedCopySource({first=it;assertTrue(it.settlement() is Outcome.Failed)}){source->
                assertTrue(source.settlement() is Outcome.Failed);read(f,source){reader=it}
            }
            assertArrayEquals(bytes,copied);assertEquals(StrictReadState.CLOSED,reader!!.snapshot().state)
            val receipt=first!!.settlement().ok();assertSame(receipt,first!!.settlement().ok());first!!.verifiesSettlement(receipt).ok()
            val calls=reader!!.snapshot().readCalls;val resources=f.gate.snapshot().ownedResources
            repeat(32){first!!.verifiesSettlement(first!!.settlement().ok()).ok()}
            assertEquals(calls,reader!!.snapshot().readCalls);assertEquals(resources,f.gate.snapshot().ownedResources)
            var second:ArchiveManagedCopySource?=null
            output.withManagedCopySource({second=it}){source->assertTrue(source.verifiesSettlement(receipt) is Outcome.Failed)}
            val other=second!!.settlement().ok();assertNotSame(receipt,other);assertTrue(first!!.verifiesSettlement(other) is Outcome.Failed)
            var untouched:ArchiveManagedCopySource?=null
            try{output.withManagedCopySource({untouched=it;throw java.io.IOException("Controlled pre-opening failure")}){fail("No body")}}
            catch(_:java.io.IOException){}
            assertEquals(ArchiveManagedSourceState.CLOSED,untouched!!.snapshot().state)
            assertTrue(untouched!!.settlement() is Outcome.Failed);assertTrue(untouched!!.verifiesSettlement(receipt) is Outcome.Failed)
            (output as AsyncContentClose).closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun cancelledDeliveryRetainsTypedSettlementAfterSameActualReaderAndOpeningJoin()=runBlocking {
        val f=ArchiveSourcesTest().Fixture(byteArrayOf(3,5,8));val entered=CompletableDeferred<Unit>()
        val original=CancellationException("Original managed source delivery cancellation")
        var caught:Throwable?=null;var borrow:ArchiveManagedCopySource?=null;var reader:OwnedStrictRead?=null
        try{
            val output=output(f);val source=output.source()
            val caller=launch{try{output.withManagedCopySource({borrow=it}){held->
                read(f,held){reader=it};entered.complete(Unit);awaitCancellation()
            }}catch(error:CancellationException){caught=error;throw error}}
            withTimeout(3000){entered.await()};assertTrue(borrow!!.settlement() is Outcome.Failed)
            caller.cancel(original);withTimeout(3000){caller.join()}
            assertTrue(generateSequence(caught){it.cause}.take(16).any{it===original})
            assertEquals(StrictReadState.CLOSED,reader!!.snapshot().state)
            val receipt=borrow!!.settlement().ok();borrow!!.verifiesSettlement(receipt).ok()
            assertFalse(borrow!!.snapshot().openingTaskRunning);assertEquals(source,output.source())
            assertEquals(0,f.pool.inspect().ok().entries.single().managedSourceScopes)
            (output as AsyncContentClose).closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun failedOwnerIndexPublicationRetainsSameHolderAndRefusesReceiptDespiteClosedActualReader()=runBlocking {
        val f=ArchiveSourcesTest().Fixture(byteArrayOf(3,5,8))
        try{
            val output=output(f);val source=output.source();val path=Path.of((source.location as Location.Local).navigationPath.value)
            val before=Files.readAllBytes(path);val artifact=f.captures.single().first
            artifact.managedSourcePublicationFaultForTests()
            var borrow:ArchiveManagedCopySource?=null;var reader:OwnedStrictRead?=null
            try{output.withManagedCopySource({borrow=it}){read(f,it){actual->reader=actual}};fail("Index publication must not succeed")}
            catch(error:ContentCloseException){assertEquals(FailureCode.AMBIGUOUS_OUTCOME,error.failure.code)}
            assertEquals(StrictReadState.CLOSED,reader!!.snapshot().state)
            assertEquals(ArchiveManagedSourceState.CLOSE_FAILED,borrow!!.snapshot().state)
            repeat(2){assertTrue(borrow!!.settlement() is Outcome.Failed)}
            assertEquals(1,f.pool.inspect().ok().entries.single().managedSourceScopes)
            assertTrue((output as AsyncContentClose).closeAndJoin() is Outcome.Failed)
            assertArrayEquals(before,Files.readAllBytes(path))
        }finally{f.teardown(false)}
    }
}
