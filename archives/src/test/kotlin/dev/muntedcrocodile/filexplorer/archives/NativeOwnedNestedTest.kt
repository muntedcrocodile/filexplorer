package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Real Native/codec bytes and actual nested task/owner custody. No Engine/App
 * admission, recovery adoption, device or successful unknown-close claim. */
class NativeOwnedNestedTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private fun zip(bytes:ByteArray,name:String)=ByteArrayOutputStream().also{out->ZipOutputStream(out).use{z->
        z.putNextEntry(ZipEntry(name));z.write(bytes);z.closeEntry()
    }}.toByteArray()
    private suspend fun parent(f:ArchiveSourcesTest.Fixture,bytes:ByteArray,service:ArchiveService)=
        service.openObserved(f.request(bytes.size.toLong()+1),ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={})
    private suspend fun member(s:ArchiveSession)=ArrayList<ArchiveMember>().also{rows->s.list{rows+=it}}.single()
    private suspend fun read(s:ArchiveSession):ByteArray{
        val view=s.workspace();val rows=ArrayList<DirectoryEntry>()
        view.list(Location.Archive(s.container,"")){if(it is ListingEvent.Entries)rows+=it.entries}.ok()
        val actual=view.openRead(rows.single().location,rows.single().evidence).ok();val out=ByteArrayOutputStream();val buffer=ByteArray(257)
        try{while(true){val n=actual.read(buffer);if(n == -1)break;out.write(buffer,0,n)}}
        finally{withContext(NonCancellable){withContext(Dispatchers.IO){actual.closeContent()}}}
        return out.toByteArray()
    }
    @Test fun actualNestedOwnerIsRetainedBeforeIntermediateCreateAndOpeningGettersCannotReadOrInventOrigin()=runBlocking {
        val payload="owned nested actual bytes 雪".toByteArray();val bytes=zip(zip(payload,"file"),"inner.zip")
        val f=ArchiveSourcesTest().Fixture(bytes);val service=ArchiveService(f.files,f.pool)
        try{
            val p=parent(f,bytes,service);val original=member(p);var captured:ArchiveSession?=null
            val child=p.openNestedOwned(original,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING,retainSession={actual->
                captured=actual;assertTrue(actual is AsyncContentClose)
                assertEquals(1,service.inspectNativeSessions().ok().entries.single().nestedSessions)
                assertEquals(1,f.captures.size) // Source only, no intermediate producer/CREATE.
                assertEquals(original.location,actual.container);assertEquals(ArchiveFormat.ZIP,actual.format)
                assertEquals(p.sourceOrigins,actual.sourceOrigins);assertTrue(actual.inspectContentOwners() is Outcome.Failed)
                assertTrue(hasArchiveRetirementDependencyOnCurrentThread())
                try{runBlocking(NonCancellable){actual.workspace()};fail("No opening data facade")}
                catch(error:ArchiveException){assertEquals(ArchiveCode.ATTENTION,error.code)}
                assertEquals(1,f.captures.size)
            })
            assertSame(captured,child);assertArrayEquals(payload,read(child));assertEquals(1,f.opens)
            assertEquals(2,child.sourceOrigins.size);assertTrue(child.sourceOrigins.first() is ArchiveSourceOrigin.Observed)
            val origin=child.sourceOrigins.last() as ArchiveSourceOrigin.Member
            assertSame(original,origin.member);assertEquals(64,origin.sha256.length)
            assertTrue((p as AsyncContentClose).closeAndJoin() is Outcome.Failed)
            (child as AsyncContentClose).closeAndJoin().ok();p.closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun hiddenEncryptedSevenZOwnedNestedRetainsExactObservedOriginAndAuthenticatesRealBytes()=runBlocking {
        val inner=javaClass.getResourceAsStream("/sevenz/hidden-aes.7z")!!.use{it.readBytes()}
        val bytes=zip(inner,"inner.7z");val f=ArchiveSourcesTest().Fixture(bytes);val service=ArchiveService(f.files,f.pool)
        val password="FixtureOnly".toCharArray();var captured:ArchiveSession?=null
        try{
            val p=parent(f,bytes,service);val item=member(p)
            val child=p.openNestedOwned(item,ArchiveFormat.SEVEN_Z,ArchiveConsent.EXPLICIT_STAGING,password){captured=it}
            assertSame(captured,child);assertArrayEquals("archive fixture: café 雪\n".toByteArray(),read(child))
            assertEquals(p.sourceOrigins.first(),child.sourceOrigins.first())
            assertSame(item,(child.sourceOrigins.last() as ArchiveSourceOrigin.Member).member)
            assertEquals(1,f.opens);assertArrayEquals(bytes,Files.readAllBytes(f.input))
            assertArrayEquals("FixtureOnly".toCharArray(),password)
            (child as AsyncContentClose).closeAndJoin().ok();(p as AsyncContentClose).closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}finally{password.fill('\u0000')}
    }
    @Test fun aesZipOwnedNestedRetainsOriginalPasswordCopyAndChecksActualPayload()=runBlocking {
        val payload="encrypted owned nested 雪".toByteArray();val password="FixtureOnly".toCharArray()
        val inner=ByteArrayOutputStream().also{output->
            net.lingala.zip4j.io.outputstream.ZipOutputStream(output,password).use{encrypted->
                encrypted.putNextEntry(net.lingala.zip4j.model.ZipParameters().apply{
                    fileNameInZip="file";entrySize=payload.size.toLong();isEncryptFiles=true
                    encryptionMethod=net.lingala.zip4j.model.enums.EncryptionMethod.AES
                    aesKeyStrength=net.lingala.zip4j.model.enums.AesKeyStrength.KEY_STRENGTH_256
                });encrypted.write(payload);encrypted.closeEntry()
            }
        }.toByteArray()
        val bytes=zip(inner,"inner.zip");val f=ArchiveSourcesTest().Fixture(bytes);val service=ArchiveService(f.files,f.pool)
        try{
            val p=parent(f,bytes,service);val item=member(p);var captured:ArchiveSession?=null
            val child=p.openNestedOwned(item,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING,password){captured=it}
            assertSame(captured,child);assertArrayEquals(payload,read(child))
            assertEquals(1,f.opens);assertSame(item,(child.sourceOrigins.last() as ArchiveSourceOrigin.Member).member)
            assertArrayEquals("FixtureOnly".toCharArray(),password);assertArrayEquals(bytes,Files.readAllBytes(f.input))
            (child as AsyncContentClose).closeAndJoin().ok();(p as AsyncContentClose).closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}finally{password.fill('\u0000')}
    }
    @Test fun cancellationAtEarlyRetentionJoinsActualNeverStartedTaskAndKeepsConcreteClosedOwner()=runBlocking {
        val bytes=zip(zip(byteArrayOf(3,5,8),"file"),"inner.zip");val f=ArchiveSourcesTest().Fixture(bytes)
        val service=ArchiveService(f.files,f.pool);val original=CancellationException("Original nested retention cancellation")
        var captured:ArchiveSession?=null;var caught:Throwable?=null
        try{
            val p=parent(f,bytes,service);val item=member(p)
            val caller=launch{
                val actualCaller=currentCoroutineContext()[Job]!!
                try{p.openNestedOwned(item,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING,retainSession={captured=it;actualCaller.cancel(original)})}
                catch(error:CancellationException){caught=error;throw error}
            }
            withTimeout(3000){caller.join()};assertNotNull(captured)
            assertTrue(generateSequence(caught){it.cause}.take(16).any{it===original})
            (captured as AsyncContentClose).closeAndJoin().ok()
            assertEquals(1,f.captures.size);assertEquals(0,service.inspectNativeSessions().ok().entries.single().nestedSessions)
            assertArrayEquals(bytes,Files.readAllBytes(f.input));(p as AsyncContentClose).closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun cancellationDuringCapturedIntermediateCreationWaitsSameLowerWorkerAndRequiresActualDisposition()=runBlocking {
        val bytes=zip(zip(byteArrayOf(3,5,8),"file"),"inner.zip")
        val entered=CompletableDeferred<Unit>();val release=CountDownLatch(1);var producers=0
        val f=ArchiveSourcesTest().Fixture(bytes,producerCaptured={_,_->if(++producers==2){entered.complete(Unit);check(release.await(3,TimeUnit.SECONDS))}})
        val service=ArchiveService(f.files,f.pool);val original=CancellationException("Original nested intermediate cancellation")
        var captured:ArchiveSession?=null;var caught:Throwable?=null
        try{
            val p=parent(f,bytes,service);val item=member(p)
            val caller=launch{try{p.openNestedOwned(item,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING,retainSession={captured=it})}
                catch(error:CancellationException){caught=error;throw error}}
            withTimeout(3000){entered.await()};assertNotNull(captured);caller.cancel(original)
            val closing=async(Dispatchers.IO){(captured as AsyncContentClose).closeAndJoin()}
            try{assertNull(withTimeoutOrNull(100){closing.await()})}finally{release.countDown()}
            withTimeout(3000){caller.join();closing.await().ok()}
            assertTrue(generateSequence(caught){it.cause}.take(16).any{it===original})
            (captured as AsyncContentClose).closeAndJoin().ok()
            assertEquals(1,f.pool.inspect().ok().entries.size) // Original source only: exact partial disposition acknowledged.
            assertFalse(Files.exists(f.root.resolve("private/slot1/nested.container")))
            (p as AsyncContentClose).closeAndJoin().ok()
            assertArrayEquals(bytes,Files.readAllBytes(f.input))
        }finally{release.countDown();f.teardown(false)}
    }
    @Test fun failedOpaqueEncryptedHeaderInitializationKeepsActualChildOwnerAndSameOriginalSource(){
        val directory=Files.createTempDirectory("nested-unknown-worker-")
        val process=ProcessBuilder(System.getProperty("java.home")+"/bin/java","-Xmx128m",
            "-Djava.library.path="+System.getProperty("java.library.path"),"-cp",System.getProperty("archive.test.classpath"),
            NativeOwnedNestedFailureProbe::class.java.name,directory.toString()).redirectErrorStream(true).start()
        try{
            if(!process.waitFor(10,TimeUnit.SECONDS)){
                process.destroyForcibly();assertTrue(process.waitFor(3,TimeUnit.SECONDS));fail("Actual nested fault worker did not exit")
            }
            val result=process.inputStream.readBytes().toString(Charsets.UTF_8).trim()
            assertEquals(result,0,process.exitValue());assertEquals("ACTUAL_UNKNOWN_OWNER_AND_BYTES_HELD",result)
        }finally{
            if(process.isAlive){process.destroyForcibly();check(process.waitFor(3,TimeUnit.SECONDS))}
            Files.walk(directory).use{it.sorted(Comparator.reverseOrder()).forEach(Files::delete)}
        }
    }
    internal suspend fun opaqueFailureProbe(directory:java.nio.file.Path){
        val inner=javaClass.getResourceAsStream("/sevenz/hidden-aes.7z")!!.use{it.readBytes()}
        val bytes=zip(inner,"inner.7z");val f=ArchiveSourcesTest().Fixture(bytes,fixtureParent=directory);val service=ArchiveService(f.files,f.pool)
        val password="WrongFixtureOnly".toCharArray();var captured:ArchiveSession?=null
        try{
            val p=parent(f,bytes,service);val item=member(p)
            try{p.openNestedOwned(item,ArchiveFormat.SEVEN_Z,ArchiveConsent.EXPLICIT_STAGING,password){captured=it};fail("Wrong actual encrypted header password")}
            catch(_:ArchiveException){}
            assertNotNull(captured);assertEquals(item.location,captured!!.container)
            assertEquals(2,captured!!.sourceOrigins.size)
            assertSame(item,(captured!!.sourceOrigins.last() as ArchiveSourceOrigin.Member).member)
            assertTrue((captured as AsyncContentClose).closeAndJoin() is Outcome.Failed)
            assertEquals(1,service.inspectNativeSessions().ok().entries.single().nestedSessions)
            assertArrayEquals(bytes,Files.readAllBytes(f.input))
            assertTrue((p as AsyncContentClose).closeAndJoin() is Outcome.Failed)
            assertTrue(Files.exists(f.root.resolve("private/slot1/nested.container")))
            NativeOwnedNestedFailureProbe.retain(f,service,p,captured)
        }finally{password.fill('\u0000')} // No cleanup/reset/adoption of the intentionally held Native owner.
    }
    @Test fun retentionFailureKeepsOriginalExceptionAndActualClosedNeverEnteredOwnerWithoutPasswordMutation()=runBlocking {
        val bytes=zip(zip(byteArrayOf(3),"file"),"inner.zip");val f=ArchiveSourcesTest().Fixture(bytes);val service=ArchiveService(f.files,f.pool)
        val original=java.io.IOException("Controlled actual nested retention failure");val password="FixtureOnly".toCharArray()
        var captured:ArchiveSession?=null
        try{
            val p=parent(f,bytes,service);val item=member(p)
            try{p.openNestedOwned(item,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING,password){captured=it;throw original};fail("Original callback failure")}
            catch(error:java.io.IOException){assertTrue(generateSequence<Throwable>(error){it.cause}.take(16).any{it===original})}
            (captured as AsyncContentClose).closeAndJoin().ok()
            assertArrayEquals("FixtureOnly".toCharArray(),password);assertEquals(1,f.captures.size)
            assertEquals(0,service.inspectNativeSessions().ok().entries.single().nestedSessions)
            (p as AsyncContentClose).closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}finally{password.fill('\u0000')}
    }
    @Test fun nakedNonCancellableRetentionCannotJoinItsOriginalOpeningOrCancelCaller()=runBlocking {
        val bytes=zip(zip(byteArrayOf(3),"file"),"inner.zip");val f=ArchiveSourcesTest().Fixture(bytes);val service=ArchiveService(f.files,f.pool)
        var captured:ArchiveSession?=null;var refused=false;val caller=currentCoroutineContext()[Job]!!
        try{
            val p=parent(f,bytes,service);val item=member(p)
            try{p.openNestedOwned(item,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING,retainSession={actual->
                captured=actual;refused=runBlocking(NonCancellable){(actual as AsyncContentClose).closeAndJoin() is Outcome.Failed}
                assertTrue(caller.isActive);assertEquals(1,f.captures.size)
            });fail("Stopped original opening")}
            catch(error:ArchiveException){assertEquals(ArchiveCode.CLOSED,error.code)}
            assertTrue(refused);assertTrue(caller.isActive);(captured as AsyncContentClose).closeAndJoin().ok()
            (p as AsyncContentClose).closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
}

object NativeOwnedNestedFailureProbe {
    private var retained:List<Any?> = emptyList()
    internal fun retain(vararg actual:Any?){retained=actual.toList()}
    @JvmStatic fun main(args:Array<String>)=runBlocking{
        NativeOwnedNestedTest().opaqueFailureProbe(java.nio.file.Path.of(args.single()))
        check(retained.isNotEmpty());println("ACTUAL_UNKNOWN_OWNER_AND_BYTES_HELD")
    }
}
