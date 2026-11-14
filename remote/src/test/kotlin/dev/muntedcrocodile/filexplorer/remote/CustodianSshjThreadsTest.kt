// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.transport.TransportException
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Actual pinned SSHClient/TransportImpl/Reader; identification + EOF in memory.
 * No TCP, socket connection, key exchange, authentication or server acceptance. */
class CustodianSshjThreadsTest {
    private fun identification()=ByteArrayInputStream("SSH-2.0-owned-host-proof\r\n".toByteArray(Charsets.US_ASCII))
    private fun waitIgnoringReaderInterrupt(latch:CountDownLatch){
        val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(4)
        var interrupted=Thread.interrupted()
        try{while(true){try{check(latch.await(maxOf(1,deadline-System.nanoTime()),TimeUnit.NANOSECONDS));return}catch(_:InterruptedException){interrupted=true;if(System.nanoTime()>=deadline)error("Fixture release missing")}}}
        finally{if(interrupted)Thread.currentThread().interrupt()}
    }

    @Test fun actualCloseEventAndFalseRunningDoNotJoinBlockedReaderFinalCallback(){
        val captured=CountDownLatch(1);val release=CountDownLatch(1)
        val self=AtomicReference<CustodianThreadSettlement>()
        lateinit var owner:CustodianSshjThreads
        owner=CustodianSshjThreads.forHostProof(CustodianSshjThreads.Hooks{
            self.set(owner.joinThreads(20));captured.countDown();waitIgnoringReaderInterrupt(release)
        })
        val client=owner.allocateClient()
        val readEntered=CountDownLatch(1);val inputClosed=CountDownLatch(1)
        val banner=identification()
        val input=object:InputStream(){
            override fun read():Int {
                if(banner.available()>0)return banner.read()
                readEntered.countDown()
                try{check(inputClosed.await(3,TimeUnit.SECONDS))}catch(problem:InterruptedException){Thread.currentThread().interrupt();throw IOException(problem)}
                return -1
            }
            override fun close(){inputClosed.countDown()}
        }
        try{
            owner.connecting(client){client.transport.init("owned-host-proof",0,input,ByteArrayOutputStream())}
            assertTrue(readEntered.await(2,TimeUnit.SECONDS))
            // Disconnect before EOF: its successful event can complete while the
            // interrupted real Reader is still inside its final callback.
            client.transport.disconnect()
            assertTrue(captured.await(2,TimeUnit.SECONDS))
            assertEquals(CustodianThreadSettlement.HELD,self.get())
            assertFalse(owner.inspect().fenced) // own callback refusal precedes mutation
            try{client.transport.join(100,TimeUnit.MILLISECONDS)}catch(_:TransportException){}
            assertFalse(client.transport.isRunning)
            assertTrue(owner.inspect().readerCaptured)
            assertEquals(CustodianThreadSettlement.HELD,owner.joinThreads(30))
            release.countDown()
            assertEquals(CustodianThreadSettlement.THREADS_JOINED,owner.joinThreads(2000))
            assertEquals(CustodianThreadSettlement.THREADS_JOINED,owner.joinThreads(100))
            try{owner.connecting(client){fail("Future start admitted")};fail("Expected fenced producer") }catch(_:IOException){}
        }finally{input.close();release.countDown();client.close();owner.joinThreads(2000)}
    }

    @Test fun absentReaderAfterOriginalThrowIsHeldAndOriginalCancellationPreserved(){
        val owner=CustodianSshjThreads();val client=owner.allocateClient()
        val original=CancellationException("owned-test-cancel")
        try{
            try{owner.connecting(client){throw original};fail("Expected original cancellation")}catch(actual:CancellationException){assertSame(original,actual)}
            assertFalse(owner.inspect().readerCaptured)
            repeat(3){assertEquals(CustodianThreadSettlement.HELD,owner.joinThreads(10))}
            // Actual init IOException before start is deliberately NOT inferred
            // from absent observation or exception type in this broader wrapper.
        }finally{client.close()}
    }

    @Test fun actualConnectProducerMustSettleAndCannotBeStartedAfterFence(){
        val captured=CountDownLatch(1)
        val owner=CustodianSshjThreads.forHostProof(CustodianSshjThreads.Hooks{captured.countDown()})
        val client=owner.allocateClient();val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val failure=AtomicReference<Throwable>()
        val producer=Thread({try{owner.connecting(client){entered.countDown();check(release.await(3,TimeUnit.SECONDS));client.transport.init("owned-host-proof",0,identification(),ByteArrayOutputStream())}}catch(problem:Throwable){failure.set(problem)}},"owned-custodian-init-test")
        try{
            producer.start();assertTrue(entered.await(2,TimeUnit.SECONDS))
            assertTrue(owner.inspect().producerActive)
            assertEquals(CustodianThreadSettlement.HELD,owner.joinThreads(20))
            assertTrue(owner.inspect().fenced)
            release.countDown();producer.join(2000);assertFalse(producer.isAlive)
            assertNull(failure.get());assertTrue(captured.await(2,TimeUnit.SECONDS))
            assertEquals(CustodianThreadSettlement.THREADS_JOINED,owner.joinThreads(2000))
        }finally{release.countDown();producer.join(2000);owner.joinThreads(2000);client.close()}
    }

    @Test fun untouchedActualClientCanJoinButForeignIdentityAndSecondAllocationRefuse(){
        val owner=CustodianSshjThreads();val client=owner.allocateClient()
        val foreignOwner=CustodianSshjThreads();val foreign=foreignOwner.allocateClient()
        try{
            try{owner.connecting(foreign){fail("Foreign actual client admitted")};fail("Expected wrong identity refusal")}catch(_:IOException){}
            try{owner.allocateClient();fail("Expected once allocation") }catch(_:IOException){}
            assertEquals(CustodianThreadSettlement.THREADS_JOINED,owner.joinThreads(100))
            assertEquals(CustodianThreadSettlement.THREADS_JOINED,foreignOwner.joinThreads(100))
        }finally{client.close();foreign.close()}
    }
}
