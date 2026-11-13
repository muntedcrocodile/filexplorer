package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Public preparation dispatch against actual native and legacy private owners. */
class ArchiveTreeDispatchTest {
    private fun zip()=ByteArrayOutputStream().also{out->ZipOutputStream(out).use{z->
        z.putNextEntry(ZipEntry("file"));z.write(byteArrayOf(3,5,8));z.closeEntry()
    }}.toByteArray()
    private suspend fun all(s:ArchiveSession)=s.selectForExtraction(listOf(Location.Archive(s.container,"")))
    @Test fun originalNativeSessionDispatchesThroughPublicBaseWithoutSubmittingOrChangingOrigin()=runBlocking {
        val bytes=zip();val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true)
        val trees=ArchivePrivateTrees.open(f.treeNamespace!!,f.pool,{})
        try{
            val request=f.request(bytes.size.toLong()+1)
            val session:ArchiveSession=ArchiveService(f.files,f.pool).openObserved(request,ArchiveFormat.ZIP,
                ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={})
            var captured:ArchivePrivateTreeStage?=null
            val stage=session.stageNativeTree(all(session),"tree",ExtractionOptions(),trees){captured=it}
            assertSame(captured,stage);assertEquals(ArchiveTreePhase.AWAITING_ADMISSION,trees.inspect().entry!!.phase)
            assertEquals(request,(stage.sourceOrigins.single() as ArchiveSourceOrigin.Observed).request)
            assertTrue((stage.sourceOrigins.single() as ArchiveSourceOrigin.Observed).nonSnapshot)
            assertFalse((stage as Any) is PreparedArchiveOutput)
            assertArrayEquals(byteArrayOf(3,5,8),Files.readAllBytes(f.root.resolve("private/tree-slot/tree/file")))
            assertTrue(trees.closeAndJoin() is Outcome.Failed)
        }finally{trees.closeAndJoin();f.teardown(false)}
    }
    @Test fun anotherActualPoolCannotSpendItsSeparateBudgetOrAcquireTreeFromThisSession()=runBlocking {
        val bytes=zip();val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true)
        val another=ArchivePrivateContents.open(f.namespaces,{})
        val trees=ArchivePrivateTrees.open(f.treeNamespace!!,another,{})
        try{
            val session:ArchiveSession=ArchiveService(f.files,f.pool).openObserved(f.request(bytes.size.toLong()+1),ArchiveFormat.ZIP,
                ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,retain={})
            var retained=false
            try{session.stageNativeTree(all(session),"tree",ExtractionOptions(),trees){retained=true};fail("Exact original pool required")}
            catch(e:ArchiveException){assertEquals(ArchiveCode.INVALID,e.code)}
            assertFalse(retained);assertNull(trees.inspect().entry)
            assertFalse(Files.exists(f.root.resolve("private/tree-slot/tree")))
            assertTrue((session as AsyncContentClose).closeAndJoin() is Outcome.Success)
            assertTrue(trees.closeAndJoin() is Outcome.Success);assertTrue(another.closeAndJoin() is Outcome.Success)
            f.teardown()
        }catch(e:Throwable){trees.closeAndJoin();another.closeAndJoin();f.teardown(false);throw e}
    }
    @Test fun legacySessionDefaultRefusesBeforeStageCallbackOrNativeEffects()=runBlocking {
        val bytes=zip();val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true)
        val trees=ArchivePrivateTrees.open(f.treeNamespace!!,f.pool,{})
        try{
            val disk=DiskWorkspace();val source=disk.source(f.input)
            val cache=Files.createDirectory(f.root.resolve("legacy-cache"),
                java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")))
            ArchiveService(disk,cache).open(source.location,source.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING).use{session->
                var retained=false
                try{session.stageNativeTree(all(session),"tree",ExtractionOptions(),trees){retained=true};fail("No legacy fallback")}
                catch(e:ArchiveException){assertEquals(ArchiveCode.UNSUPPORTED,e.code)}
                assertFalse(retained);assertNull(trees.inspect().entry)
                assertFalse(Files.exists(f.root.resolve("private/tree-slot/tree")))
            }
            assertEquals(0L,Files.list(cache).use{it.count()});assertTrue(trees.closeAndJoin() is Outcome.Success)
            f.teardown()
        }catch(e:Throwable){trees.closeAndJoin();f.teardown(false);throw e}
    }
}
