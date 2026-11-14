// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Local memory/reference budget only. Values do not represent authenticated
 * ingress, native outcomes, source custody or any remote consume acknowledgement. */
class CustodianIngressWindowTest {
    private data class Value(val n:Int)
    private fun refused(action:()->Unit){try{action();fail("Expected actual member/reference refusal") }catch(_:IOException){}}
    @Test fun actual32ReservationsStopBeforeNextReadAndCopiedOrQueuedAcksCannotRelease()=runBlocking {
        val window=CustodianIngressWindow<Value>();val reads=AtomicInteger()
        val producer=async(Dispatchers.IO){repeat(33){window.produce{Value(reads.incrementAndGet())}}}
        try{
            withTimeout(2000){while(window.retained().size!=32)yield()}
            assertEquals(32,reads.get());assertFalse(producer.isCompleted)
            val actual=window.retained().first()
            refused{window.requireMember(actual.copy())}
            refused{window.acknowledge(actual.copy())}
            refused{window.acknowledge(actual)} // actual queue still owns this reference
            assertEquals(32,reads.get());assertEquals(32,window.retained().size)
            val delivered=window.next{refused{window.acknowledge(it)}} // callback ref still live
            window.acknowledge(delivered)
            withTimeout(2000){producer.await()}
            assertEquals(33,reads.get());assertEquals(32,window.retained().size)
            repeat(32){window.acknowledge(window.next{})}
            assertTrue(window.retained().isEmpty())
            refused{window.acknowledge(delivered)}
        }finally{producer.cancelAndJoin()}
    }
    @Test fun canceledActualConsumerKeepsRowUntilCallbackAndTaskReallySettle()=runBlocking {
        val window=CustodianIngressWindow<Value>();val actual=Value(1)
        val producing=async(Dispatchers.IO){window.produce{actual}};producing.await();producing.join()
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val consumer=async(Dispatchers.IO){window.next{entered.countDown();check(release.await(3,TimeUnit.SECONDS))}}
        try{
            withContext(Dispatchers.IO){assertTrue(entered.await(2,TimeUnit.SECONDS))}
            consumer.cancel(CancellationException("actual-consumer-cancel"))
            assertSame(actual,window.requireMember(actual))
            refused{window.acknowledge(actual)}
            assertEquals(1,window.retained().size)
            release.countDown();consumer.join()
            assertEquals(1,window.retained().size) // cancel/join never auto-ACKs
            window.acknowledge(actual)
            assertTrue(window.retained().isEmpty())
        }finally{release.countDown();consumer.cancelAndJoin()}
    }
}
