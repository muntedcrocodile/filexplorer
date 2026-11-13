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

/** Actual private host channels/tasks; remote addresses are correlation, not protocol proof. */
class CanonicalContentTest {
    private val location=Location.Remote(RemoteEndpoint(EndpointId("canonical-content-test"),RemoteProtocol.SFTP,"example.invalid",22),AbsolutePath("/private-test"))
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private class Fixture:AutoCloseable {
        val path=Files.createTempFile("canonical-content-", ".private")
        val registry=OwnedIoRegistry("canonical-content")
        val manager=CanonicalIoOwners("canonical-content",registry)
        var fd:FileChannel?=null;var attempts=0;var reads=0;var fault=0;var released=0
        suspend fun capture(producer:CanonicalIoProducer){
            producer.acquire({FileChannel.open(path,StandardOpenOption.READ,StandardOpenOption.WRITE)}, {actual->
                attempts++;if(fault==1)throw IOException("Before actual close")
                actual.close();if(fault==2)throw IOException("After actual close")
            }).also{fd=it}
        }
        override fun close(){fd?.close();Files.delete(path)}
    }
    private suspend fun reader(f:Fixture,limits:ObservedRemoteLimits=ObservedRemoteLimits(),read:suspend(ByteArray,Int)->Int):CanonicalReader {
        val owner=f.manager.reserve(CanonicalIoRequest(CanonicalIoKind.READ,location,offsetBytes=0)).ok()
        owner.call{f.capture(this)}
        return CanonicalReader(f.manager,owner,limits,{f.released++},readActual=read)
    }
    @Test fun realBytesTerminalEofAndActualRetirement()=runBlocking{Fixture().use{f->
        val bytes=ByteArray(70001){(it%251).toByte()};Files.write(f.path,bytes)
        val reader=reader(f){b,n->f.reads++;f.fd!!.read(ByteBuffer.wrap(b,0,n))}
        val output=java.io.ByteArrayOutputStream();val buffer=ByteArray(40000)
        while(true){val n=reader.read(buffer);if(n==-1)break;output.write(buffer,0,n)}
        val calls=f.reads;assertEquals(-1,reader.read(buffer));assertEquals(calls,f.reads)
        assertArrayEquals(bytes,output.toByteArray());assertTrue(f.fd!!.isOpen)
        reader.closeAndJoin().ok();assertFalse(f.fd!!.isOpen);assertEquals(1,f.attempts);assertEquals(1,f.released)
        reader.closeAndJoin().ok();assertEquals(1,f.attempts);assertEquals(1,f.released)
        assertTrue(f.registry.inspectOwnedIo(10).ok().entries.isEmpty())
    }}
    @Test fun exactCapNeverInventsEofOrAnotherUnderlyingCall()=runBlocking{Fixture().use{f->
        Files.write(f.path,byteArrayOf(1,2,3));val reader=reader(f,ObservedRemoteLimits(maxPayloadBytes=3)){b,n->f.reads++;f.fd!!.read(ByteBuffer.wrap(b,0,n))}
        assertEquals(3,reader.read(ByteArray(8)))
        try{reader.read(ByteArray(1));fail("Cap is not EOF")}catch(e:SftpIoException){assertEquals(FailureCode.UNSUPPORTED,e.failure.code)}
        assertEquals(1,f.reads);reader.closeAndJoin().ok();assertEquals(1,f.attempts)
    }}
    @Test fun invalidCountsNeverEscapeOrOverwriteCallerBuffer()=runBlocking{
        for(bad in listOf(-2,0,9,Int.MAX_VALUE))Fixture().use{f->
            Files.write(f.path,byteArrayOf(4,5));val reader=reader(f){b,_->f.reads++;b.fill(77);bad}
            val caller=ByteArray(8){12}
            try{reader.read(caller);fail("Malformed actual count")}catch(e:CanonicalIoException){assertEquals(FailureCode.IO,e.failure.code)}
            assertArrayEquals(ByteArray(8){12},caller);assertFalse(f.fd!!.isOpen)
            reader.closeAndJoin().ok();assertEquals(1,f.attempts)
        }
    }
    @Test fun beforeAndAfterNativeCloseFaultsKeepSameOwnerSticky()=runBlocking{
        for(fault in 1..2)Fixture().use{f->
            f.fault=fault;val reader=reader(f){b,n->f.fd!!.read(ByteBuffer.wrap(b,0,n))}
            assertTrue(reader.closeAndJoin() is Outcome.Failed);assertTrue(reader.closeAndJoin() is Outcome.Failed)
            assertEquals(1,f.attempts);assertEquals(0,f.released);assertEquals(fault==1,f.fd!!.isOpen)
            assertEquals(ObservedReadState.CLOSE_FAILED,f.registry.inspectOwnedIo(10).ok().entries.single().phase)
        }
    }
    @Test fun cancellationJoinsLateActualCallAndRetainsPrimary()=runBlocking{Fixture().use{f->
        Files.write(f.path,byteArrayOf(3));val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val reader=reader(f){b,n->withContext(NonCancellable){entered.complete(Unit);release.await();f.fd!!.read(ByteBuffer.wrap(b,0,n))}}
        val original=CancellationException("Original canonical caller");var caught:Throwable?=null
        val caller=launch{try{reader.read(ByteArray(1));fail("Cancelled delivery")}catch(e:CancellationException){caught=e;throw e}}
        entered.await();caller.cancel(original);assertTrue(f.fd!!.isOpen);release.complete(Unit);withTimeout(3000){caller.join()}
        assertTrue(generateSequence(caught){it.cause}.any{it===original});assertFalse(f.fd!!.isOpen)
        reader.closeAndJoin().ok();assertEquals(1,f.attempts)
    }}
    @Test fun writerUsesActualBytesAndRealCheckpointWithoutQuotaReplay()=runBlocking{Fixture().use{f->
        val stage=StagedObject("canonical-content","test-operation",location,ObjectEvidence(null,null))
        val owner=f.manager.reserve(CanonicalIoRequest(CanonicalIoKind.WRITE,location,operationId=stage.operationId,stage=stage)).ok()
        owner.call{f.capture(this)}
        val writer=CanonicalWriter(f.manager,owner,40001,{f.released++},{b->f.fd!!.write(ByteBuffer.wrap(b));Unit},{
            f.fd!!.force(true);ObjectEvidence(Files.getAttribute(f.path,"unix:ino").toString(),Files.getAttribute(f.path,"unix:ctime").toString(),Metadata.Reported(Files.size(f.path)))
        })
        val bytes=ByteArray(40001){(it%127).toByte()};writer.write(bytes)
        assertEquals(40001L,writer.checkpoint().sizeBytes.valueOrNull());assertArrayEquals(bytes,Files.readAllBytes(f.path))
        try{writer.write(byteArrayOf(1));fail("No extra upload authority")}catch(e:CanonicalIoException){assertEquals(FailureCode.UNSUPPORTED,e.failure.code)}
        writer.closeAndJoin().ok();assertEquals(1,f.attempts);assertEquals(1,f.released)
    }}
    @Test fun synchronousCloseCannotPretendActualRetirement()=runBlocking{Fixture().use{f->
        val reader=reader(f){_,_->-1}
        try{reader.close();fail("Async required")}catch(e:CanonicalIoException){assertEquals(FailureCode.IO,e.failure.code)}
        assertEquals(0,f.attempts);assertTrue(f.fd!!.isOpen)
        reader.closeAndJoin().ok();assertEquals(1,f.attempts);reader.close()
    }}
}
