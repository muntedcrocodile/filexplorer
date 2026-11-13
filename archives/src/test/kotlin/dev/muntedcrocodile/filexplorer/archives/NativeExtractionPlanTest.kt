package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream

/** Real archive index/private native input; preparation creates no output tree. */
class NativeExtractionPlanTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private fun zip(entries:List<Pair<String,ByteArray>>)=ByteArrayOutputStream().also{output->
        ZipOutputStream(output).use{zip->for((name,bytes)in entries){
            val entry=ZipEntry(name)
            if(name.endsWith('/')){entry.method=ZipEntry.STORED;entry.size=0;entry.compressedSize=0;entry.crc=0}
            zip.putNextEntry(entry);zip.write(bytes);zip.closeEntry()
        }}
    }.toByteArray()
    private suspend fun open(f:ArchiveSourcesTest.Fixture,compressed:ByteArray)=ArchiveService(f.files,f.pool)
        .openObserved(f.request(compressed.size.toLong()+1),ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={}) as NativeArchiveSession
    private suspend fun selection(session:ArchiveSession)=session.selectForExtraction(listOf(Location.Archive(session.container,"")))
    @Test fun realNamesAncestorsAndExactMemberHandlesFreezeBeforeAnyTreeCreation()=runBlocking {
        val compressed=zip(listOf("deep/雪.txt" to byteArrayOf(1,2),".hidden" to byteArrayOf(3)))
        val f=ArchiveSourcesTest().Fixture(compressed)
        try{
            val session=open(f,compressed);val selected=selection(session)
            val plan=session.prepareNativeExtraction(selected,"chosen 雪",ExtractionOptions())
            assertEquals("chosen 雪",plan.rootName);assertEquals(3,plan.memberCount);assertEquals(3L,plan.regularBytes)
            assertEquals(listOf(listOf("deep")),plan.directories.map{it.parts})
            assertEquals(setOf(listOf("deep","雪.txt"),listOf(".hidden")),plan.files.map{it.parts}.toSet())
            assertTrue(plan.files.all{node->selected.nodes.any{it.member===node.member}})
            assertEquals(3,plan.depthIncludingRoot);assertTrue(plan.knownMetadataLosses.isNotEmpty())
            assertEquals(28L,plan.componentNameBytes);assertEquals(33L,plan.encodedPathBytes)
            try{(plan.files as MutableList).clear();fail("Owned plan list") }catch(_:UnsupportedOperationException){}
            try{(plan.directories.single().parts as MutableList).clear();fail("Owned raw components") }catch(_:UnsupportedOperationException){}
            assertEquals(1,f.pool.inspect().ok().entries.size);assertEquals(1,f.opens)
            session.closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun exactMetadataAndUnrepresentableNativeNamesRefuseBeforeTreeEffects()=runBlocking {
        for(longName in listOf(false,true)){
            val compressed=zip(listOf((if(longName)"雪".repeat(86)else"file") to byteArrayOf(7)))
            val f=ArchiveSourcesTest().Fixture(compressed)
            try{
                val session=open(f,compressed)
                try{session.prepareNativeExtraction(selection(session),"tree",ExtractionOptions(metadata=if(longName)ExtractionMetadataPolicy.REPORT_LOSSES else ExtractionMetadataPolicy.REQUIRE_EXACT));fail("Cannot silently normalize or drop metadata")}
                catch(error:ArchiveException){assertEquals(ArchiveCode.UNSUPPORTED,error.code)}
                assertEquals(1,f.pool.inspect().ok().entries.size);session.closeAndJoin().ok();f.teardown()
            }catch(error:Throwable){f.teardown(false);throw error}
        }
    }
    @Test fun symlinkMemberNeedsExplicitSkipAndNeverBecomesAFileOrDirectoryToken()=runBlocking {
        val compressed=ByteArrayOutputStream().also{output->ZipArchiveOutputStream(output).use{zip->
            val link=ZipArchiveEntry("dir/link").apply{unixMode=0xa1ff;size=13}
            zip.putArchiveEntry(link);zip.write("../../outside".toByteArray());zip.closeArchiveEntry()
            val regular=ZipArchiveEntry("dir/real").apply{unixMode=0x81a4;size=2}
            zip.putArchiveEntry(regular);zip.write(byteArrayOf(5,8));zip.closeArchiveEntry()
        }}.toByteArray()
        val f=ArchiveSourcesTest().Fixture(compressed)
        try{
            val session=open(f,compressed);val selected=selection(session)
            try{session.prepareNativeExtraction(selected,"tree",ExtractionOptions());fail("Explicit skip required")}
            catch(error:ArchiveException){assertEquals(ArchiveCode.UNSUPPORTED,error.code)}
            val plan=session.prepareNativeExtraction(selected,"tree",ExtractionOptions(unsupported=UnsupportedExtractionPolicy.REPORT_AND_SKIP))
            assertEquals(listOf("dir/link"),plan.skipped.map{it.location.memberPath})
            assertEquals(listOf("dir/real"),plan.files.map{it.location.memberPath});assertEquals(2L,plan.regularBytes)
            assertEquals(1,plan.directories.size);assertEquals(1,f.pool.inspect().ok().entries.size)
            session.closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun selectionFromAnotherActualSessionIsRefusedEvenWithIdenticalContainerAndBytes()=runBlocking {
        val compressed=zip(listOf("file" to byteArrayOf(13)));val f=ArchiveSourcesTest().Fixture(compressed)
        try{
            val first=open(f,compressed);val second=open(f,compressed)
            assertEquals(first.container,second.container)
            try{second.prepareNativeExtraction(selection(first),"tree",ExtractionOptions());fail("Exact original issuer required")}
            catch(error:ArchiveException){assertEquals(ArchiveCode.INVALID,error.code)}
            assertEquals(2,f.pool.inspect().ok().entries.size);first.closeAndJoin().ok();second.closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun tenThousandActualDirectoryMembersFitOneBoundedPlanWithoutCreatingTreeNodes()=runBlocking {
        val compressed=zip((0 until 10_000).map{"d$it/" to byteArrayOf()});val f=ArchiveSourcesTest().Fixture(compressed)
        try{
            val session=open(f,compressed);val plan=session.prepareNativeExtraction(selection(session),"tree",ExtractionOptions())
            assertEquals(10_000,plan.memberCount);assertEquals(10_000,plan.directories.size);assertTrue(plan.files.isEmpty())
            assertEquals(0L,plan.regularBytes);assertEquals(2,plan.depthIncludingRoot);assertTrue(plan.encodedPathBytes<4L*1024*1024)
            assertEquals(10_000,plan.directories.map{it.location}.toSet().size)
            assertEquals(1,f.pool.inspect().ok().entries.size);assertEquals(1,f.opens)
            session.closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun actualEmptyArchiveHasAnExplicitRootOnlyPlanRatherThanAnInventedMember()=runBlocking {
        val compressed=zip(emptyList());val f=ArchiveSourcesTest().Fixture(compressed)
        try{
            val session=open(f,compressed);val plan=session.prepareNativeExtraction(selection(session),"empty tree",ExtractionOptions())
            assertEquals("empty tree",plan.rootName);assertEquals(0,plan.memberCount);assertEquals(1,plan.depthIncludingRoot)
            assertTrue(plan.directories.isEmpty());assertTrue(plan.files.isEmpty());assertTrue(plan.skipped.isEmpty())
            assertEquals(0L,plan.regularBytes);assertEquals(1,f.pool.inspect().ok().entries.size)
            session.closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
}
