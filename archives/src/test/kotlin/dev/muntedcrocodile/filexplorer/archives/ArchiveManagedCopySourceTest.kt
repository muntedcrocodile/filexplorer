package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/** Actual output producer/private strict readers. Callback bytes are NOT an engine
 * preparation, journal, admission or discard acknowledgement. */
class ArchiveManagedCopySourceTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private suspend fun output(f:ArchiveSourcesTest.Fixture)=ArchiveCreator(f.files,f.pool,
        ArchiveLimits(compressedBytes=1024*1024,cacheBytes=1024*1024)).createOwned(
        listOf(CreationReadSource.Observed("data",f.request(4))),ArchiveFormat.ZIP,"chosen.zip",ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING){}
    @Test fun sameNativeOutputIssuesGuardedExactRequestAndActualPrivateGrantUntilTypedSettlement()=runBlocking {
        val f=ArchiveSourcesTest().Fixture(byteArrayOf(3,5,8));val independent=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        try{
            val output=output(f);val original=output.source();val bytes=f.bytes(f.captures.single().first)
            var captured:ArchiveManagedCopySource?=null;var actualReader:OwnedStrictRead?=null
            val copied=output.withManagedCopySource({actual->
                captured=actual;assertEquals(ArchiveManagedSourceState.OPENING,actual.snapshot().state)
                assertTrue(hasArchiveRetirementDependencyOnCurrentThread())
            }){borrow->
                assertSame(captured,borrow);assertEquals(original,borrow.request.source);assertEquals(bytes.size.toLong()+1,borrow.request.maxObservedBytes)
                assertEquals("chosen.zip",borrow.rawName);assertEquals(bytes.size.toLong(),borrow.sizeBytes)
                assertEquals(MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)},borrow.sha256)
                assertEquals(1,f.pool.inspect().ok().entries.single().managedSourceScopes)
                assertEquals(FailureCode.CONFLICT,(independent.async{(output as AsyncContentClose).closeAndJoin()}.await() as Outcome.Failed).failure.code)
                val out=ByteArrayOutputStream();val buffer=ByteArray(32768)
                f.files.openReadPrivateStrict(borrow.request,borrow.admission){actualReader=it}.ok()
                while(true){val n=actualReader!!.read(buffer);if(n == -1)break;out.write(buffer,0,n)}
                assertTrue(actualReader!!.finish().ok().eofObserved);actualReader!!.closeAndJoin().ok();out.toByteArray()
            }
            assertArrayEquals(bytes,copied);assertEquals(StrictReadState.CLOSED,actualReader!!.snapshot().state)
            assertEquals(ArchiveManagedSourceState.CLOSED,captured!!.snapshot().state);assertEquals(0,f.pool.inspect().ok().entries.single().managedSourceScopes)
            assertEquals(original,output.source());assertFalse(hasArchiveRetirementDependencyOnCurrentThread())
            try{captured!!.admission;fail("Closed scope cannot export a capability") }catch(_:IllegalStateException){}
            (output as AsyncContentClose).closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}finally{independent.cancel();independent.coroutineContext[Job]!!.join()}
    }
    @Test fun unusedScopesReclaimExactPermitCapacityAndEscapedGrantCannotReadLater()=runBlocking {
        val f=ArchiveSourcesTest().Fixture(byteArrayOf(3,5,8))
        try{
            val output=output(f);var escaped:PrivateReadAdmission?=null;var request:StrictReadRequest?=null
            repeat(64){output.withManagedCopySource({}){borrow->escaped=borrow.admission;request=borrow.request}}
            assertEquals(0,f.pool.inspect().ok().entries.single().managedSourceScopes)
            var denied:OwnedStrictRead?=null
            assertTrue(f.files.openReadPrivateStrict(request!!,escaped!!){denied=it} is Outcome.Failed)
            denied?.closeAndJoin()?.ok()
            (output as AsyncContentClose).closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun cancellationClosesSameActualReaderKeepsOriginalCauseAndRetainsOutput()=runBlocking {
        val f=ArchiveSourcesTest().Fixture(byteArrayOf(3,5,8));val entered=CompletableDeferred<Unit>()
        val original=CancellationException("Original private managed source cancellation")
        var caught:Throwable?=null;var reader:OwnedStrictRead?=null;var borrow:ArchiveManagedCopySource?=null
        try{
            val output=output(f);val before=output.source()
            val caller=launch{try{output.withManagedCopySource({borrow=it}){source->
                f.files.openReadPrivateStrict(source.request,source.admission){reader=it}.ok()
                entered.complete(Unit);awaitCancellation()
            }}catch(error:CancellationException){caught=error;throw error}}
            withTimeout(3000){entered.await()};caller.cancel(original);withTimeout(3000){caller.join()}
            assertTrue(generateSequence(caught){it.cause}.take(16).any{it===original})
            assertEquals(StrictReadState.CLOSED,reader!!.snapshot().state);assertEquals(ArchiveManagedSourceState.CLOSED,borrow!!.snapshot().state)
            assertEquals(before,output.source());assertEquals(0,f.pool.inspect().ok().entries.single().managedSourceScopes)
            (output as AsyncContentClose).closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun preOpeningRetainerFailureReleasesOnlyActualUnenteredScopeWithoutCallingBody()=runBlocking {
        val f=ArchiveSourcesTest().Fixture(byteArrayOf(3,5,8));val original=java.io.IOException("Controlled actual borrow retention failure")
        var borrow:ArchiveManagedCopySource?=null;var called=false
        try{
            val output=output(f);val before=f.gate.snapshot().ownedResources
            try{output.withManagedCopySource({borrow=it;throw original}){called=true};fail("Original retention failure")}
            catch(caught:java.io.IOException){assertTrue(generateSequence<Throwable>(caught){it.cause}.take(16).any{it===original})}
            assertFalse(called);assertEquals(ArchiveManagedSourceState.CLOSED,borrow!!.snapshot().state)
            assertEquals(before,f.gate.snapshot().ownedResources);assertEquals(0,f.pool.inspect().ok().entries.single().managedSourceScopes)
            output.withManagedCopySource({}){assertEquals("chosen.zip",it.rawName)}
            (output as AsyncContentClose).closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun legacyOutputDefaultRefusesBeforeSourceOrActionCanBeUsed()=runBlocking {
        val legacy=object:PrivateArchiveOutput(){
            override suspend fun source():SourceObject=error("No source conversion")
            override suspend fun prepareCopy(destination:Location,binding:DirectoryBinding):OperationRequest.Copy=error("No fake request")
            override fun close(){}
        }
        try{legacy.withManagedCopySource({fail("No legacy borrow")}){fail("No legacy action")};fail("Unsupported")}
        catch(error:ArchiveException){assertEquals(ArchiveCode.UNSUPPORTED,error.code)}
    }
    @Test fun retentionBoundaryCancellationJoinsOpeningAndNeverInvokesManagedBody()=runBlocking {
        val f=ArchiveSourcesTest().Fixture(byteArrayOf(3,5,8));val original=CancellationException("Original retained-before-open cancellation")
        var borrowed:ArchiveManagedCopySource?=null;var called=false;var caught:Throwable?=null
        try{
            val output=output(f);val resources=f.gate.snapshot().ownedResources
            val caller=launch{
                val originalJob=currentCoroutineContext()[Job]!!
                try{output.withManagedCopySource({borrowed=it;originalJob.cancel(original)}){called=true}}
                catch(cancel:CancellationException){caught=cancel;throw cancel}
            }
            withTimeout(3000){caller.join()}
            assertTrue(generateSequence(caught){it.cause}.take(16).any{it===original});assertFalse(called)
            assertEquals(ArchiveManagedSourceState.CLOSED,borrowed!!.snapshot().state)
            assertEquals(0,f.pool.inspect().ok().entries.single().managedSourceScopes)
            assertEquals(resources,f.gate.snapshot().ownedResources)
            (output as AsyncContentClose).closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
}
