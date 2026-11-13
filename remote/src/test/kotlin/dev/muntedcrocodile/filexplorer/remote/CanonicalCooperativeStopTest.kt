package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/** Actual registered producer task/channel; no protocol or native-socket claim. */
class CanonicalCooperativeStopTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private val location=Location.Remote(RemoteEndpoint(EndpointId("canonical-cooperative"),RemoteProtocol.SFTP,"example.invalid",22),AbsolutePath("/source"))
    @Test fun ordinaryStopCancelsSameCooperativeTaskAndActualJoinClosesChannelOnce()=runBlocking {
        val path=Files.createTempFile("canonical-cooperative-", ".private");val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val registry=OwnedIoRegistry("canonical-cooperative");val manager=CanonicalIoOwners("canonical-cooperative",registry)
        val owner=manager.reserve(CanonicalIoRequest(CanonicalIoKind.INSPECT,location)).ok()
        var fd:FileChannel?=null;var actualJob:Job?=null;var closes=0;var signals=0;var original:Throwable?=null
        try{
            coroutineScope{
                val caller=launch{
                    try{owner.call{
                        val file=acquire({FileChannel.open(path,StandardOpenOption.WRITE)},{closes++;it.close()},{signals++})
                        fd=file;file.write(ByteBuffer.wrap(byteArrayOf(3,7,19)));file.force(true)
                        actualJob=currentCoroutineContext()[Job];entered.complete(Unit);release.await()
                    }}catch(error:Throwable){original=error}
                }
                entered.await();owner.signalClose()
                val cancelled=actualJob!!.isCancelled // Direct request property, not a timeout=>stopped assumption.
                release.complete(Unit) // Old implementation can settle too, so the reproducer never hangs.
                withTimeout(3000){caller.join()};manager.retire(owner).ok()
                assertTrue("Signal must cancel the same cooperative producer task",cancelled)
            }
            assertTrue(original is CancellationException);assertFalse(fd!!.isOpen);assertEquals(1,closes);assertEquals(1,signals)
            assertTrue(registry.inspectOwnedIo().ok().entries.isEmpty());assertArrayEquals(byteArrayOf(3,7,19),Files.readAllBytes(path))
        }finally{release.complete(Unit);fd?.close();Files.delete(path)}
    }
    @Test fun sameManagerNegativeStopRefusesBeforeSelfCancellationOrOwnTaskJoin()=runBlocking {
        val path=Files.createTempFile("canonical-negative-stop-", ".private")
        val registry=OwnedIoRegistry("canonical-negative-stop");val manager=CanonicalIoOwners("canonical-negative-stop",registry)
        val owner=manager.reserve(CanonicalIoRequest(CanonicalIoKind.INSPECT,location)).ok()
        var fd:FileChannel?=null;var closes=0;var refused=false
        try{
            try{owner.call{
                fd=acquire({FileChannel.open(path)},{closes++;it.close()})
                val original=currentCoroutineContext()[Job]!!
                withContext(NonCancellable){
                    checkNotNull(manager.globalRetirementRefusal())
                    owner.signalClose() // Same signal path used by backend negative close preflight.
                    refused=manager.retire(owner) is Outcome.Failed
                    assertTrue(original.isActive);assertTrue(currentCoroutineContext().isActive);assertTrue(fd!!.isOpen);assertEquals(0,closes)
                }
            }}catch(_:CanonicalIoException){}
            assertTrue(refused);manager.retire(owner).ok();assertEquals(1,closes);assertFalse(fd!!.isOpen)
        }finally{fd?.close();Files.delete(path)}
    }
}
