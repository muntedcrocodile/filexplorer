package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.time.Instant
import kotlin.coroutines.*

class OwnedReadNegativeContextTest {
    private class Negative:AbstractCoroutineContextElement(Key),NegativeRetirementContext {
        companion object Key:CoroutineContext.Key<Negative>
    }
    private class Positive:AbstractCoroutineContextElement(Key) {
        companion object Key:CoroutineContext.Key<Positive>
    }
    @Test fun actualAcquireReadAndAfterTasksCopyOnlyNegativeLifetimeElements()=runBlocking {
        val file=Files.createTempFile("owned-negative-context-", ".private")
        Files.write(file,byteArrayOf(3,7))
        val location=Location.Local(AbsolutePath(file.toString()))
        val entry=DirectoryEntry(location,file.fileName.toString(),EntryMetadata(
            type=Metadata.Reported(EntryType.REGULAR_FILE),sizeBytes=Metadata.Reported(2L)),ObjectEvidence(null,null))
        val registry=OwnedIoRegistry("negative-test")
        val slot=(registry.reserve(OwnedIoOperation.READ) as Outcome.Success).value
        val negative=Negative();var callerJob:Job?=null;var fd:FileChannel?=null;var calls=0
        suspend fun checkContext(){
            assertSame(negative,currentCoroutineContext()[Negative])
            assertNull(currentCoroutineContext()[Positive])
            assertNotSame(callerJob,currentCoroutineContext()[Job]);calls++
        }
        val reader=object:OwnedObservedReadOwner(ObservedReadRequest(
            ObservedPathSource(location,PathObservation.from(entry)),Instant.EPOCH,10),"negative-test",registry,slot){
            override suspend fun acquire():DirectoryEntry{checkContext();fd=FileChannel.open(file);return entry}
            override suspend fun readActual(buffer:ByteArray,length:Int):Int{checkContext();return fd!!.read(ByteBuffer.wrap(buffer,0,length))}
            override suspend fun inspectAfter():DirectoryEntry{checkContext();return entry}
            override fun abortActual(){}
            override suspend fun closeActualAndJoin(){fd?.close()}
        }
        try{
            withContext(negative+Positive()){
                callerJob=currentCoroutineContext()[Job]
                assertTrue(reader.open{} is Outcome.Success)
                val bytes=ByteArray(4);assertEquals(2,reader.read(bytes));assertArrayEquals(byteArrayOf(3,7),bytes.copyOf(2))
                assertEquals(-1,reader.read(bytes));assertTrue(reader.finish() is Outcome.Success)
            }
            assertEquals(4,calls);assertTrue(reader.closeAndJoin() is Outcome.Success)
            assertFalse(fd!!.isOpen)
            assertTrue((registry.inspectOwnedIo() as Outcome.Success).value.entries.isEmpty())
        }finally{fd?.close();Files.delete(file)}
    }
}
