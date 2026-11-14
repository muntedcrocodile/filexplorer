// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import kotlinx.coroutines.*
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.DefaultSecurityProviderConfig
import net.schmizz.sshj.common.LoggerFactory
import net.schmizz.sshj.connection.channel.direct.Session
import org.junit.Assert.*
import org.junit.Test
import org.slf4j.helpers.NOPLogger
import java.io.IOException
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Actual unconnected native Socket/SSHClient + actual private FileChannel closure;
 * Session/Sub public boundary SCRIPTED. No TCP/auth/SSH/encrypted packet proof. */
class CustodianOwnedResourcesTest {
    private class Socket(val fault:String?=null):OwnedSshSocket(){val attempts=AtomicInteger()
        override fun closeNativeSocket(){attempts.incrementAndGet();if(fault=="before")throw IOException("test-close-before");super.closeNativeSocket();if(fault=="after")throw IOException("test-close-after")}
        fun fixtureTeardown()=super.closeNativeSocket()
    }
    private fun client()=SSHClient(DefaultSecurityProviderConfig().apply{loggerFactory=object:LoggerFactory{
        override fun getLogger(name:String)=NOPLogger.NOP_LOGGER
        override fun getLogger(clazz:Class<*>)=NOPLogger.NOP_LOGGER
    }})
    private class ActualSession:AutoCloseable {
        private val path=Files.createTempFile("fx-custodian-resource-",".bin")
        val channel=FileChannel.open(path,StandardOpenOption.READ,StandardOpenOption.WRITE)
        val closes=AtomicInteger();var failAfterClose=false
        val actual=Proxy.newProxyInstance(Session::class.java.classLoader,arrayOf(Session::class.java,Session.Subsystem::class.java)){_,method,_->
            if(method.name=="close"){closes.incrementAndGet();channel.close();if(failAfterClose)throw IOException("test-session-post-close")};null
        } as Session
        override fun close(){channel.close();Files.deleteIfExists(path)} // Explicit fixture teardown only.
    }
    @Test fun actualSocketBeforeAndAfterCloseFailureNeverRetriesOrCleansLibrary()=runBlocking {
        for(fault in listOf("before","after")){
            val owner=CustodianOwnedResources();val socket=owner.socket{Socket(fault)} as Socket;val ssh=owner.client{client()}
            ActualSession().use{script->owner.session{script.actual}
                assertEquals(CustodianResourceSettlement.HELD,owner.settleResources());assertEquals(fault=="after",socket.isClosed)
                assertEquals(0,script.closes.get());repeat(3){assertEquals(CustodianResourceSettlement.HELD,owner.settleResources())}
                assertEquals(1,socket.attempts.get());assertTrue(socket.outputRevoked());assertEquals(0,script.closes.get())
            }
            socket.fixtureTeardown();ssh.close() // Teardown cannot upgrade original owner facts.
            assertEquals(CustodianResourceSettlement.HELD,owner.settleResources())
        }
    }
    @Test fun opaqueAllocatorKeepsOriginalCancellationAndUnknownSlotAfterRawClose()=runBlocking {
        val owner=CustodianOwnedResources();val socket=owner.socket{Socket()} as Socket;val original=CancellationException("test-original-private")
        try{owner.client{throw original};fail("Expected original allocator failure")}catch(actual:CancellationException){assertSame(original,actual)}
        assertSame(original,owner.originalFailure());assertEquals(CustodianResourceSettlement.HELD,owner.settleResources())
        assertEquals(1,socket.attempts.get());assertTrue(socket.rawCloseConfirmed());assertEquals(1,owner.inspect().unknown)
        repeat(2){assertEquals(CustodianResourceSettlement.HELD,owner.settleResources())};assertEquals(1,socket.attempts.get())
    }
    @Test fun actualBlockedOutputCallMustSettleBeforeLibraryCloseAndNoLaterOutputAdmission()=runBlocking {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val successful=AtomicInteger()
        val owner=CustodianOwnedResources();val socket=owner.socket{object:OwnedSshSocket(){
            override fun nativeOutputStream()=object:OutputStream(){override fun write(value:Int){entered.countDown();check(release.await(3,TimeUnit.SECONDS));successful.incrementAndGet()}}
        }};owner.client{client()}
        ActualSession().use{script->owner.session{script.actual};val output=socket.getOutputStream()
            val call=async(Dispatchers.IO){owner.call{output.write(1)}};assertTrue(entered.await(2,TimeUnit.SECONDS))
            owner.requestClose();assertTrue(socket.outputRevoked())
            val close=async(Dispatchers.IO){owner.settleResources()}
            withTimeout(2000){while(!socket.rawCloseConfirmed())yield()}
            assertFalse(close.isCompleted);assertEquals(0,script.closes.get())
            try{output.write(2);fail("Later output passed revoke")}catch(_:IOException){}
            release.countDown();call.await();assertEquals(CustodianResourceSettlement.RESOURCES_CONFIRMED,close.await())
            assertEquals(1,successful.get());assertEquals(1,script.closes.get())
        }
    }
    @Test fun actualAliasedSessionClosesOnceAndPostCloseFailureCannotNoopUpgrade()=runBlocking {
        val owner=CustodianOwnedResources();owner.socket{Socket()};owner.client{client()}
        ActualSession().use{script->owner.session{script.actual};owner.subsystem{script.actual as Session.Subsystem};script.failAfterClose=true
            assertEquals(CustodianResourceSettlement.HELD,owner.settleResources());assertFalse(script.channel.isOpen);assertEquals(1,script.closes.get())
            script.failAfterClose=false;assertEquals(CustodianResourceSettlement.HELD,owner.settleResources());assertEquals(1,script.closes.get())
        }
    }
    @Test fun selfRetirementRefusesBeforeWaitAndLateCapturedSocketIsActuallyClosed()=runBlocking {
        val owner=CustodianOwnedResources();assertEquals(CustodianResourceSettlement.HELD,owner.call{runBlocking(NonCancellable){owner.settleResources()}})
        assertFalse(owner.inspect().closing)
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val actual=Socket()
        val allocating=async(Dispatchers.IO){owner.socket{entered.countDown();check(release.await(3,TimeUnit.SECONDS));actual}}
        assertTrue(entered.await(2,TimeUnit.SECONDS));val closing=async(Dispatchers.IO){owner.settleResources()}
        withTimeout(2000){while(!owner.inspect().closing)yield()};assertFalse(closing.isCompleted);release.countDown();assertSame(actual,allocating.await())
        assertEquals(CustodianResourceSettlement.RESOURCES_CONFIRMED,closing.await());assertEquals(1,actual.attempts.get());assertTrue(actual.outputRevoked())
    }
}
