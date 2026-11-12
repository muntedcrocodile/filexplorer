// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import net.schmizz.sshj.DefaultSecurityProviderConfig
import net.schmizz.sshj.common.LoggerFactory
import net.schmizz.sshj.connection.Connection
import net.schmizz.sshj.connection.channel.AbstractChannel
import net.schmizz.sshj.connection.channel.ChannelOutputStream
import net.schmizz.sshj.connection.channel.Window
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.transport.Transport
import net.schmizz.sshj.transport.TransportException
import org.junit.Assert.*
import org.junit.Test
import org.slf4j.helpers.NOPLogger
import java.io.*
import java.lang.reflect.Proxy
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** No network/fixture/authentication proof. Actual native close + actual SSHJ channel
 * buffering/monitor paths, public interface doubles for the surrounding SSH transport. */
class SftpOwnedIoTest {
    private fun profile(): SftpProfile {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { it.writeInt(11);it.writeBytes("ssh-ed25519");it.writeInt(32);it.write(ByteArray(32)) }
        val key = SftpHostKey.fromOpenSshPublicKey("ssh-ed25519 " + Base64.getEncoder().encodeToString(bytes.toByteArray()))
        return SftpProfile(RemoteEndpoint(EndpointId("owned-script-only"),RemoteProtocol.SFTP,"example.invalid",22),
            "fixture",listOf(key),SftpCredentials { error("Must not acquire credentials") },1000)
    }
    private open class TestSocket(private val fault: String? = null): OwnedSshSocket() {
        val attempts = AtomicInteger();val writes = AtomicInteger()
        override fun nativeOutputStream() = object: OutputStream() {
            override fun write(value: Int) { writes.incrementAndGet() }
            override fun write(bytes: ByteArray,offset: Int,length: Int) { writes.incrementAndGet() }
        }
        override fun closeNativeSocket() {
            attempts.incrementAndGet()
            if(fault=="before")throw IOException("Test before native close")
            super.closeNativeSocket()
            if(fault=="after")throw IOException("Test after native close")
        }
        fun fixtureTeardown() = super.closeNativeSocket()
    }
    private suspend fun until(predicate: () -> Boolean) = withTimeout(3000) { while(!predicate())delay(5) }
    private fun refused(action: () -> Unit) { try { action();fail("Expected refusal") } catch(_: IOException) {} }

