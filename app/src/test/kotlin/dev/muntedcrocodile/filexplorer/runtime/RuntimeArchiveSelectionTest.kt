package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.MutationGuarantee
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.*
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.SecretKey

class RuntimeArchiveSelectionTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture failure: ${failure.code}")}
    private suspend fun fixture(fault:(String)->Unit={},expectHeld:Boolean=false,block:suspend(ApplicationRuntime,Path,DiskBackend)->Unit){
        val root=Files.createTempDirectory("runtime-archive-selection-");val disk=DiskBackend()
        val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No implicit crypto");override fun existing(id:String):SecretKey=error("No implicit crypto")}
        val owner=ApplicationRuntimeOwner(RuntimeAssembly({root.resolve("private")},{listOf(disk)},{FileJobJournal(it.resolve("actual-journal"))},keys,admissionFault=fault))
        try{withTimeout(15_000){block(owner.open().ok(),root,disk)}}finally{
            val retired=owner.shutdown()
            if(retired is Outcome.Failed){retainedOwners+=owner;assertTrue("Unexpected retained archive fixture owner",expectHeld)}
            else{assertFalse("Held archive owner must not claim shutdown success",expectHeld);Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
        }
    }
    companion object{private val retainedOwners=mutableListOf<ApplicationRuntimeOwner>()}
    private fun zip(root:Path,symlink:Boolean=false):Path {
        val file=root.resolve("input.zip")
        ZipOutputStream(Files.newOutputStream(file)).use{out->for(name in if(symlink)listOf("link")else listOf("dir/.café 雪","dir/sub/%2F","other")){out.putNextEntry(ZipEntry(name));out.write("real member bytes".toByteArray());out.closeEntry()}}
        if(symlink){val bytes=Files.readAllBytes(file);val at=(0..bytes.size-46).first{bytes[it]==0x50.toByte()&&bytes[it+1]==0x4b.toByte()&&bytes[it+2]==1.toByte()&&bytes[it+3]==2.toByte()};bytes[at+5]=3;ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(at+38,0xa1ff shl 16);Files.write(file,bytes)}
        return file
    }
    @Test fun wrapperFreezesBoundedExactSelectionAndRefusesForeignSessionBeforeStaging()=runBlocking{fixture{runtime,root,disk->
        val input=zip(root);val location=disk.location(input);val observed=disk.inspect(location).ok()
        val session=runtime.withServices{archives.open(location,observed.evidence,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING)}
        val other=runtime.withServices{archives.open(location,observed.evidence,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING)}
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val archives=runtime.withServices{archives} // controlled test of wrapper entry before its own dispatch
        val holder=launch{archives.withSession(session){entered.complete(Unit);release.await()}};entered.await()
        val caller=mutableListOf(Location.Archive(location,"dir/sub/"))
        val pending=async(start=CoroutineStart.UNDISPATCHED){archives.selectForExtraction(session,caller)}
        caller.clear();caller+=Location.Archive(location,"dir/");release.complete(Unit);holder.join()
        val chosen=pending.await();assertEquals(listOf(Location.Archive(location,"dir/sub/")),chosen.locations)
        try{archives.extract(other,chosen,"foreign",consent=ArchiveConsent.EXPLICIT_STAGING);fail("Foreign selection accepted")}catch(e:ArchiveException){assertEquals(ArchiveCode.INVALID,e.code)}
        try{archives.selectForExtraction(session,listOf(Location.Archive(location,"dir/sub")));fail("Display alias accepted")}catch(e:ArchiveException){assertEquals(ArchiveCode.INVALID,e.code)}
        assertEquals(2,archives.ownedResources().size);assertTrue(archives.cleanupAttention().isEmpty())
        assertEquals(FailureCode.NOT_FOUND,(archives.retryCleanup(ArchiveCleanupId("not-owned")) as Outcome.Failed).failure.code)
        archives.closeSession(session)
        try{archives.extract(session,chosen,"closed",consent=ArchiveConsent.EXPLICIT_STAGING);fail("Closed session accepted")}catch(_:RuntimeUnavailable){}
        archives.closeSession(other);assertTrue(archives.ownedResources().isEmpty())
    }}
    @Test fun defaultUnsupportedExtractionReportsRealMemberAndRefusesWithoutCreatingOutput()=runBlocking{fixture{runtime,root,disk->
        val input=zip(root,true);val location=disk.location(input);val observed=disk.inspect(location).ok()
        runtime.withServices{
            val session=archives.open(location,observed.evidence,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING)
            assertFalse(archives.members(session).single().supported)
            val selection=archives.selectForExtraction(session,listOf(Location.Archive(location,"link")))
            try{archives.extract(session,selection,"refused",consent=ArchiveConsent.EXPLICIT_STAGING);fail("Default extraction silently skipped link")}catch(e:ArchiveException){assertEquals(ArchiveCode.UNSUPPORTED,e.code)}
            assertEquals(1,archives.ownedResources().size);assertTrue(archives.cleanupAttention().isEmpty());assertTrue(files.jobs().ok().isEmpty())
            archives.closeSession(session);assertTrue(archives.ownedResources().isEmpty())
        }
        assertFalse(Files.walk(root.resolve("private/archives")).use{paths->paths.anyMatch{it.fileName.toString().startsWith("archive-")}})
    }}
    @Test fun heldOutputCannotBypassReconciliationThroughLowerCleanupRouteAndReportTypeIsExplicit()=runBlocking{fixture(expectHeld=true){runtime,root,disk->
        val source=Files.writeString(root.resolve("source"),"real source bytes");val entry=disk.inspect(disk.location(source)).ok()
        val destination=Files.createDirectory(root.resolve("destination"));val parent=disk.inspect(disk.location(destination)).ok()
        runtime.withServices{
            val output=archives.create(listOf(CreationSource("file",SourceObject(entry.location,entry.evidence))),ArchiveFormat.ZIP,"out.zip",ArchiveConsent.EXPLICIT_STAGING)
            try{archives.extractionReport(output);fail("File output fabricated extraction report")}catch(e:ArchiveException){assertEquals(ArchiveCode.UNSUPPORTED,e.code)}
            val job=archives.submitCopy(output,parent.location,DirectoryBinding(DirectoryIdentity(parent.location,parent.evidence.objectToken!!))).ok()
            assertEquals(MutationGuarantee.CONDITIONAL,submittedPolicy(job).ok().mutationGuarantee)
            assertTrue(archives.releaseUnsubmitted(output) is Outcome.Failed)
            assertEquals(FailureCode.AMBIGUOUS_OUTCOME,(archives.retryCleanup(ArchiveCleanupId("unassociated-actual-owner-not-proven")) as Outcome.Failed).failure.code)
            assertTrue(archives.ownedResources().single{it.id==output}.submissionHeld);assertTrue(archives.cleanupAttention().isEmpty())
            assertTrue(archives.releaseCompleted(output) is Outcome.Failed)
        }
    }}
    @Test fun poisonedAdmissionKeepsStatusReadableAndBlocksEveryLowerCleanupRoute()=runBlocking{
        var armed=false
        fixture(fault={if(armed&&it=="before-rename")throw java.io.IOException("Owned admission fault")},expectHeld=true){runtime,root,disk->
            val input=Files.writeString(root.resolve("source"),"unchanged actual bytes");val source=disk.inspect(disk.location(input)).ok()
            val destination=Files.createDirectory(root.resolve("destination"));val parent=disk.inspect(disk.location(destination)).ok()
            runtime.withServices{
                val output=archives.create(listOf(CreationSource("file",SourceObject(source.location,source.evidence))),ArchiveFormat.ZIP,"retained.zip",ArchiveConsent.EXPLICIT_STAGING)
                armed=true
                assertTrue(runCatching{archives.submitCopy(output,parent.location,DirectoryBinding(DirectoryIdentity(parent.location,parent.evidence.objectToken!!)))}.isFailure)
                assertTrue(archives.retentionPoisoned);assertTrue(archives.ownedResources().single{it.id==output}.submissionHeld)
                val retained=archives.retained().single();assertEquals(AdmissionPhase.UNKNOWN,retained.phase)
                assertTrue(Files.exists(Paths.get((retained.request.sources.single().location as Location.Local).navigationPath.value)))
                assertTrue(archives.cleanupAttention().isEmpty())
                assertEquals(FailureCode.AMBIGUOUS_OUTCOME,(archives.retryCleanup(ArchiveCleanupId("cannot-prove-unassociated")) as Outcome.Failed).failure.code)
                assertTrue(runCatching{archives.releaseUnsubmitted(output)}.isFailure)
                assertTrue(files.jobs().ok().isEmpty());assertEquals(0L,Files.list(destination).use{it.count()})
            }
            assertEquals("unchanged actual bytes",Files.readString(input))
        }
    }
}
