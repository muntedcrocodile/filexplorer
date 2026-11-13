package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.channels.FileChannel
import java.nio.file.*
import java.util.concurrent.atomic.AtomicInteger

/** Actual retained private channels/tasks. No pre-fix self-join hang is executed. */
class CanonicalProducerGuardTest {
    private val loc=Location.Remote(RemoteEndpoint(EndpointId("negative-producer"),RemoteProtocol.SFTP,"example.invalid",22),AbsolutePath("/private-only"))
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    @Test fun negativeMarkerSurvivesNonCancellableAndStructuredChildren()=runBlocking {
        val path=Files.createTempFile("canonical-negative-", ".private");Files.write(path,byteArrayOf(3,8))
        val manager=CanonicalIoOwners("negative",OwnedIoRegistry("negative"));val owner=manager.reserve(CanonicalIoRequest(CanonicalIoKind.INSPECT,loc)).ok()
        var actual:FileChannel?=null;val closes=AtomicInteger()
        try {
            withTimeout(3000){owner.call {
                actual=acquire({FileChannel.open(path,StandardOpenOption.READ)},{it.close();closes.incrementAndGet()})
                assertNotNull(manager.globalRetirementRefusal())
                coroutineScope { async(Dispatchers.IO) { withContext(NonCancellable) {
                    assertNotNull(manager.globalRetirementRefusal())
                    assertTrue(actual!!.isOpen);assertEquals(0,closes.get())
                } }.await() }
            }}
            assertNull(manager.globalRetirementRefusal()) // absence does not retire anything
            assertTrue(actual!!.isOpen);manager.retire(owner).ok();assertFalse(actual!!.isOpen);assertEquals(1,closes.get())
        }finally{actual?.close();Files.delete(path)}
    }
    @Test fun nestedIndependentProducerCannotRetireItsActualAncestorBehindNonCancellable()=runBlocking {
        val root=Files.createTempDirectory("canonical-negative-dependency-")
        val manager=CanonicalIoOwners("negative",OwnedIoRegistry("negative"))
        val first=manager.reserve(CanonicalIoRequest(CanonicalIoKind.INSPECT,loc)).ok()
        val second=manager.reserve(CanonicalIoRequest(CanonicalIoKind.INSPECT,loc)).ok()
        var one:FileChannel?=null;var two:FileChannel?=null;val closes=AtomicInteger()
        try {
            try{withTimeout(3000){first.call {
                one=acquire({FileChannel.open(Files.write(root.resolve("one"),byteArrayOf(1)),StandardOpenOption.READ)},{it.close();closes.incrementAndGet()})
                second.call {
                    two=acquire({FileChannel.open(Files.write(root.resolve("two"),byteArrayOf(2)),StandardOpenOption.READ)},{it.close();closes.incrementAndGet()})
                    withContext(NonCancellable){
                        assertNotNull(manager.globalRetirementRefusal())
                        val refused=manager.retire(first) as Outcome.Failed
                        assertEquals(FailureCode.AMBIGUOUS_OUTCOME,refused.failure.code)
                        assertTrue(one!!.isOpen);assertTrue(two!!.isOpen);assertEquals(0,closes.get())
                    }
                }
            }};fail("Ancestor stop cannot become healthy success") }catch(e:CanonicalIoException){assertEquals(FailureCode.DISCONNECTED,e.failure.code)}
            assertFalse(one!!.isOpen);assertTrue(two!!.isOpen);assertEquals(1,closes.get())
            manager.retire(second).ok();assertFalse(two!!.isOpen);assertEquals(2,closes.get())
            assertArrayEquals(byteArrayOf(1),Files.readAllBytes(root.resolve("one")));assertArrayEquals(byteArrayOf(2),Files.readAllBytes(root.resolve("two")))
        }finally{one?.close();two?.close();Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
    }
    @Test fun actualDispatchedRunnableInstallsAndRestoresNegativeBeforeBlockingCallback()=runBlocking {
        val path=Files.createTempFile("canonical-negative-runnable-", ".private");Files.write(path,byteArrayOf(17))
        val manager=CanonicalIoOwners("negative",OwnedIoRegistry("negative"));val owner=manager.reserve(CanonicalIoRequest(CanonicalIoKind.INSPECT,loc)).ok()
        var actual:FileChannel?=null
        try{
            withTimeout(3000){owner.call{
                actual=acquire({FileChannel.open(path,StandardOpenOption.READ)},{it.close()})
                val captured=currentCoroutineContext()[CanonicalProducer];assertNotNull(captured)
                val finished=CompletableDeferred<Unit>()
                // The producer retains/waits THIS actual Runnable before dispatch.
                val action=Runnable{
                    try{
                        val previous=CanonicalProducer.onThread()
                        withCanonicalProducerOnThread(captured){
                            runBlocking(NonCancellable){assertNotNull(manager.globalRetirementRefusal())}
                            val bytes=java.nio.ByteBuffer.allocate(1);assertEquals(1,actual!!.read(bytes));assertEquals(17,bytes.array()[0].toInt())
                        }
                        assertSame(previous,CanonicalProducer.onThread());finished.complete(Unit)
                    }catch(error:Throwable){finished.completeExceptionally(error)}
                }
                Dispatchers.IO.dispatch(kotlin.coroutines.EmptyCoroutineContext,action)
                finished.await()
            }}
            assertTrue(actual!!.isOpen);assertNull(manager.globalRetirementRefusal());manager.retire(owner).ok();assertFalse(actual!!.isOpen)
        }finally{actual?.close();Files.delete(path)}
    }
}