    @Test fun nativeCloseFailureBeforeOrAfterIsHeldAndCallbackOwnsActualConnectionOutsideLocks() = runBlocking<Unit> {
        for(fault in listOf("before","after")) {
            val socket=TestSocket(fault);val releases=AtomicInteger();val notices=AtomicInteger()
            lateinit var custody:SftpOwnedCustody
            custody=SftpOwnedCustody(1,{socket}) { actual, facts ->
                // A different thread would deadlock if any registry/state lock were held.
                val owned=CompletableFuture.supplyAsync { custody.connections().single() to actual.closeDisposition() }.get(1,TimeUnit.SECONDS)
                assertSame(actual,owned.first);assertEquals(SftpLocalDisposition.Phase.HELD,facts.phase)
                notices.incrementAndGet()
            }
            try {
                val c=SftpConnection.owned(profile(),{releases.incrementAndGet()},custody)
                assertSame(c,custody.connections().single())
                val result=withTimeout(3000){c.awaitLocalRetirement()}
                assertFalse(result.retired);assertEquals(OwnedSshSocket.RawClose.FAILED,result.rawClose)
                assertEquals(0,result.admittedCalls);assertFalse(result.cleanupComplete)
                assertEquals(fault=="after",socket.isClosed);assertTrue(socket.outputRevoked())
                c.close();assertEquals(result,c.awaitLocalRetirement())
                assertEquals(1,socket.attempts.get());assertEquals(0,releases.get());assertEquals(1,notices.get())
                assertSame(c,custody.connections().single())
                refused { SftpConnection.owned(profile(),{},custody) }
            } finally { socket.fixtureTeardown() }
        }
    }
    @Test fun reservesCapacityBeforeSocketAllocationAndOnlyActuallyRetiredMemberFreesIt() = runBlocking<Unit> {
        val allocations=AtomicInteger();val custody=SftpOwnedCustody(1,{allocations.incrementAndGet();TestSocket()},{_,_->})
        val first=SftpConnection.owned(profile(),{},custody)
        refused { SftpConnection.owned(profile(),{},custody) }
        assertEquals(1,allocations.get());assertEquals(1,custody.reservedCount())
        assertTrue(withTimeout(3000){first.awaitLocalRetirement()}.retired)
        assertTrue(custody.connections().isEmpty())
        val next=SftpConnection.owned(profile(),{},custody);assertEquals(2,allocations.get())
        assertTrue(withTimeout(3000){next.awaitLocalRetirement()}.retired)
    }
    @Test fun closeSchedulingAndRawConfirmationDoNotSettleStillRunningCall() = runBlocking<Unit> {
        val socket=TestSocket();val releases=AtomicInteger();val entered=CountDownLatch(1);val proceed=CountDownLatch(1)
        val custody=SftpOwnedCustody(1,{socket},{_,_->});val c=SftpConnection.owned(profile(),{releases.incrementAndGet()},custody)
        val call=async { c.io { entered.countDown();check(proceed.await(4,TimeUnit.SECONDS));17 } }
        try {
            withContext(Dispatchers.IO){check(entered.await(2,TimeUnit.SECONDS))}
            c.close();val awaiting=async { c.awaitLocalRetirement() }
            until { c.closeDisposition().rawClose==OwnedSshSocket.RawClose.CONFIRMED }
            assertEquals(SftpLocalDisposition.Phase.AWAITING_CALLS,c.closeDisposition().phase)
            assertEquals(1,c.closeDisposition().admittedCalls);assertFalse(awaiting.isCompleted)
            assertEquals(0,releases.get());assertSame(c,custody.connections().single())
            try { withTimeout(30){c.awaitLocalRetirement()};fail("Unsettled call") } catch(_:TimeoutCancellationException){}
            assertEquals(1,c.closeDisposition().admittedCalls) // cancelling a waiter cannot cancel custody
            proceed.countDown();assertEquals(17,call.await())
            assertTrue(withTimeout(3000){awaiting.await()}.retired);assertEquals(1,releases.get())
        } finally { proceed.countDown();call.cancelAndJoin();withTimeout(3000){c.awaitLocalRetirement()} }
    }
    @Test fun cancellationRetainsLateOpenAndWaitsForItsActualDisposal() = runBlocking<Unit> {
        for(failDispose in listOf(false,true)) {
            val socket=TestSocket();val releases=AtomicInteger();val closes=AtomicInteger()
            val entered=CountDownLatch(1);val proceed=CountDownLatch(1)
            val custody=SftpOwnedCustody(1,{socket},{_,_->});val c=SftpConnection.owned(profile(),{releases.incrementAndGet()},custody)
            val late=AutoCloseable { closes.incrementAndGet();assertTrue(socket.rawCloseConfirmed());if(failDispose)throw IOException("Test late OPEN close fault") }
            val task=launch { c.io<AutoCloseable> { entered.countDown();check(proceed.await(4,TimeUnit.SECONDS));late } }
            try {
                withContext(Dispatchers.IO){check(entered.await(2,TimeUnit.SECONDS))}
                task.cancelAndJoin();assertEquals(1,c.closeDisposition().admittedCalls)
                val awaiting=async { c.awaitLocalRetirement() }
                until { socket.rawCloseConfirmed() };assertFalse(awaiting.isCompleted)
                assertEquals(0,closes.get());assertEquals(0,releases.get())
                proceed.countDown();val final=withTimeout(3000){awaiting.await()}
                assertEquals(1,closes.get());assertEquals(!failDispose,final.retired)
                assertEquals(if(failDispose)1 else 0,final.heldResults)
                assertEquals(if(failDispose)0 else 1,releases.get())
                assertEquals(if(failDispose)1 else 0,custody.connections().size)
            } finally { proceed.countDown();task.cancelAndJoin();withTimeout(3000){c.awaitLocalRetirement()};socket.fixtureTeardown() }
        }
    }
    @Test fun failedRawCloseDoesNotDisposeLateOpenOrReleaseItsOnlyReference() = runBlocking<Unit> {
        val socket=TestSocket("before");val entered=CountDownLatch(1);val proceed=CountDownLatch(1);val closes=AtomicInteger()
        val custody=SftpOwnedCustody(1,{socket},{_,_->});val c=SftpConnection.owned(profile(),{error("Must hold")},custody)
        val task=launch { c.io<AutoCloseable> { entered.countDown();check(proceed.await(4,TimeUnit.SECONDS));AutoCloseable { closes.incrementAndGet() } } }
        try {
            withContext(Dispatchers.IO){check(entered.await(2,TimeUnit.SECONDS))};task.cancelAndJoin()
            until { socket.rawCloseState()==OwnedSshSocket.RawClose.FAILED }
            proceed.countDown();val result=withTimeout(3000){c.awaitLocalRetirement()}
            assertEquals(0,closes.get());assertEquals(1,result.heldResults);assertFalse(result.retired)
            assertSame(c,custody.connections().single());assertEquals(1,socket.attempts.get())
        } finally { proceed.countDown();task.cancelAndJoin();socket.fixtureTeardown() }
    }
    @Test fun queuedCallCapacityAndKnownServerStatusPreserveNormalUse() = runBlocking<Unit> {
        val custody=SftpOwnedCustody();val c=SftpConnection.owned(profile(),{},custody)
        val proceed=CountDownLatch(1)
        val calls=List(SftpOwnedState.MAX_CALLS) { async(start=CoroutineStart.UNDISPATCHED) { c.io { check(proceed.await(5,TimeUnit.SECONDS));it } } }
        try {
            assertEquals(SftpOwnedState.MAX_CALLS,c.closeDisposition().admittedCalls)
            try { c.io { error("Must refuse before action") };fail("Capacity") } catch(_:SftpIoException){}
            assertFalse(c.isClosed);proceed.countDown();assertEquals((0 until SftpOwnedState.MAX_CALLS).toList(),calls.awaitAll())
            try { c.io { throw SFTPException(Response.StatusCode.NO_SUCH_FILE,"Scripted absent") };fail("Status") } catch(e:SftpIoException){assertEquals(FailureCode.NOT_FOUND,e.failure.code)}
            assertFalse(c.isClosed);assertEquals(23,c.io { 23 })
        } finally { proceed.countDown();calls.forEach{it.cancelAndJoin()};assertTrue(withTimeout(3000){c.awaitLocalRetirement()}.retired) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> proxy(type:Class<T>,handler:(String,Array<out Any?>?)->Any?):T =
        Proxy.newProxyInstance(type.classLoader,arrayOf(type)){_,method,args->handler(method.name,args)} as T

    @Test fun actualSshjBufferedFailureRevokesInsideOriginalMonitorBeforePeerCloseCanFlush() = runBlocking<Unit> {
        val socket=TestSocket("before");val raw=socket.getOutputStream();val transCalls=AtomicInteger()
        val failureReached=CountDownLatch(1);val allowFailure=CountDownLatch(1);val peerStarted=CountDownLatch(1)
        lateinit var original:ChannelOutputStream
        val logger=object:LoggerFactory { override fun getLogger(name:String)=NOPLogger.NOP_LOGGER;override fun getLogger(clazz:Class<*>)=NOPLogger.NOP_LOGGER }
        val config=DefaultSecurityProviderConfig().also{it.loggerFactory=logger}
        val transport=proxy(Transport::class.java){name,args->when(name){
            "getConfig"->config
            "write"->{
                val call=transCalls.incrementAndGet()
                if(call==1) {
                    assertTrue(Thread.holdsLock(original))
                    raw.write(byteArrayOf(1,2,3)) // modeled original raw write; no encoder/network here
                    failureReached.countDown();check(allowFailure.await(3,TimeUnit.SECONDS))
                    throw TransportException("Scripted UNKNOWN after write, before channel buffer reset")
                }
                // A later direct SSHJ close tries its retained buffer: output MUST be revoked.
                assertTrue(socket.outputRevoked());raw.write(byteArrayOf(4));0L
            }
            else->error("Unexpected Transport method $name")
        }}
        val connection=proxy(Connection::class.java){name,_->when(name){
            "getTransport"->transport;"getWindowSize"->65536L;"getMaxPacketSize"->32768
            "getTimeoutMs"->1000;"nextID"->1;else->error("Unexpected Connection method $name")
        }}
        val channel=object:AbstractChannel(connection,"session") { override fun isOpen()=true }
        original=ChannelOutputStream(channel,transport,Window.Remote(65536,32768,1000,logger))
        val owned=ownedSftpOutput(original,socket)
        val custody=SftpOwnedCustody(1,{socket},{_,_->});val c=SftpConnection.owned(profile(),{error("Must hold")},custody)
        val pool=Executors.newSingleThreadExecutor()
        val writing=async { try { c.io(mutation=true) { owned.write(byteArrayOf(8,9));owned.flush() };fail("Flush fault") } catch(e:SftpIoException){assertEquals(FailureCode.AMBIGUOUS_OUTCOME,e.failure.code)} }
        try {
            withContext(Dispatchers.IO){check(failureReached.await(2,TimeUnit.SECONDS))}
            val peer=pool.submit { peerStarted.countDown();runCatching { original.close() } }
            withContext(Dispatchers.IO){check(peerStarted.await(1,TimeUnit.SECONDS))}
            assertFalse(peer.isDone);allowFailure.countDown();writing.await()
            withContext(Dispatchers.IO){peer.get(2,TimeUnit.SECONDS)}
            assertTrue(transCalls.get()>=2);assertEquals(1,socket.writes.get())
            val final=withTimeout(3000){c.awaitLocalRetirement()}
            assertFalse(final.retired);assertFalse(final.cleanupComplete);assertSame(c,custody.connections().single())
            assertEquals(1,socket.attempts.get());assertEquals(1,socket.writes.get())
        } finally { allowFailure.countDown();writing.cancelAndJoin();pool.shutdownNow();socket.fixtureTeardown() }
    }
    @Test fun defaultLegacyHasNoOwnedRetirementAuthority() {
        val legacy=SftpConnection(profile(),{})
        try { legacy.closeDisposition();fail("Legacy cannot mint owned retirement") } catch(_:IllegalStateException){}
        legacy.close()
    }

    @Test fun failedPreflightKeepsActualConnectionAndCallbackFailureCannotEraseIt() = runBlocking<Unit> {
        val socket=TestSocket("before");val notices=AtomicInteger()
        val custody=SftpOwnedCustody(1,{socket},{_,_->notices.incrementAndGet();throw IOException("Test diagnostic failure")})
        val c=SftpConnection.owned(profile(),{error("Must hold actual connection")},custody)
        try {
            try { c.io { assertSame(c,custody.connections().single());throw IOException("Scripted preflight failure") };fail("Failure") }
            catch(_:SftpIoException){}
            val final=withTimeout(3000){c.awaitLocalRetirement()}
            assertFalse(final.retired);assertSame(c,custody.connections().single());assertEquals(1,notices.get())
            assertEquals(1,socket.attempts.get())
        } finally { socket.fixtureTeardown() }
    }

    @Test fun unusedReservationRetiresWhenSocketAllocationFailsWithoutAllocatingAConnection() {
        val custody=SftpOwnedCustody(1,{throw IOException("Scripted allocation refusal")},{_,_->error("No actual connection")})
        repeat(2) { refused { SftpConnection.owned(profile(),{},custody) };assertEquals(0,custody.reservedCount()) }
    }

    @Test fun alreadyRequestedCloseStillSettlesWhenConstructionSubsequentlyFails() = runBlocking<Unit> {
        val socket=TestSocket();val state=SftpOwnedState(socket);val retired=AtomicInteger()
        state.requestClose();until { socket.rawCloseConfirmed() }
        state.constructionFailed({error("Confirmed local construction retirement")},{retired.incrementAndGet()})
        assertTrue(withTimeout(3000){state.awaitRetirement()}.retired)
        assertEquals(1,retired.get());assertEquals(1,socket.attempts.get())
    }

    @Test fun actualBackgroundWriteAndFlushAreCountedUntilTheirNativeDelegateReturns() = runBlocking<Unit> {
        for(fault in listOf(null,"before")) for(flush in listOf(false,true)) {
            val entered=CountDownLatch(1);val proceed=CountDownLatch(1);val releases=AtomicInteger()
            val socket=object:TestSocket(fault){
                override fun nativeOutputStream()=object:OutputStream(){
                    override fun write(value:Int){entered.countDown();check(proceed.await(4,TimeUnit.SECONDS))}
                    override fun flush(){entered.countDown();check(proceed.await(4,TimeUnit.SECONDS))}
                }
            }
            val out=socket.getOutputStream();val custody=SftpOwnedCustody(1,{socket},{_,_->})
            val c=SftpConnection.owned(profile(),{releases.incrementAndGet()},custody)
            val pool=Executors.newSingleThreadExecutor()
            val original=pool.submit { if(flush)out.flush() else out.write(1) } // outside registered c.io
            try {
                withContext(Dispatchers.IO){check(entered.await(2,TimeUnit.SECONDS))}
                assertEquals(1,socket.nativeOutputCalls())
                c.close();val awaiting=async { c.awaitLocalRetirement() }
                until { socket.rawCloseState() in setOf(OwnedSshSocket.RawClose.CONFIRMED,OwnedSshSocket.RawClose.FAILED) }
                assertEquals(0,c.closeDisposition().admittedCalls);assertEquals(1,c.closeDisposition().nativeOutputCalls)
                assertFalse(awaiting.isCompleted);assertEquals(0,releases.get());assertSame(c,custody.connections().single())
                refused { out.write(2) };refused { out.flush() };assertEquals(1,socket.nativeOutputCalls())
                proceed.countDown();withContext(Dispatchers.IO){original.get(2,TimeUnit.SECONDS)}
                val final=withTimeout(3000){awaiting.await()}
                assertEquals(fault==null,final.retired);assertEquals(0,final.nativeOutputCalls)
                assertEquals(if(fault==null)1 else 0,releases.get());assertEquals(fault==null,final.cleanupComplete)
            } finally { proceed.countDown();pool.shutdownNow();withTimeout(3000){c.awaitLocalRetirement()};socket.fixtureTeardown() }
        }
    }

    @Test fun awaitIncludesActualLateResourceDisposalAndReleaseCallbackSettlement() = runBlocking<Unit> {
        val socket=TestSocket();val opened=CountDownLatch(1);val allowOpen=CountDownLatch(1)
        val disposing=CountDownLatch(1);val allowDispose=CountDownLatch(1)
        val releasing=CountDownLatch(1);val allowRelease=CountDownLatch(1)
        val custody=SftpOwnedCustody(1,{socket},{_,_->})
        val c=SftpConnection.owned(profile(),{releasing.countDown();check(allowRelease.await(4,TimeUnit.SECONDS))},custody)
        val task=launch { c.io<AutoCloseable> { opened.countDown();check(allowOpen.await(4,TimeUnit.SECONDS))
            AutoCloseable { disposing.countDown();check(allowDispose.await(4,TimeUnit.SECONDS)) } } }
        try {
            withContext(Dispatchers.IO){check(opened.await(2,TimeUnit.SECONDS))};task.cancelAndJoin()
            val awaiting=async { c.awaitLocalRetirement() };allowOpen.countDown()
            withContext(Dispatchers.IO){check(disposing.await(2,TimeUnit.SECONDS))}
            assertFalse(awaiting.isCompleted);assertSame(c,custody.connections().single());assertEquals(1,c.closeDisposition().heldResults)
            allowDispose.countDown();withContext(Dispatchers.IO){check(releasing.await(2,TimeUnit.SECONDS))}
            assertFalse(awaiting.isCompleted);assertSame(c,custody.connections().single())
            allowRelease.countDown();assertTrue(withTimeout(3000){awaiting.await()}.retired)
            assertTrue(custody.connections().isEmpty())
        } finally { allowOpen.countDown();allowDispose.countDown();allowRelease.countDown();task.cancelAndJoin();withTimeout(3000){c.awaitLocalRetirement()} }
    }
}
