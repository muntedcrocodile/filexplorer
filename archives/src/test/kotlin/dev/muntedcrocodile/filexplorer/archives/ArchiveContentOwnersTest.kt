package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path

/** Real private cache bytes/channels and actual independent tasks, no Android/native
 * private-admission or codec integration claim from this composite lifetime test. */
class ArchiveContentOwnersTest {
    private class Input(path:Path,private val fault:Int=0,private val abortFault:Boolean=false):ContentReader,AsyncContentClose {
        val fd=FileChannel.open(path);var closes=0;var signals=0;private var attempted=false;private var failure:Failure?=null
        override suspend fun read(buffer:ByteArray,offset:Int,length:Int)=fd.read(ByteBuffer.wrap(buffer,offset,length))
        override fun abort(){signals++;if(abortFault)throw IOException("Controlled stop signal failure")}
        override fun close(){throw IOException("Use actual joined close")}
        override suspend fun closeAndJoin():Outcome<Unit>{
            failure?.let{return Outcome.Failed(it)}
            if(attempted)return Outcome.Success(Unit)
            attempted=true;closes++
            return try{
                if(fault==1)throw IOException("Before actual channel close")
                fd.close();if(fault==2)throw IOException("After actual channel close")
                Outcome.Success(Unit)
            }catch(_:IOException){val f=Failure(FailureCode.IO,"Controlled close remains uncertain");failure=f;Outcome.Failed(f)}
        }
    }
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    @Test fun actualStrictInputCapturedBeforeFaultingSnapshotKeepsOutputAndSettlesChannelOnce()=runBlocking {
        val output=Files.createTempFile("archive-strict-snapshot-", ".private");Files.write(output,byteArrayOf(8,13))
        val fd=FileChannel.open(output);val owners=ArchiveContentOwners();val owner=owners.reserve();var closes=0;var disposed=0
        val actual=object:OwnedStrictRead{
            override val id=StrictReadId(java.util.UUID.randomUUID().toString())
            override fun snapshot():StrictReadSnapshot=throw IOException("Controlled original snapshot failure")
            override suspend fun read(buffer:ByteArray,offset:Int,length:Int)=fd.read(ByteBuffer.wrap(buffer,offset,length))
            override suspend fun finish():Outcome<StrictReadReceipt> = error("No source finish on failed acquisition")
            override fun abort(){}
            override suspend fun closeAndJoin():Outcome<Unit>{closes++;fd.close();return Outcome.Success(Unit)}
        }
        try{
            try{owner.call{
                owner.outputOpeningStarted();owner.captureOutput(output){disposed++;Files.delete(output);Outcome.Success(Unit)}
                owner.inputOpeningStarted();owner.captureStrict(actual)
            };fail("Snapshot failure") }catch(_:IOException){}
            repeat(2){assertTrue(owner.closeAndJoin() is Outcome.Failed)}
            assertFalse(fd.isOpen);assertEquals(1,closes);assertEquals(0,disposed)
            val fact=owners.inspect(1).ok().entries.single();assertTrue(fact.inputCaptured);assertEquals(ArchiveContentPhase.ATTENTION,fact.phase)
            assertArrayEquals(byteArrayOf(8,13),Files.readAllBytes(output))
        }finally{fd.close();Files.delete(output)}
    }
    @Test fun failedInputCloseRetainsActualCacheBytesAndNeverDisposesOutput()=runBlocking {
        for(fault in 1..2){
            val output=Files.createTempFile("archive-composite-", ".private");val bytes=byteArrayOf(3,9,17);Files.write(output,bytes)
            val owners=ArchiveContentOwners();val owner=owners.reserve();var input:Input?=null;var disposals=0
            try{
                owner.call{
                    owner.outputOpeningStarted();owner.captureOutput(output){disposals++;Files.delete(output);Outcome.Success(Unit)}
                    owner.inputOpeningStarted();input=Input(output,fault).also{owner.captureInput(it)};owner.opened()
                    val b=ByteArray(3);assertEquals(3,input!!.read(b));assertArrayEquals(bytes,b)
                }
                repeat(2){assertTrue(owner.closeAndJoin() is Outcome.Failed)}
                assertEquals(1,input!!.closes);assertEquals(0,disposals);assertArrayEquals(bytes,Files.readAllBytes(output))
                val fact=owners.inspect(100).ok().entries.single();assertEquals(ArchiveContentPhase.ATTENTION,fact.phase)
                assertTrue(fact.outputCaptured);assertTrue(fact.inputCaptured);assertFalse(fact.actualTaskRunning)
                try{owners.requireQuiescent();fail("Uncertain input must block session deletion")}catch(e:ArchiveException){assertEquals(ArchiveCode.UNSUPPORTED,e.code)}
            }finally{input?.fd?.close();Files.delete(output)} // Test-only teardown does not acknowledge the retained owner.
        }
    }
    @Test fun lostLegacyOpeningReturnStaysUnknownEvenWithoutACapturedInput()=runBlocking {
        val output=Files.createTempFile("archive-opening-", ".private");Files.write(output,byteArrayOf(31))
        val owners=ArchiveContentOwners();val owner=owners.reserve();var disposals=0
        try{
            try{owner.call{
                owner.outputOpeningStarted();owner.captureOutput(output){disposals++;Files.delete(output);Outcome.Success(Unit)}
                owner.inputOpeningStarted();throw IOException("Provider failed after opening began")
            };fail("Controlled provider error")}catch(_:IOException){}
            repeat(2){assertTrue(owner.closeAndJoin() is Outcome.Failed)}
            val fact=owners.inspect(100).ok().entries.single();assertTrue(fact.inputOpeningStarted);assertFalse(fact.inputCaptured)
            assertEquals(ArchiveContentPhase.ATTENTION,fact.phase);assertEquals(0,disposals);assertTrue(Files.exists(output))
        }finally{Files.delete(output)}
    }
    @Test fun originalCancellationWaitsLateActualCaptureThenJoinsBeforeOutputDisposition()=runBlocking {
        val output=Files.createTempFile("archive-late-", ".private");Files.write(output,byteArrayOf(47))
        val owners=ArchiveContentOwners();val owner=owners.reserve();val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        var input:Input?=null;var disposed=0;var caught:Throwable?=null
        val original=CancellationException("Original archive acquisition cancellation")
        try{
            val caller=launch{
                try{owner.call{
                    owner.outputOpeningStarted();owner.captureOutput(output){assertFalse(input!!.fd.isOpen);disposed++;Files.delete(output);Outcome.Success(Unit)}
                    owner.inputOpeningStarted();entered.complete(Unit)
                    withContext(NonCancellable){release.await()}
                    input=Input(output).also{owner.captureInput(it)}
                };fail("Cancelled delivery")}
                catch(cancel:CancellationException){caught=cancel;withContext(NonCancellable){owner.closeAndJoin().ok()};throw cancel}
            }
            entered.await();caller.cancel(original);yield();assertFalse(caller.isCompleted);assertTrue(Files.exists(output))
            release.complete(Unit);withTimeout(3000){caller.join()}
            assertTrue(generateSequence(caught){it.cause}.any{it===original})
            assertEquals(1,input!!.closes);assertEquals(1,disposed);assertFalse(Files.exists(output))
            assertTrue(owners.inspect(100).ok().entries.isEmpty());owners.requireQuiescent()
        }finally{release.complete(Unit);input?.fd?.close();Files.deleteIfExists(output)}
    }
    @Test fun ownNegativeOperationRefusesJoinBeforeNcThenExternalJoinReclaimsCapacity()=runBlocking {
        val output=Files.createTempFile("archive-negative-", ".private");Files.write(output,byteArrayOf(5))
        val owners=ArchiveContentOwners();val owner=owners.reserve();var input:Input?=null
        try{
            owner.call{
                owner.outputOpeningStarted();owner.captureOutput(output){Files.delete(output);Outcome.Success(Unit)}
                owner.inputOpeningStarted();input=Input(output).also{owner.captureInput(it)};owner.opened()
                withContext(NonCancellable+Dispatchers.IO){assertTrue(owner.closeAndJoin() is Outcome.Failed)}
                assertTrue(input!!.fd.isOpen);assertTrue(Files.exists(output))
            }
            owner.closeAndJoin().ok();assertEquals(1,input!!.closes);owners.requireQuiescent()
            repeat(80){owners.reserve().closeAndJoin().ok()}
            assertTrue(owners.inspect(1).ok().entries.isEmpty())
        }finally{input?.fd?.close();Files.deleteIfExists(output)}
    }
    @Test fun actualLegacyChannelCloseIsNotPromotedToTypedOwnedSettlement()=runBlocking {
        val output=Files.createTempFile("archive-legacy-", ".private");Files.write(output,byteArrayOf(61))
        val owners=ArchiveContentOwners();val owner=owners.reserve();val fd=FileChannel.open(output);var closes=0;var disposals=0
        try{
            owner.call{
                owner.outputOpeningStarted();owner.captureOutput(output){disposals++;Files.delete(output);Outcome.Success(Unit)}
                owner.inputOpeningStarted();owner.captureInput(object:ContentReader{
                    override suspend fun read(buffer:ByteArray,offset:Int,length:Int)=fd.read(ByteBuffer.wrap(buffer,offset,length))
                    override fun close(){closes++;fd.close()}
                });owner.opened()
            }
            repeat(2){assertTrue(owner.closeAndJoin() is Outcome.Failed)}
            assertEquals(1,closes);assertFalse(fd.isOpen);assertEquals(0,disposals);assertTrue(Files.exists(output))
            assertEquals(ArchiveContentPhase.ATTENTION,owners.inspect(100).ok().entries.single().phase)
        }finally{fd.close();Files.delete(output)}
    }
    @Test fun failedStopSignalStillSettlesActualInputButNeverRepairsOutputCustody()=runBlocking {
        val output=Files.createTempFile("archive-abort-", ".private");Files.write(output,byteArrayOf(71))
        val owners=ArchiveContentOwners();val owner=owners.reserve();var input:Input?=null;var disposals=0
        try{
            owner.call{
                owner.outputOpeningStarted();owner.captureOutput(output){disposals++;Files.delete(output);Outcome.Success(Unit)}
                owner.inputOpeningStarted();input=Input(output,abortFault=true).also{owner.captureInput(it)};owner.opened()
            }
            repeat(2){assertTrue(owner.closeAndJoin() is Outcome.Failed)}
            assertEquals(1,input!!.signals);assertEquals(1,input!!.closes);assertFalse(input!!.fd.isOpen)
            assertEquals(0,disposals);assertTrue(Files.exists(output));assertEquals(ArchiveContentPhase.ATTENTION,owners.inspect(100).ok().entries.single().phase)
        }finally{input?.fd?.close();Files.delete(output)}
    }

}
