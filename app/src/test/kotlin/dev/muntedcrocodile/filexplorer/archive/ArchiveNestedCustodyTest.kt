package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.FileJobJournal
import dev.muntedcrocodile.filexplorer.runtime.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.*
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.SecretKey

private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Unexpected ${failure.code}")}
class ArchiveNestedCustodyTest {
    private class Delivery:CoroutineDispatcher(){val queue=LinkedBlockingQueue<Runnable>();override fun dispatch(context:kotlin.coroutines.CoroutineContext,block:Runnable){queue.put(block)};fun next()=queue.poll(5,TimeUnit.SECONDS)?:error("Caller return not queued")}
    private fun zip(name:String,bytes:ByteArray)=ByteArrayOutputStream().also{out->ZipOutputStream(out).use{it.putNextEntry(ZipEntry(name));it.write(bytes);it.closeEntry()}}.toByteArray()
    private suspend fun fixture(block:suspend CoroutineScope.(ApplicationRuntime,Path,DiskBackend)->Unit)=coroutineScope{
        val root=Files.createTempDirectory("nested-wrapper-");val disk=DiskBackend()
        val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No keys");override fun existing(id:String):SecretKey=error("No keys")}
        val owner=ApplicationRuntimeOwner(RuntimeAssembly({root.resolve("private")},{listOf(disk)},{FileJobJournal(it.resolve("jobs"))},keys))
        try{withTimeout(20000){block(owner.open().ok(),root,disk)}}finally{owner.shutdown();Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
    }
    private suspend fun parent(runtime:ApplicationRuntime,root:Path,disk:DiskBackend):String {
        val path=Files.write(root.resolve("outer.zip"),zip("nested.zip",zip("dir/.雪", "nested actual bytes".toByteArray())))
        val entry=disk.inspect(disk.location(path)).ok()
        return runtime.withServices{archives.open(entry.location,entry.evidence,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING)}
    }
    @Test fun nestedWrapperRegistersActualChildAcrossDiscardedOuterAwait()=runBlocking{fixture{runtime,root,disk->
        val parent=parent(runtime,root,disk);val member=runtime.withServices{archives.members(parent).single()}
        val registered=CompletableDeferred<Unit>()
        val action=launch{runtime.withServices{archives.openNested(parent,member,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING);registered.complete(Unit);awaitCancellation()}}
        registered.await();action.cancelAndJoin()
        runtime.withServices{
            val child=archives.ownedResources().single{it.id!=parent}.id
            archives.withSession(child){assertEquals(member.location,container);assertEquals(2,acquisitionChain.size)}
            archives.withView(child){view->assertEquals(BoundaryKind.ARCHIVE_ROOT,(view.parent(Location.Archive(member.location,"")).ok() as ParentNavigation.Boundary).kind)}
            archives.closeSession(child);archives.closeSession(parent);assertTrue(archives.ownedResources().isEmpty())
        }
    }}
    @Test fun wrapperCancelledReturnRetainsChildAfterRealReadGateAndInitialDispatch()=runBlocking{fixture{runtime,root,disk->
        val parent=parent(runtime,root,disk);val member=runtime.withServices{archives.members(parent).single()};val archives=runtime.withServices{archives}
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        disk.beforeRead={location,_->if((location as? Location.Local)?.navigationPath?.value?.endsWith("nested.container")==true){entered.complete(Unit);release.await()}}
        val dispatcher=Delivery();var delivered=false
        val action=launch(dispatcher){archives.openNested(parent,member,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING);delivered=true}
        dispatcher.next().run();entered.await();release.complete(Unit)
        val returned=dispatcher.next();action.cancel();returned.run();action.join()
        assertFalse(delivered);disk.beforeRead=null
        val resources=archives.ownedResources();assertEquals(2,resources.size)
        resources.forEach{archives.closeSession(it.id)};assertTrue(archives.ownedResources().isEmpty())
    }}
    @Test fun foreignMemberOrClosedParentCannotAcquireChild()=runBlocking{fixture{runtime,root,disk->
        val p=parent(runtime,root,disk)
        runtime.withServices{
            val actual=archives.members(p).single()
            val observed=disk.inspect(disk.location(root.resolve("outer.zip"))).ok()
            val other=archives.open(observed.location,observed.evidence,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING)
            val foreign=archives.members(other).single()
            try{archives.openNested(p,foreign,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING);fail("Foreign member accepted")}catch(e:ArchiveException){assertEquals(ArchiveCode.UNSUPPORTED,e.code)}
            archives.closeSession(other)
            assertEquals(1,archives.ownedResources().size);archives.closeSession(p)
            try{archives.openNested(p,actual,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING);fail("Closed parent accepted")}catch(_:RuntimeUnavailable){}
            assertTrue(archives.ownedResources().isEmpty())
        }
    }}
    @Test fun creationAndPasswordSnapshotsAreBoundedBeforeCallerMutation(){
        val location=Location.Local(AbsolutePath("/explicit-source"));val expected=ObjectEvidence("object","revision")
        val caller=mutableListOf(CreationSource("authorized",SourceObject(location,expected)))
        val frozen=ArchiveCreationPlan(caller,ArchiveFormat.ZIP,"new.zip",ArchiveConsent.EXPLICIT_STAGING,true).owned();caller.clear();assertEquals("authorized",frozen.inputs.single().rawName)
        val pass="owned-only".toCharArray();val owned=ArchivePassword(pass);pass.fill('x');assertEquals("owned-only",owned.copy()!!.concatToString());owned.close();assertTrue(pass.all{it=='x'})
        try{ArchivePassword(CharArray(129));fail("Oversized password copied")}catch(_:IllegalArgumentException){}
    }
}
