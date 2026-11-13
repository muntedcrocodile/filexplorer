package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Actual native wrapper custody before CREATE, not a SourceObject reconstructed
 * from inspection facts or a successful simulated decoder. */
class NativeOwnedCaptureTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private val payload="owned actual member bytes 雪".toByteArray()
    private fun zip()=ByteArrayOutputStream().also{out->ZipOutputStream(out).use{zip->
        zip.putNextEntry(ZipEntry("dir/file"));zip.write(payload);zip.closeEntry()
    }}.toByteArray()
    private suspend fun session(f:ArchiveSourcesTest.Fixture,bytes:ByteArray,service:ArchiveService)=
        service.openObserved(f.request(bytes.size.toLong()+1),ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={})
    private suspend fun member(s:ArchiveSession)=ArrayList<ArchiveMember>().also{rows->s.list{rows+=it}}.single()
    @Test fun actualOutputIsIndexedAndRetainedBeforeProducerCreateAndGettersNeverInventSealedSource()=runBlocking {
        val bytes=zip();val f=ArchiveSourcesTest().Fixture(bytes);val service=ArchiveService(f.files,f.pool)
        try{
            val s=session(f,bytes,service);var captured:PrivateArchiveOutput?=null
            val output=s.materializeOwned(member(s),"chosen") { actual->
                captured=actual;assertTrue(actual is AsyncContentClose)
                assertEquals(1,service.inspectNativeSessions().ok().entries.single().independentOutputs)
                assertEquals(1,f.captures.size) // Only parent input: output native producer/CREATE has not started.
                assertEquals(s.sourceOrigins,actual.sourceOrigins);assertTrue(hasArchiveRetirementDependencyOnCurrentThread())
                try{runBlocking(NonCancellable){actual.source()};fail("No fabricated pre-seal source")}
                catch(error:ArchiveException){assertEquals(ArchiveCode.ATTENTION,error.code)}
                assertEquals(1,f.captures.size)
            }
            assertSame(captured,output)
            val artifact=f.captures.single{it.first.source()==output.source()}.first
            assertArrayEquals(payload,f.bytes(artifact));assertFalse(hasArchiveRetirementDependencyOnCurrentThread())
            (output as AsyncContentClose).closeAndJoin().ok();(s as AsyncContentClose).closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun cancelledPreCreateDeliveryKeepsSameConcreteOutputAndOriginalCauseWhenCleanupCannotConfirm()=runBlocking {
        val bytes=zip();val f=ArchiveSourcesTest().Fixture(bytes);val service=ArchiveService(f.files,f.pool)
        val original=CancellationException("Original owned materialization delivery cancellation")
        var captured:PrivateArchiveOutput?=null;var caught:Throwable?=null
        try{
            val s=session(f,bytes,service);val item=member(s)
            val caller=launch{
                val actualCaller=currentCoroutineContext()[Job]!!
                try{s.materializeOwned(item,"cancelled"){actual->captured=actual;assertEquals(1,f.captures.size);actualCaller.cancel(original)}}
                catch(error:CancellationException){caught=error;throw error}
            }
            withTimeout(3000){caller.join()}
            assertTrue(generateSequence(caught){it.cause}.take(16).any{it===original})
            assertNotNull(captured);assertTrue(captured is AsyncContentClose)
            assertEquals(1,service.inspectNativeSessions().ok().entries.single().independentOutputs)
            assertTrue((captured as AsyncContentClose).closeAndJoin() is Outcome.Failed)
            assertTrue((s as AsyncContentClose).closeAndJoin() is Outcome.Failed)
            assertArrayEquals(bytes,Files.readAllBytes(f.input))
        }finally{f.teardown(false)}
    }
    @Test fun failedRetentionStillExposesSameActualOutputBeforeAnyNativeProducerOrOpaqueDecoder()=runBlocking {
        val bytes=zip();val f=ArchiveSourcesTest().Fixture(bytes);val service=ArchiveService(f.files,f.pool)
        val original=java.io.IOException("Controlled output retention failure");var captured:PrivateArchiveOutput?=null
        try{
            val s=session(f,bytes,service)
            try{s.materializeOwned(member(s),"failed"){captured=it;throw original};fail("Original failure")}
            catch(error:java.io.IOException){assertTrue(generateSequence<Throwable>(error){it.cause}.take(16).any{it===original})}
            assertNotNull(captured);assertEquals(1,f.captures.size)
            assertEquals(1,service.inspectNativeSessions().ok().entries.single().independentOutputs)
            assertTrue((captured as AsyncContentClose).closeAndJoin() is Outcome.Failed)
            assertArrayEquals(bytes,Files.readAllBytes(f.input))
        }finally{f.teardown(false)}
    }
    @Test fun legacyOwnedMethodsRefuseWithoutCallbacksAndLeaveOldMethodAvailable()=runBlocking {
        val bytes=zip();val f=ArchiveSourcesTest().Fixture(bytes)
        try{
            val disk=DiskWorkspace();val source=disk.source(f.input)
            val cache=Files.createDirectory(f.root.resolve("legacy"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            ArchiveService(disk,cache).open(source.location,source.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING).use{s->
                val item=member(s);var callbacks=0
                try{s.materializeOwned(item,"out"){callbacks++};fail("No legacy early-custody adapter")}
                catch(error:ArchiveException){assertEquals(ArchiveCode.UNSUPPORTED,error.code)}
                try{s.openNestedOwned(item,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING,retainSession={callbacks++});fail("No legacy nested adapter")}
                catch(error:ArchiveException){assertEquals(ArchiveCode.UNSUPPORTED,error.code)}
                assertEquals(0,callbacks)
                s.materialize(item,"old-method").use{output->assertEquals(payload.size.toLong(),disk.inspect(output.source().location).ok().metadata.sizeBytes.valueOrNull())}
            }
            assertEquals(0L,Files.list(cache).use{it.count()});f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
}
