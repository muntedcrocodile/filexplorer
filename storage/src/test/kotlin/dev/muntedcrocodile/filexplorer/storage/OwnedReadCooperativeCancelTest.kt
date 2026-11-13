package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.time.Instant

class OwnedReadCooperativeCancelTest {
    private suspend fun fixture(suspendOpen:Boolean,closeFault:Boolean,selfClose:Boolean=false){
        val file=Files.createTempFile("owned-cooperative-", ".private");Files.write(file,byteArrayOf(2,3,5))
        val location=Location.Local(AbsolutePath(file.toString()))
        val entry=DirectoryEntry(location,"source",EntryMetadata(type=Metadata.Reported(EntryType.REGULAR_FILE)),ObjectEvidence(null,null))
        val registry=OwnedIoRegistry("actual-channel-cancel")
        val slot=(registry.reserve(OwnedIoOperation.READ) as Outcome.Success).value
        var fd:FileChannel?=null;var closes=0;val entered=CompletableDeferred<Unit>();var refused=false
        val owner=object:OwnedObservedReadOwner(ObservedReadRequest(ObservedPathSource(location,PathObservation.from(entry)),Instant.EPOCH,16),"actual-channel-cancel",registry,slot){
            override suspend fun acquire():DirectoryEntry{
                fd=FileChannel.open(file)
                if(suspendOpen){entered.complete(Unit);awaitCancellation()}
                return entry
            }
            override suspend fun readActual(buffer:ByteArray,length:Int):Int{
                if(selfClose){
                    withContext(NonCancellable){refused=closeAndJoin() is Outcome.Failed;assertTrue(currentCoroutineContext().isActive)}
                    entered.complete(Unit);return -1
                }
                entered.complete(Unit);awaitCancellation()
            }
            override suspend fun inspectAfter()=entry
            override fun abortActual(){}
            override suspend fun closeActualAndJoin(){closes++;fd!!.close();if(closeFault)error("Actual after-close failure")}
        }
        try{
            val original=CancellationException("Original actual caller cancellation");var caught:Throwable?=null
            coroutineScope{
                val caller=launch{
                    try{val opened=owner.open{};check(opened is Outcome.Success);owner.read(ByteArray(8))}
                    catch(cancel:CancellationException){caught=cancel;throw cancel}
                    catch(_:Exception){if(!selfClose)throw AssertionError("Unexpected actual reader failure")}
                }
                entered.await()
                if(!selfClose)caller.cancel(original)
                withTimeout(3000){caller.join()}
            }
            if(selfClose)assertTrue(refused)else assertTrue(generateSequence(caught){it.cause}.any{it===original})
            val result=owner.closeAndJoin();assertEquals(!closeFault,result is Outcome.Success)
            assertEquals(1,closes);assertFalse(fd!!.isOpen)
            assertEquals(!closeFault,owner.closeAndJoin() is Outcome.Success);assertEquals(1,closes)
            val facts=(registry.inspectOwnedIo() as Outcome.Success).value.entries
            assertEquals(if(closeFault)1 else 0,facts.size)
        }finally{fd?.close();Files.delete(file)}
    }
    @Test fun actualOpeningTaskCancelledAfterChannelCaptureJoinsAndPreservesOriginalCause()=runBlocking{fixture(true,false)}
    @Test fun actualReadTaskCancelledAtCooperativeBoundaryJoinsAndKeepsCloseFaultSticky()=runBlocking{fixture(false,true)}
    @Test fun ownNcCallbackRefusesBeforeCancellingOrJoiningItself()=runBlocking{fixture(false,false,true)}
}
