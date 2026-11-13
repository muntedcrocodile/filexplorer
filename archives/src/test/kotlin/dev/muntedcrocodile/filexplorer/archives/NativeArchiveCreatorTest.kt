package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.time.Instant
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import org.tukaani.xz.XZInputStream

class NativeArchiveCreatorTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private fun decode(bytes:ByteArray,format:ArchiveFormat,password:CharArray?):ByteArray{
        if(format==ArchiveFormat.ZIP){
            if(password!=null)return net.lingala.zip4j.io.inputstream.ZipInputStream(ByteArrayInputStream(bytes),password).use{input->
                assertEquals("dir/雪.txt",input.nextEntry!!.fileName);input.readBytes()
            }
            return ZipInputStream(ByteArrayInputStream(bytes)).use{assertEquals("dir/雪.txt",it.nextEntry!!.name);it.readBytes()}
        }
        val raw=ByteArrayInputStream(bytes);val compressed=when(format){ArchiveFormat.TAR_GZ->GZIPInputStream(raw);ArchiveFormat.TAR_XZ->XZInputStream(raw);else->raw}
        return TarArchiveInputStream(compressed).use{assertEquals("dir/雪.txt",it.nextEntry!!.name);it.readBytes()}
    }
    @Test fun actualNativeZipTarGzipXzAndEncryptedZipCreationRetainExactBytesAndOriginalReceipts()=runBlocking {
        val data=ByteArray(70001){(it%233).toByte()}
        for((format,encrypted)in listOf(ArchiveFormat.ZIP to false,ArchiveFormat.ZIP to true,ArchiveFormat.TAR to false,ArchiveFormat.TAR_GZ to false,ArchiveFormat.TAR_XZ to false)){
            val f=ArchiveSourcesTest().Fixture(data);f.reportedSize=Metadata.Reported(data.size.toLong())
            val pass=if(encrypted)"FixtureOnly".toCharArray()else null
            try{
                val creator=ArchiveCreator(f.files,f.pool,ArchiveLimits(compressedBytes=1024*1024,cacheBytes=1024*1024));var captured:PrivateArchiveOutput?=null
                val request=f.request(data.size.toLong()+1)
                val output=creator.createOwned(listOf(CreationReadSource.Observed("dir/雪.txt",request)),format,"new.archive",ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,pass){captured=it}
                assertSame(captured,output);assertEquals(1,f.closeCalls);assertFalse(f.fd!!.isOpen)
                val original=output.sourceOrigins.single() as ArchiveSourceOrigin.Observed
                assertEquals(request,original.request);assertTrue(original.receipt!!.eofObserved);assertTrue(original.nonSnapshot)
                val generated=f.bytes(f.captures.single().first);assertArrayEquals(data,decode(generated,format,pass))
                assertEquals(1,creator.inspectNativeOutputs().ok().entries.size)
                assertTrue(creator.quiesceNativeOutputs() is Outcome.Failed) // Does not claim independent job settlement/dispose.
                (output as AsyncContentClose).closeAndJoin().ok();creator.quiesceNativeOutputs().ok();f.teardown()
            }catch(error:Throwable){f.teardown(false);throw error}finally{pass?.fill('\u0000')}
        }
    }
    @Test fun unknownSizeZipStreamsToActualDescriptorAndTarRefusesBeforeOutputCreate()=runBlocking {
        val data="unknown original size café".toByteArray();val f=ArchiveSourcesTest().Fixture(data)
        try{
            val creator=ArchiveCreator(f.files,f.pool,ArchiveLimits(compressedBytes=1024*1024,cacheBytes=1024*1024));val request=f.request(data.size.toLong()+1)
            try{creator.createOwned(listOf(CreationReadSource.Observed("data",request)),ArchiveFormat.TAR,"bad.tar",ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING){fail("No output before prior size")};fail("TAR size required")}
            catch(error:ArchiveException){assertEquals(ArchiveCode.UNSUPPORTED,error.code)}
            assertTrue(f.pool.inspect().ok().entries.isEmpty());assertEquals(0,f.opens)
            val output=creator.createOwned(listOf(CreationReadSource.Observed("dir/雪.txt",request)),ArchiveFormat.ZIP,"good.zip",ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING){}
            assertArrayEquals(data,decode(f.bytes(f.captures.single().first),ArchiveFormat.ZIP,null))
            (output as AsyncContentClose).closeAndJoin().ok();creator.quiesceNativeOutputs().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun changedOriginalSourceCannotDeliverAndFailedCompressorCleanupRetainsSameOutput()=runBlocking {
        val f=ArchiveSourcesTest().Fixture(byteArrayOf(1,2,3));f.reportedSize=Metadata.Reported(3L)
        try{
            f.afterRead={Files.setLastModifiedTime(f.input,java.nio.file.attribute.FileTime.from(Instant.EPOCH))}
            val creator=ArchiveCreator(f.files,f.pool,ArchiveLimits(compressedBytes=1024*1024,cacheBytes=1024*1024));var output:PrivateArchiveOutput?=null
            try{creator.createOwned(listOf(CreationReadSource.Observed("data",f.request(4))),ArchiveFormat.TAR_GZ,"changed.tgz",ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING){output=it};fail("Changed source")}
            catch(error:ArchiveException){assertEquals(ArchiveCode.SOURCE_FAILED,error.code)}
            assertEquals(1,f.closeCalls);assertFalse(f.fd!!.isOpen)
            assertNull((output!!.sourceOrigins.single() as ArchiveSourceOrigin.Observed).receipt)
            val retained=f.pool.inspect().ok().entries.single();assertEquals(ArchivePrivatePhase.ATTENTION,retained.phase)
            assertTrue(creator.quiesceNativeOutputs() is Outcome.Failed)
            assertTrue((output as AsyncContentClose).closeAndJoin() is Outcome.Failed)
            assertTrue((output as AsyncContentClose).closeAndJoin() is Outcome.Failed);assertEquals(1,f.closeCalls)
            assertArrayEquals(byteArrayOf(1,2,3),Files.readAllBytes(f.input));f.teardown(false)
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun strongSourceFactsWithMissingTokensNeverInferObservedCreation()=runBlocking {
        val f=ArchiveSourcesTest().Fixture(byteArrayOf(5))
        try{
            val creator=ArchiveCreator(f.files,f.pool,ArchiveLimits(compressedBytes=1024*1024,cacheBytes=1024*1024))
            try{creator.create(listOf(CreationSource("data",SourceObject(f.location,f.entry().evidence))),ArchiveFormat.ZIP,"no.zip",ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING);fail("No null-token interpretation")}
            catch(error:ArchiveException){assertEquals(ArchiveCode.UNSUPPORTED,error.code)}
            assertEquals(0,f.opens);assertTrue(f.pool.inspect().ok().entries.isEmpty());creator.quiesceNativeOutputs().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun actualNativeStrictInputCreatesWithoutWeakConversionAndClosesOriginalReader()=runBlocking {
        val f=ArchiveSourcesTest().Fixture(byteArrayOf());val data="actual strict creation bytes 雪".toByteArray()
        try{
            val producer=f.sourceNamespace.createArchiveOutput("input",data.size.toLong(),1024){}
            producer.write(data);val source=producer.seal().source
            val files=object:FileWorkspace by f.files{
                override suspend fun openReadStrict(request:StrictReadRequest,retain:(OwnedStrictRead)->Unit):Outcome<Unit>{
                    require(request.source==source)
                    return f.files.openReadPrivateStrict(request,producer.borrowReadAdmission(request.maxObservedBytes),retain)
                }
            }
            val creator=ArchiveCreator(files,f.pool,ArchiveLimits(compressedBytes=1024*1024,cacheBytes=1024*1024))
            val output=creator.createOwned(listOf(CreationReadSource.Strict("dir/雪.txt",StrictReadRequest(source,data.size.toLong()+1))),ArchiveFormat.ZIP,"strict.zip",ArchiveConsent.EXPLICIT_STAGING){}
            val origin=output.sourceOrigins.single() as ArchiveSourceOrigin.Strict;assertTrue(origin.receipt!!.eofObserved)
            assertEquals(source.expected,origin.receipt!!.after!!.evidence);assertEquals(0,f.opens)
            assertArrayEquals(data,decode(f.bytes(f.captures.single().first),ArchiveFormat.ZIP,null))
            (output as AsyncContentClose).closeAndJoin().ok();creator.quiesceNativeOutputs().ok();producer.dispose{}.ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun cancellationJoinsOriginalInputAndRetainsFailedFinalChunkCleanupWithoutReplay()=runBlocking {
        val f=ArchiveSourcesTest().Fixture(byteArrayOf(3,5,8));val entered=CompletableDeferred<Unit>();var output:PrivateArchiveOutput?=null
        val original=CancellationException("Original creation cancellation");var caught:Throwable?=null
        val creator=ArchiveCreator(f.files,f.pool,ArchiveLimits(compressedBytes=1024*1024,cacheBytes=1024*1024))
        try{
            f.beforeRead={entered.complete(Unit);awaitCancellation()}
            val request=f.request(4)
            val caller=launch{try{creator.createOwned(listOf(CreationReadSource.Observed("data",request)),ArchiveFormat.ZIP,"cancelled.zip",ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING){output=it}}
                catch(cancel:CancellationException){caught=cancel;throw cancel}}
            entered.await();caller.cancel(original);withTimeout(3000){caller.join()}
            assertTrue(generateSequence(caught){it.cause}.any{it===original});assertFalse(f.fd!!.isOpen);assertEquals(1,f.closeCalls)
            val first=creator.inspectNativeOutputs().ok().entries.single();assertEquals(ArchivePrivatePhase.ATTENTION,first.artifact.phase)
            assertEquals(request,(first.origins.single() as ArchiveSourceOrigin.Observed).request)
            repeat(2){assertTrue((output as AsyncContentClose).closeAndJoin() is Outcome.Failed)}
            assertEquals(first.artifact.id,creator.inspectNativeOutputs().ok().entries.single().artifact.id)
            assertEquals(1,f.closeCalls);assertArrayEquals(byteArrayOf(3,5,8),Files.readAllBytes(f.input))
        }finally{f.teardown(false)}
    }
    @Test fun emptyRegularInputHasActualEofCallAndCreatesAnExactZeroByteMember()=runBlocking {
        val f=ArchiveSourcesTest().Fixture(byteArrayOf());f.reportedSize=Metadata.Reported(0L)
        try{
            val creator=ArchiveCreator(f.files,f.pool,ArchiveLimits(compressedBytes=1024*1024,cacheBytes=1024*1024))
            val request=f.request(1)
            val output=creator.createOwned(listOf(CreationReadSource.Observed("dir/雪.txt",request)),ArchiveFormat.ZIP,"empty.zip",ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING){}
            val receipt=(output.sourceOrigins.single() as ArchiveSourceOrigin.Observed).receipt!!
            assertEquals(0L,receipt.observedBytes);assertEquals(1L,receipt.readCalls);assertTrue(receipt.eofObserved)
            assertArrayEquals(byteArrayOf(),decode(f.bytes(f.captures.single().first),ArchiveFormat.ZIP,null))
            (output as AsyncContentClose).closeAndJoin().ok();creator.quiesceNativeOutputs().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun passwordChoiceIsOwnedBeforeCallerIteratorCanMutateItsOriginalArray()=runBlocking {
        val f=ArchiveSourcesTest().Fixture(byteArrayOf(8,13));val pass="FixtureOnly".toCharArray()
        try{
            val input=CreationReadSource.Observed("dir/雪.txt",f.request(3))
            val foreign=object:AbstractList<CreationReadSource>(){
                override val size=1
                override fun get(index:Int):CreationReadSource{require(index==0);pass.fill('x');return input}
            }
            val creator=ArchiveCreator(f.files,f.pool,ArchiveLimits(compressedBytes=1024*1024,cacheBytes=1024*1024))
            val output=creator.createOwned(foreign,ArchiveFormat.ZIP,"choice.zip",ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,pass){}
            assertTrue(pass.all{it=='x'})
            val chosen="FixtureOnly".toCharArray()
            try{assertArrayEquals(byteArrayOf(8,13),decode(f.bytes(f.captures.single().first),ArchiveFormat.ZIP,chosen))}finally{chosen.fill('\u0000')}
            (output as AsyncContentClose).closeAndJoin().ok();creator.quiesceNativeOutputs().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}finally{pass.fill('\u0000')}
    }
    @Test fun strongCompatibilityEntryOwnsPasswordBeforeFreezingCallerInputs()=runBlocking {
        val f=ArchiveSourcesTest().Fixture(byteArrayOf());val data=byteArrayOf(21,34)
        val pass="FixtureOnly".toCharArray()
        try{
            val producer=f.sourceNamespace.createArchiveOutput("input",data.size.toLong(),1024){}
            producer.write(data);val source=producer.seal().source
            val files=object:FileWorkspace by f.files{
                override suspend fun openReadStrict(request:StrictReadRequest,retain:(OwnedStrictRead)->Unit):Outcome<Unit>{
                    require(request.source==source)
                    return f.files.openReadPrivateStrict(request,producer.borrowReadAdmission(request.maxObservedBytes),retain)
                }
            }
            val foreign=object:AbstractList<CreationSource>(){
                override val size=1
                override fun get(index:Int):CreationSource{require(index==0);pass.fill('x');return CreationSource("dir/雪.txt",source)}
            }
            val creator=ArchiveCreator(files,f.pool,ArchiveLimits(memberBytes=256,expandedBytes=1024,compressedBytes=1024*1024,cacheBytes=1024*1024))
            val output=creator.create(foreign,ArchiveFormat.ZIP,"strong-choice.zip",ArchiveConsent.EXPLICIT_STAGING,pass)
            assertTrue(pass.all{it=='x'})
            val chosen="FixtureOnly".toCharArray()
            try{assertArrayEquals(data,decode(f.bytes(f.captures.single().first),ArchiveFormat.ZIP,chosen))}finally{chosen.fill('\u0000')}
            (output as AsyncContentClose).closeAndJoin().ok();creator.quiesceNativeOutputs().ok();producer.dispose{}.ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}finally{pass.fill('\u0000')}
    }
}
