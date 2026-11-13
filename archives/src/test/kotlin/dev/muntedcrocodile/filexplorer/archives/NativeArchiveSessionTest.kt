package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.tukaani.xz.XZOutputStream
import org.tukaani.xz.LZMA2Options

class NativeArchiveSessionTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private fun zip(bytes:ByteArray,name:String="dir/雪.txt"):ByteArray=ByteArrayOutputStream().also{out->
        ZipOutputStream(out).use{it.putNextEntry(ZipEntry(name));it.write(bytes);it.closeEntry()}
    }.toByteArray()
    private fun tar(bytes:ByteArray,format:ArchiveFormat):ByteArray{
        val output=ByteArrayOutputStream()
        val compressed=when(format){ArchiveFormat.TAR_GZ->GZIPOutputStream(output);ArchiveFormat.TAR_XZ->XZOutputStream(output,LZMA2Options());else->output}
        TarArchiveOutputStream(compressed).use{it.putArchiveEntry(TarArchiveEntry("dir/雪.txt").apply{size=bytes.size.toLong()});it.write(bytes);it.closeArchiveEntry()}
        return output.toByteArray()
    }
    private fun encryptedZip(bytes:ByteArray):ByteArray=ByteArrayOutputStream().also{out->
        net.lingala.zip4j.io.outputstream.ZipOutputStream(out,"FixtureOnly".toCharArray()).use{zip->
            zip.putNextEntry(net.lingala.zip4j.model.ZipParameters().apply{
                fileNameInZip="dir/雪.txt";entrySize=bytes.size.toLong();isEncryptFiles=true
                encryptionMethod=net.lingala.zip4j.model.enums.EncryptionMethod.AES
                aesKeyStrength=net.lingala.zip4j.model.enums.AesKeyStrength.KEY_STRENGTH_256
            });zip.write(bytes);zip.closeEntry()
        }
    }.toByteArray()
    private suspend fun read(session:ArchiveSession):ByteArray{
        val view=session.workspace();val rows=ArrayList<DirectoryEntry>()
        view.list(Location.Archive(session.container,"dir/")){if(it is ListingEvent.Entries)rows+=it.entries}.ok()
        assertEquals(listOf("雪.txt"),rows.map{it.rawName})
        val input=view.openRead(rows.single().location,rows.single().evidence).ok()
        val out=ByteArrayOutputStream();val buffer=ByteArray(32768)
        try{while(true){val n=input.read(buffer);if(n == -1)break;out.write(buffer,0,n)}}
        finally{withContext(NonCancellable+Dispatchers.IO){input.closeContent()}}
        assertTrue(session.inspectContentOwners().ok().entries.isEmpty())
        return out.toByteArray()
    }
    @Test fun actualOwnedZipFacadeReadsPrivateNativeMemberAndDisposesExactSlots()=runBlocking {
        val data="café\r\n雪 real native archive bytes".toByteArray();val compressed=zip(data)
        val f=ArchiveSourcesTest().Fixture(compressed);var captured:ArchiveSession?=null
        try{
            val session=ArchiveService(f.files,f.pool).openObserved(f.request(compressed.size.toLong()+1),ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={captured=it})
            assertSame(captured,session);assertTrue(session is AsyncContentClose);assertEquals(f.location,session.container)
            val origin=session.sourceOrigins.single() as ArchiveSourceOrigin.Observed
            assertTrue(origin.nonSnapshot);assertEquals(compressed.size.toLong(),origin.receipt!!.observedBytes)
            assertArrayEquals(data,read(session))
            assertEquals(1,f.pool.inspect().ok().entries.size) // Member was positively disposed; source stays owned.
            (session as AsyncContentClose).closeAndJoin().ok();assertTrue(f.pool.inspect().ok().entries.isEmpty())
            for(index in 0..3)assertEquals(listOf("owner.lock"),Files.list(f.root.resolve("private/slot$index")).use{paths->paths.map{it.fileName.toString()}.sorted().toList()})
            f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun actualTarGzipAndXzUseNativeAliasesAndKeepRawNames()=runBlocking {
        val data="tar native bytes 雪\n".toByteArray()
        for(format in listOf(ArchiveFormat.TAR,ArchiveFormat.TAR_GZ,ArchiveFormat.TAR_XZ)){
            val compressed=tar(data,format);val f=ArchiveSourcesTest().Fixture(compressed)
            try{
                val session=ArchiveService(f.files,f.pool).openObserved(f.request(compressed.size.toLong()+1),format,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={})
                assertArrayEquals(data,read(session));(session as AsyncContentClose).closeAndJoin().ok();f.teardown()
            }catch(error:Throwable){f.teardown(false);throw error}
        }
    }
    @Test fun actualEncryptedSevenZNativeIndexAndMaterializationPreservePayload()=runBlocking {
        val compressed=javaClass.getResourceAsStream("/sevenz/plain-aes.7z")!!.use{it.readBytes()}
        val f=ArchiveSourcesTest().Fixture(compressed);val password="FixtureOnly".toCharArray()
        try{
            val session=ArchiveService(f.files,f.pool).openObserved(f.request(compressed.size.toLong()+1),ArchiveFormat.SEVEN_Z,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,password,retain={})
            val rows=ArrayList<ArchiveMember>();session.list{rows+=it};assertEquals(1,rows.size)
            val output=session.materialize(rows.single());assertTrue(output is AsyncContentClose)
            val actual=f.captures.single{it.first.source()==output.source()}.first
            assertEquals("archive fixture: café 雪\n",String(f.bytes(actual),Charsets.UTF_8))
            (output as AsyncContentClose).closeAndJoin().ok();(session as AsyncContentClose).closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}finally{password.fill('\u0000')}
    }
    @Test fun sessionCloseRefusesLiveCompositeAndCannotDisposeDeliveredIndependentOutput()=runBlocking {
        val compressed=zip(byteArrayOf(1,2,3));val f=ArchiveSourcesTest().Fixture(compressed)
        try{
            val session=ArchiveService(f.files,f.pool).openObserved(f.request(compressed.size.toLong()+1),ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={})
            val rows=ArrayList<ArchiveMember>();session.list{rows+=it}
            val output=session.materialize(rows.single());val before=f.pool.inspect().ok().entries.size
            assertTrue((session as AsyncContentClose).closeAndJoin() is Outcome.Failed)
            assertEquals(before,f.pool.inspect().ok().entries.size)
            (output as AsyncContentClose).closeAndJoin().ok();session.closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun cancelledOuterDeliveryKeepsActualManagerAndOriginalOriginForTypedShutdown()=runBlocking {
        val compressed=zip(byteArrayOf(3,5,8));val f=ArchiveSourcesTest().Fixture(compressed)
        val service=ArchiveService(f.files,f.pool);val finished=CompletableDeferred<Unit>();val delivery=CompletableDeferred<Unit>()
        var delivered=false;var caught:Throwable?=null;val original=CancellationException("Original discarded native session")
        try{
            val caller=launch{
                try{withContext(Dispatchers.IO){
                    service.openObserved(f.request(compressed.size.toLong()+1),ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={})
                    finished.complete(Unit);withContext(NonCancellable){delivery.await()}
                };delivered=true}catch(error:CancellationException){caught=error;throw error}
            }
            finished.await();caller.cancel(original);delivery.complete(Unit);withTimeout(3000){caller.join()}
            assertFalse(delivered);assertTrue(generateSequence(caught){it.cause}.any{it===original})
            val fact=service.inspectNativeSessions().ok().entries.single();assertEquals(ArchiveNativePhase.OPEN,fact.phase)
            assertTrue((fact.origins.single() as ArchiveSourceOrigin.Observed).receipt!!.eofObserved)
            service.closeNativeSessionsAndJoin().ok();assertTrue(service.inspectNativeSessions().ok().entries.isEmpty());f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun actualPositiveSessionRetirementReclaimsManagerCapacityAcrossSameService()=runBlocking {
        val compressed=zip(byteArrayOf(3));val f=ArchiveSourcesTest().Fixture(compressed);val service=ArchiveService(f.files,f.pool)
        try{
            repeat(8){
                val session=service.openObserved(f.request(compressed.size.toLong()+1),ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={})
                assertEquals(1,service.inspectNativeSessions().ok().entries.size)
                (session as AsyncContentClose).closeAndJoin().ok()
            }
            service.closeNativeSessionsAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun explicitNestedArchiveTransfersSameActualOwnerAndKeepsFullObservedOrigin()=runBlocking {
        val data="nested actual bytes 雪".toByteArray();val compressed=zip(zip(data),"dir/inner.zip")
        val f=ArchiveSourcesTest().Fixture(compressed);val service=ArchiveService(f.files,f.pool)
        try{
            val parent=service.openObserved(f.request(compressed.size.toLong()+1),ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={})
            val rows=ArrayList<ArchiveMember>();parent.list{rows+=it};assertEquals(1,f.opens)
            val child=parent.openNested(rows.single(),ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING)
            assertEquals(rows.single().location,child.container);assertArrayEquals(data,read(child));assertEquals(1,f.opens)
            assertEquals(2,child.sourceOrigins.size);assertTrue(child.sourceOrigins.first() is ArchiveSourceOrigin.Observed)
            val origin=child.sourceOrigins.last() as ArchiveSourceOrigin.Member
            assertSame(rows.single(),origin.member);assertNotNull(origin.privateSource.expected.objectToken);assertEquals(64,origin.sha256.length)
            assertEquals(listOf(f.location,rows.single().location),child.acquisitionChain.map{it.location})
            assertTrue((child.workspace().parent(Location.Archive(child.container,"" )).ok() as ParentNavigation.Boundary).kind==BoundaryKind.ARCHIVE_ROOT)
            (child as AsyncContentClose).closeAndJoin().ok();(parent as AsyncContentClose).closeAndJoin().ok()
            service.closeNativeSessionsAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun actualEncryptedZipUsesValidatedLocalHeaderSameNativeAliasAndAuthentication()=runBlocking {
        val data=ByteArray(70001){(it%239).toByte()};val compressed=encryptedZip(data)
        val f=ArchiveSourcesTest().Fixture(compressed);val password="FixtureOnly".toCharArray()
        try{
            val service=ArchiveService(f.files,f.pool)
            val session=service.openObserved(f.request(compressed.size.toLong()+1),ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,password,retain={})
            assertArrayEquals(data,read(session));(session as AsyncContentClose).closeAndJoin().ok();service.closeNativeSessionsAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}finally{password.fill('\u0000')}
    }
    @Test fun encryptedZipWrongPasswordAndInsufficientKdfBudgetCannotDeliverOutput()=runBlocking {
        val encoded=encryptedZip("genuine encrypted payload".toByteArray())
        for(lowBudget in listOf(false,true)){
            val f=ArchiveSourcesTest().Fixture(encoded);val pass=(if(lowBudget)"FixtureOnly"else"wrong").toCharArray()
            try{
                val service=ArchiveService(f.files,f.pool,if(lowBudget)ArchiveLimits(kdfByteRounds=1)else ArchiveLimits())
                val session=service.openObserved(f.request(encoded.size.toLong()+1),ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,pass,retain={})
                val members=ArrayList<ArchiveMember>();session.list{members+=it}
                try{session.materialize(members.single());fail("No unauthenticated/unbudgeted output")}
                catch(error:ArchiveException){assertEquals(if(lowBudget)ArchiveCode.LIMIT else ArchiveCode.CORRUPT_OR_PASSWORD,error.code)}
                assertEquals(1,f.pool.inspect().ok().entries.size)
                (session as AsyncContentClose).closeAndJoin().ok();service.closeNativeSessionsAndJoin().ok();f.teardown()
            }catch(error:Throwable){f.teardown(false);throw error}finally{pass.fill('\u0000')}
        }
    }
    @Test fun encryptedZipTamperedPayloadAndMismatchedLocalNameFailBeforeAnyCompletedOutput()=runBlocking {
        val original=encryptedZip(ByteArray(70001){(it%197).toByte()})
        for(nameMismatch in listOf(false,true)){
            val bytes=original.copyOf();val header=java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val name=header.getShort(26).toInt() and 65535;val extra=header.getShort(28).toInt() and 65535
            val changed=if(nameMismatch)30 else 30+name+extra+16+2+4 // actual AES salt16/verifier2, then ciphertext.
            bytes[changed]=(bytes[changed].toInt() xor 1).toByte()
            val f=ArchiveSourcesTest().Fixture(bytes);val pass="FixtureOnly".toCharArray()
            try{
                val service=ArchiveService(f.files,f.pool,if(nameMismatch)ArchiveLimits(kdfByteRounds=1)else ArchiveLimits())
                val session=service.openObserved(f.request(bytes.size.toLong()+1),ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,pass,retain={})
                val members=ArrayList<ArchiveMember>();session.list{members+=it}
                try{session.materialize(members.single());fail("No completed tampered bytes")}
                catch(error:ArchiveException){assertEquals(if(nameMismatch)ArchiveCode.UNSAFE else ArchiveCode.CORRUPT_OR_PASSWORD,error.code)}
                assertEquals(1,f.pool.inspect().ok().entries.size)
                (session as AsyncContentClose).closeAndJoin().ok();service.closeNativeSessionsAndJoin().ok();f.teardown()
            }catch(error:Throwable){f.teardown(false);throw error}finally{pass.fill('\u0000')}
        }
    }
}
