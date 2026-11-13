package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.file.*
import java.nio.file.attribute.PosixFilePermissions
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArchiveCompositeFailureTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    @Test fun actualMemberInputCloseFailureMustNotDeleteMaterializedCacheBytes()=runBlocking {
        val root=Files.createTempDirectory("archive-member-close-")
        val cache=Files.createDirectory(root.resolve("cache"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        val bytes="retained actual member bytes".toByteArray();val archive=root.resolve("source.zip")
        ZipOutputStream(Files.newOutputStream(archive)).use{it.putNextEntry(ZipEntry("member"));it.write(bytes);it.closeEntry()}
        val disk=DiskWorkspace();var actual:ContentReader?=null;var closes=0
        val workspace=object:FileWorkspace by disk{
            override suspend fun openRead(location:Location,expected:ObjectEvidence?,offsetBytes:Long):Outcome<ContentReader>{
                val opened=disk.openRead(location,expected,offsetBytes)
                if(location !is Location.Local||!location.navigationPath.value.endsWith("/member")||opened is Outcome.Failed)return opened
                val input=(opened as Outcome.Success).value;actual=input
                return Outcome.Success(object:ContentReader,AsyncContentClose{
                    override suspend fun read(buffer:ByteArray,offset:Int,length:Int)=input.read(buffer,offset,length)
                    override fun abort(){(input as? AsyncContentClose)?.abort()}
                    override fun close(){closes++;input.close();throw IOException("Controlled after actual close failure")}
                    override suspend fun closeAndJoin():Outcome<Unit>{
                        closes++
                        if(input is AsyncContentClose)input.closeAndJoin()else input.close()
                        return Outcome.Failed(Failure(FailureCode.IO,"Controlled after actual close failure"))
                    }
                })
            }
        }
        try{
            val source=disk.source(archive)
            val session=ArchiveService(workspace,cache).open(source.location,source.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING)
            val before=Files.list(cache).use{it.toList().toSet()}
            val view=session.workspace();val entries=ArrayList<DirectoryEntry>()
            view.list(view.root){if(it is ListingEvent.Entries)entries.addAll(it.entries)}.ok()
            val entry=entries.single();val reader=view.openRead(entry.location,entry.evidence).ok()
            val outputDirectory=Files.list(cache).use{it.toList().toSet()-before}.single()
            val output=Files.list(outputDirectory).use{it.toList().single()}
            val read=ByteArray(bytes.size);assertEquals(bytes.size,reader.read(read));assertArrayEquals(bytes,read)
            if(reader is AsyncContentClose)assertTrue(reader.closeAndJoin() is Outcome.Failed)
            else try{reader.close();fail("Controlled close must fail")}catch(_:ArchiveException){}
            assertTrue("A failed actual input close must retain the output namespace",Files.exists(output))
            assertArrayEquals(bytes,Files.readAllBytes(output));assertEquals(1,closes)
            val retained=session.inspectContentOwners().ok().entries.single()
            assertEquals(ArchiveContentPhase.ATTENTION,retained.phase);assertTrue(retained.inputCaptured);assertTrue(retained.outputCaptured)
            try{session.close();fail("Pending failed reader must prevent session deletion")}catch(e:ArchiveException){assertEquals(ArchiveCode.UNSUPPORTED,e.code)}
            assertTrue(reader is AsyncContentClose);assertTrue((reader as AsyncContentClose).closeAndJoin() is Outcome.Failed)
            assertEquals(1,closes);assertEquals(retained.id,session.inspectContentOwners().ok().entries.single().id)
            assertTrue(Files.exists(output));assertTrue(before.all(Files::exists))
        }finally{
            actual?.let{if(it is AsyncContentClose)it.closeAndJoin()else it.close()}
            Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}
        }
    }
}
