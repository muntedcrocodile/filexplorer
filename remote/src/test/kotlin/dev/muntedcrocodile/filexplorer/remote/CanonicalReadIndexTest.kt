package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes

/** Actual private channel/owner/registry and controlled pure publication faults. No
 * Android/backend protocol/native-namespace or file-authority acceptance is claimed. */
class CanonicalReadIndexTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private inner class Fixture(val fault:Int=0):AutoCloseable {
        val path=Files.createTempFile("canonical-read-index-", ".private").also{Files.write(it,byteArrayOf(5,13,29))}
        val location=Location.Local(AbsolutePath(path.toString()))
        val registry=OwnedIoRegistry("private-index",maxReads=1)
        var publicationCalls=0;var nativeCloses=0
        val channels=ArrayList<FileChannel>()
        val index=CanonicalReadIndex("private-index",CanonicalReadIndex.Hooks(
            {publicationCalls++;if(fault==1)throw IOException("Before index publication")},
            {if(fault==2)throw IOException("After index removal");if(fault==3)throw AssertionError("Non-Exception publication fault")},
        ))
        fun entry():DirectoryEntry {
            val a=Files.readAttributes(path,BasicFileAttributes::class.java,LinkOption.NOFOLLOW_LINKS)
            val evidence=ObjectEvidence(a.fileKey().toString(),Files.getAttribute(path,"unix:ctime").toString(),Metadata.Reported(a.size()),Metadata.Reported(a.lastModifiedTime().toInstant()))
            return DirectoryEntry(location,path.fileName.toString(),EntryMetadata(type=Metadata.Reported(EntryType.REGULAR_FILE),sizeBytes=evidence.sizeBytes,modified=evidence.modified),evidence)
        }
        fun newReader():OwnedObservedReadOwner {
            index.requireCapacity();val slot=registry.reserve(OwnedIoOperation.READ).ok()
            val request=ObservedReadRequest(ObservedPathSource(location,PathObservation.from(entry())),java.time.Instant.EPOCH,64)
            val actual=object:OwnedObservedReadOwner(request,"private-index",registry,slot){
                var fd:FileChannel?=null
                override suspend fun acquire():DirectoryEntry{fd=FileChannel.open(path,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS).also{channels+=it};return entry()}
                override suspend fun readActual(buffer:ByteArray,length:Int)=fd!!.read(ByteBuffer.wrap(buffer,0,length))
                override suspend fun inspectAfter()=entry()
                override fun abortActual(){}
                override suspend fun closeActualAndJoin(){fd?.let{nativeCloses++;it.close()}}
                override fun closedConfirmed()=index.closedConfirmed(this)
            }
            index.register(slot,actual);return actual
        }
        override fun close(){channels.forEach{it.close()};Files.delete(path)}
    }
    @Test fun repeatedActualHealthyReadersReclaimCapacityOnlyThroughConfirmedHook()=runBlocking{Fixture().use{f->
        repeat(80){
            val actual=f.newReader();actual.open{assertSame(actual,it)}.ok()
            assertEquals(3,actual.read(ByteArray(8)));assertEquals(-1,actual.read(ByteArray(8)))
            actual.finish().ok();actual.closeAndJoin().ok();actual.closeAndJoin().ok()
            assertTrue(f.index.originals().isEmpty());assertTrue(f.index.inspect(f.registry,1).ok().entries.isEmpty())
        }
        assertEquals(80,f.nativeCloses);assertEquals(80,f.publicationCalls);assertTrue(f.channels.all{!it.isOpen})
        assertArrayEquals(byteArrayOf(5,13,29),Files.readAllBytes(f.path))
    }}
    @Test fun beforeAndAfterRemovalPublicationFaultRetainsActualHolderAndOriginalSlotForInspection()=runBlocking{
        for(fault in 1..2)Fixture(fault).use{f->
            val actual=f.newReader();actual.open{}.ok();assertEquals(3,actual.read(ByteArray(8)))
            val original=f.registry.inspectOwnedIo(1).ok().entries.single()
            assertTrue(actual.closeAndJoin() is Outcome.Failed);assertFalse(f.channels.single().isOpen)
            assertTrue(f.registry.inspectOwnedIo(1).ok().entries.isEmpty()) // raw/registry stage already positive; distinct publication failure
            val public=f.index.inspect(f.registry,1).ok().entries.single()
            assertEquals(original.owner,public.owner);assertEquals(actual.id,public.read!!.id)
            assertEquals(original.read!!.request,public.read!!.request);assertEquals(ObservedReadState.CLOSE_FAILED,public.phase)
            assertEquals(FailureCode.IO,public.cleanupFailure!!.code);assertSame(actual,f.index.originals().single())
            assertTrue(actual.closeAndJoin() is Outcome.Failed);assertEquals(1,f.nativeCloses);assertEquals(1,f.publicationCalls)
            assertSame(actual,f.index.originals().single())
        }
    }
    @Test fun frozenInspectionCannotRemoveOrRepairFailedActualPublication()=runBlocking{Fixture(2).use{f->
        val actual=f.newReader();actual.open{}.ok();assertTrue(actual.closeAndJoin() is Outcome.Failed)
        val first=f.index.inspect(f.registry,1).ok();val id=first.entries.single().owner
        try{(first.entries as MutableList).clear();fail("Frozen custody") }catch(_:UnsupportedOperationException){}
        val second=f.index.inspect(f.registry,1).ok();assertEquals(id,second.entries.single().owner)
        assertEquals(ObservedReadState.CLOSE_FAILED,actual.snapshot().state);assertEquals(1,f.nativeCloses)
        assertTrue(f.index.inspect(f.registry,0) is Outcome.Failed)
    }}
    @Test fun nonExceptionPublicationFaultCannotBecomeLaterHealthyNoop()=runBlocking{Fixture(3).use{f->
        val actual=f.newReader();actual.open{}.ok()
        var caught:AssertionError?=null
        try{actual.closeAndJoin()}catch(error:AssertionError){caught=error}
        assertEquals("Non-Exception publication fault",caught?.message)
        assertEquals(ObservedReadState.CLOSE_FAILED,actual.snapshot().state)
        assertTrue(actual.closeAndJoin() is Outcome.Failed);assertEquals(1,f.nativeCloses)
        assertSame(actual,f.index.originals().single());assertEquals(1,f.publicationCalls)
        assertEquals(ObservedReadState.CLOSE_FAILED,f.index.inspect(f.registry,1).ok().entries.single().phase)
    }}
}
