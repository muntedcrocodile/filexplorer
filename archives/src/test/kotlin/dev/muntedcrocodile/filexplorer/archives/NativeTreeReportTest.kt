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
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants

/** Actual Native/codec preparation facts. Catalog identity below models only the
 * private physical disposition sink, not a durable Engine/journal acknowledgement. */
class NativeTreeReportTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private fun zip()=ByteArrayOutputStream().also{out->ZipOutputStream(out).use{z->
        val bytes=byteArrayOf(3,5,8)
        z.putNextEntry(ZipEntry("implicit/file").apply{method=ZipEntry.STORED;size=3;compressedSize=3;crc=CRC32().also{it.update(bytes)}.value})
        z.write(bytes);z.closeEntry()
    }}.toByteArray()
    private suspend fun open(f:ArchiveSourcesTest.Fixture,bytes:ByteArray,format:ArchiveFormat=ArchiveFormat.ZIP)=
        ArchiveService(f.files,f.pool).openObserved(f.request(bytes.size.toLong()+1),format,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={})
    private suspend fun all(session:ArchiveSession)=session.selectForExtraction(listOf(Location.Archive(session.container,"")))
    private fun <T> immutable(values:List<T>){try{(values as MutableList).clear();fail("Frozen report facts")}catch(_:UnsupportedOperationException){}}
    @Test fun validatedReportIsPureFrozenOriginalIntentAndSurvivesActualPhysicalDisposition()=runBlocking {
        val bytes=zip();val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true,includeTreeCatalog=true)
        var producer:PrivateArchiveTreeProducer?=null;var manifest:PrivateArchiveTreeManifest?=null;var callbackReport:ArchiveNativeTreeReport?=null
        val trees=f.nativeTrees({},onManifestCaptured={stage,p,m,target->
            producer=p;manifest=m;callbackReport=stage.extractionReport().ok()
            assertEquals(target.map{it.nativeIndex},callbackReport!!.targetMetadata.map{it.nativeIndex})
            assertEquals(3L,callbackReport!!.regularBytes)
        })
        try{
            val session=open(f,bytes);val options=ExtractionOptions()
            val stage=session.stageNativeTree(all(session),"tree",options,trees){actual->
                assertEquals(FailureCode.CONFLICT,(actual.extractionReport() as Outcome.Failed).failure.code)
                assertFalse(Files.exists(f.root.resolve("private/tree-slot/tree")))
            }
            val report=stage.extractionReport().ok();assertSame(callbackReport,report)
            assertEquals("tree",report.rootName);assertEquals(options,report.options);assertNotSame(options,report.options)
            assertEquals(session.sourceOrigins,report.sourceOrigins);assertTrue(report.sourceOrigins.single() is ArchiveSourceOrigin.Observed)
            assertEquals(3,report.targetMetadata.size);assertEquals(0,report.skipped.size)
            val root=report.targetMetadata.single{it.archiveLocation==null};assertTrue(root.syntheticDirectory)
            val file=report.targetMetadata.single{it.archiveLocation?.memberPath=="implicit/file"}
            assertFalse(file.syntheticDirectory);assertTrue(file.archiveMetadata.mode is Metadata.Unknown)
            assertTrue(file.archiveMetadata.modified is Metadata.Synthetic)
            assertEquals(file.knownSourceLosses.toSet(),report.knownSourceLosses.toSet())
            assertTrue(report.knownSourceLosses.any{it.reason==ExtractionLossReason.NOT_REPORTED})
            assertTrue(report.knownSourceLosses.any{it.reason==ExtractionLossReason.SYNTHETIC_TIME})
            assertEquals(0x180,(Files.getAttribute(f.root.resolve("private/tree-slot/tree/implicit/file"),"unix:mode") as Number).toInt() and 0xfff)
            immutable(report.targetMetadata);immutable(report.skipped);immutable(report.knownSourceLosses);immutable(report.sourceOrigins);immutable(file.knownSourceLosses)
            val native=f.treeCatalog!!;val identity=f.treeCatalogIdentity
            native.freezeForDisposition(identity,producer!!,manifest!!).ok()
            var disposition:ManagedTreeDisposition?=null
            native.disposeTree(identity,producer!!,manifest!!,Any()){disposition=it}.ok()
            stage.acknowledgeDisposition(disposition!!).ok()
            assertNull(trees.inspect().entry);assertFalse(Files.exists(f.root.resolve("private/tree-slot/tree")))
            assertSame(report,stage.extractionReport().ok());assertEquals(options,report.options)
            assertArrayEquals(bytes,Files.readAllBytes(f.input));assertFalse((stage as Any) is PreparedArchiveOutput)
        }finally{trees.closeAndJoin();f.teardown(false)}
    }
    @Test fun reportExistsInsideFailingCallbackAndCannotBecomePublishedSuccess()=runBlocking {
        val bytes=zip();val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true)
        val original=IOException("Controlled report delivery failure");var captured:ArchivePrivateTreeStage?=null;var report:ArchiveNativeTreeReport?=null
        val trees=f.nativeTrees({},onManifestCaptured={stage,_,_,_->
            captured=stage;report=stage.extractionReport().ok();throw original
        })
        try{
            val session=open(f,bytes)
            try{session.stageNativeTree(all(session),"tree",ExtractionOptions(),trees){};fail("Original callback failure")}
            catch(error:IOException){assertTrue(generateSequence<Throwable>(error){it.cause}.take(16).any{it===original})}
            assertEquals(ArchiveTreePhase.ATTENTION,trees.inspect().entry!!.phase)
            assertSame(report,captured!!.extractionReport().ok())
            assertArrayEquals(byteArrayOf(3,5,8),Files.readAllBytes(f.root.resolve("private/tree-slot/tree/implicit/file")))
            assertTrue(trees.closeAndJoin() is Outcome.Failed)
        }finally{trees.closeAndJoin();f.teardown(false)}
    }
    internal fun corruptPartialHasNoValidatedReportDespiteActualRetainedBytes()=runBlocking {
        val bytes=zip();val header=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val offset=30+(header.getShort(26).toInt() and 65535)+(header.getShort(28).toInt() and 65535)
        bytes[offset]=(bytes[offset].toInt() xor 1).toByte()
        val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true);val trees=f.nativeTrees({})
        var captured:ArchivePrivateTreeStage?=null
        try{
            val session=open(f,bytes)
            try{session.stageNativeTree(all(session),"tree",ExtractionOptions(),trees){captured=it};fail("Actual CRC failure")}
            catch(error:ArchiveException){assertEquals(ArchiveCode.CORRUPT_OR_PASSWORD,error.code)}
            assertEquals(ArchiveTreePhase.ATTENTION,trees.inspect().entry!!.phase)
            assertEquals(FailureCode.CONFLICT,(captured!!.extractionReport() as Outcome.Failed).failure.code)
            assertArrayEquals(bytes.copyOfRange(offset,offset+3),Files.readAllBytes(f.root.resolve("private/tree-slot/tree/implicit/file")))
        }finally{trees.closeAndJoin();f.teardown(false)}
    }
    @Test fun skippedLinkAndExplicitMetadataChoiceRemainExactWithoutFabricatingCacheAttributes()=runBlocking {
        val bytes=ByteArrayOutputStream().also{out->TarArchiveOutputStream(out).use{tar->
            tar.putArchiveEntry(TarArchiveEntry("file").apply{mode=0;size=1});tar.write(byteArrayOf(21));tar.closeArchiveEntry()
            tar.putArchiveEntry(TarArchiveEntry("link",TarConstants.LF_SYMLINK).apply{linkName="outside"});tar.closeArchiveEntry()
        }}.toByteArray()
        val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true);val trees=f.nativeTrees({})
        try{
            val session=open(f,bytes,ArchiveFormat.TAR)
            val options=ExtractionOptions(UnsupportedExtractionPolicy.REPORT_AND_SKIP,ExtractionMetadataPolicy.REQUIRE_EXACT,false,false)
            val stage=session.stageNativeTree(all(session),"tree",options,trees){}
            val report=stage.extractionReport().ok()
            assertEquals(options,report.options);assertTrue(report.knownSourceLosses.isEmpty())
            assertEquals("link",report.skipped.single().location.memberPath)
            assertEquals(ExtractionSkipReason.UNSUPPORTED_MEMBER,report.skipped.single().reason)
            assertEquals(Metadata.Reported(PosixMode(0)),report.targetMetadata.single{it.archiveLocation?.memberPath=="file"}.archiveMetadata.mode)
            assertFalse(Files.exists(f.root.resolve("private/tree-slot/tree/link")))
            assertEquals(0x180,(Files.getAttribute(f.root.resolve("private/tree-slot/tree/file"),"unix:mode") as Number).toInt() and 0xfff)
        }finally{trees.closeAndJoin();f.teardown(false)}
    }
}

class NativeTreeReportHeldCase1Test { @Test fun corruptPartialHasNoValidatedReportDespiteActualRetainedBytes(){NativeTreeReportTest().corruptPartialHasNoValidatedReportDespiteActualRetainedBytes()} }
