// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import kotlinx.coroutines.*
import net.schmizz.sshj.common.LoggerFactory
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.connection.channel.direct.SessionFactory
import org.junit.Assert.*
import org.junit.Test
import org.slf4j.helpers.NOPLogger
import java.io.*
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Actual ledger, unconnected socket, SSHJ engine/PacketReader. Public interface scripted
 * boundary for channels; not SSH authentication or network protocol evidence. */
class SftpOwnedResourcesTest {
    private open class Raw(private val fault: Boolean = false): OwnedSshSocket() {
        override fun closeNativeSocket() { if (fault) throw IOException("Raw fault"); super.closeNativeSocket() }
        fun teardown() = super.closeNativeSocket()
    }
    private val logger = object: LoggerFactory {
        override fun getLogger(name: String) = NOPLogger.NOP_LOGGER
        override fun getLogger(clazz: Class<*>) = NOPLogger.NOP_LOGGER
    }
    private class Input(private val block: Boolean, private val ignoreInterrupt: Boolean = true): InputStream() {
        private val version = byteArrayOf(0,0,0,5,2,0,0,0,3)
        private var index = 0
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val returned = CountDownLatch(1)
        override fun read(): Int {
            if (index < version.size) return version[index++].toInt() and 255
            if (block) {
                entered.countDown()
                while (true) { try { check(release.await(5,TimeUnit.SECONDS)); break } catch (_: InterruptedException) { if (!ignoreInterrupt) break } }
            }
            returned.countDown()
            return -1
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (index < version.size) {
                val n = minOf(len, version.size - index); version.copyInto(b,off,index,index+n); index += n; return n
            }
            return read()
        }
    }
    private data class Channel(val factory: SessionFactory, val session: Session, val closes: AtomicInteger)
    private fun channel(input: InputStream = ByteArrayInputStream(byteArrayOf()), getterFault: Boolean = false,
        closeFault: Boolean = false, closeAction: () -> Unit = {}): Channel {
        val closes = AtomicInteger()
        lateinit var actual: Any
        actual = Proxy.newProxyInstance(Session::class.java.classLoader,
            arrayOf(Session::class.java, Session.Subsystem::class.java)) { _, method, _ -> when(method.name) {
                "startSubsystem" -> actual
                "getLoggerFactory" -> logger
                "getOutputStream" -> if (getterFault) throw IOException("Output getter fault") else ByteArrayOutputStream()
                "getInputStream" -> input
                "close" -> { closes.incrementAndGet(); closeAction(); if (closeFault) throw IOException("After channel close fault"); null }
                "getRemoteCharset" -> Charsets.UTF_8
                "toString" -> "Scripted channel"
                else -> error("Unexpected session method ${method.name}")
            } }
        val factory = Proxy.newProxyInstance(SessionFactory::class.java.classLoader, arrayOf(SessionFactory::class.java)) { _, method, _ ->
            when(method.name) { "startSession" -> actual; "getRemoteSocketAddress" -> InetSocketAddress("127.0.0.1",22)
                else -> error("Unexpected factory method ${method.name}") }
        } as SessionFactory
        return Channel(factory, actual as Session, closes)
    }
    @Test fun earlyWrapperCloseRevokesAndSignalsActualOwnerWithoutDisposingUnderTheCallerLock() = runBlocking<Unit> {
        val socket = Raw(); val ledger = SftpOwnedResources(socket); val ch = channel()
        val state = SftpOwnedState(socket, ledger)
        val factory = ownedSftpSessions(ch.factory, socket, ledger)
        val sub = factory.startSession().startSubsystem("sftp")
        state.configured({}, {}, {})
        val entered = CountDownLatch(1); val proceed = CountDownLatch(1)
        val call = async(Dispatchers.IO) { state.call { entered.countDown(); check(proceed.await(4, TimeUnit.SECONDS)) } }
        try {
            withContext(Dispatchers.IO) { check(entered.await(2, TimeUnit.SECONDS)) }
            // Models a public SSHJ wrapper close outside c.io / while a library lock is held.
            synchronized(sub) { try { sub.close(); fail("Early close must refuse disposal") } catch (_: IOException) {} }
            assertTrue("Early library cleanup must revoke before returning", socket.outputRevoked())
            withTimeout(3000) { while (!socket.rawCloseConfirmed()) delay(5) }
            assertEquals(0, ch.closes.get()); assertFalse(call.isCompleted)
            proceed.countDown(); call.await()
            assertTrue(withTimeout(3000) { state.awaitRetirement() }.retired)
            assertEquals(1, ch.closes.get())
        } finally {
            proceed.countDown(); call.join()
            withTimeout(3000) { state.awaitRetirement() }
            socket.teardown()
        }
    }
    @Test fun sharedActualSessionSubsystemIdentityClosesOnceAndFutureAllocationRefuses() {
        val socket = Raw(); val ledger = SftpOwnedResources(socket); val ch = channel()
        try {
            val factory = ownedSftpSessions(ch.factory,socket,ledger)
            val s = factory.startSession(); val sub = s.startSubsystem("sftp")
            try { sub.close(); fail("Early cleanup") } catch (_: IOException) {}
            assertEquals(0,ch.closes.get())
            socket.close(); ledger.closeAll(); ledger.closeAll()
            assertEquals(1,ch.closes.get())
            try { ledger.session { error("Must not allocate") }; fail("Fenced") } catch (_: IOException) {}
        } finally { socket.teardown() }
    }
    @Test fun getterFaultCapturesActualSubAndOpaqueEngineBeforeFailure() {
        val socket = Raw(); val ledger = SftpOwnedResources(socket); val ch = channel(getterFault=true)
        try {
            try { ledger.engine { OwnedSftpEngine(ownedSftpSessions(ch.factory,socket,ledger),ledger) }; fail("Getter") }
            catch (primary: Exception) { assertSame(primary,ledger.primaryFailure()) }
            assertEquals(3,ledger.facts().slots); assertEquals(1,ledger.facts().unknown)
            socket.close()
            repeat(2) { try { ledger.closeAll(); fail("Opaque constructor unknown") } catch (_: IOException) {} }
            assertEquals(1,ch.closes.get())
        } finally { socket.teardown() }
    }
    @Test fun opaqueAllocatorKeepsSameCancellationAndOtherActualResourceStillCloses() {
        val socket = Raw(); val ledger = SftpOwnedResources(socket); val ch = channel()
        try {
            ledger.session { ch.session }
            val original = CancellationException("Original allocation cancellation")
            try { ledger.subsystem { throw original }; fail("Cancellation") } catch (caught: CancellationException) { assertSame(original,caught) }
            assertSame(original,ledger.primaryFailure()); socket.close()
            try { ledger.closeAll(); fail("Opaque") } catch (_: IOException) {}
            assertEquals(1,ch.closes.get()); assertEquals(1,ledger.facts().unknown)
        } finally { socket.teardown() }
    }
    @Test fun rawFaultPreventsAnyBufferedLibraryCleanupAndNoopCannotUpgrade() {
        val socket = Raw(true); val ledger = SftpOwnedResources(socket); val ch = channel()
        try {
            ledger.session { ch.session }
            repeat(2) {
                try { socket.close() } catch (_: IOException) {}
                try { ledger.closeAll(); fail("Unconfirmed raw") } catch (_: IllegalStateException) {}
            }
            assertEquals(0,ch.closes.get()); assertTrue(socket.outputRevoked())
        } finally { socket.teardown() }
    }
    @Test fun throwingCompositeCloseStillJoinsReaderAndOtherEntriesNeverRetry() {
        val socket = Raw(); val ledger = SftpOwnedResources(socket); val ch = channel(closeFault=true)
        try {
            ledger.engine { OwnedSftpEngine(ownedSftpSessions(ch.factory,socket,ledger),ledger) }
            socket.close()
            repeat(2) { try { ledger.closeAll(); fail("Close fault") } catch (_: IOException) {} }
            assertEquals(1,ch.closes.get()); assertTrue(ledger.facts().unknown >= 2)
        } finally { socket.teardown() }
    }
    @Test fun actualStartedReaderMustJoinAndInitCannotRestartAfterCloseFence() = runBlocking<Unit> {
        for (blocked in listOf(false,true)) {
            val input = Input(blocked); val socket = Raw(); val ledger = SftpOwnedResources(socket); val ch = channel(input)
            val engine = ledger.engine { OwnedSftpEngine(ownedSftpSessions(ch.factory,socket,ledger),ledger) }
            try {
                engine.init()
                if (blocked) withContext(Dispatchers.IO) { check(input.entered.await(2,TimeUnit.SECONDS)) }
                socket.close()
                if (blocked) {
                    try { ledger.closeAll(); fail("Actual reader still blocked") } catch (_: IOException) {}
                    input.release.countDown()
                    try { ledger.closeAll(); fail("No upgrade after join timeout") } catch (_: IOException) {}
                } else ledger.closeAll()
                try { engine.init(); fail("Future init") } catch (_: IllegalStateException) {}
                assertEquals(1,ch.closes.get())
            } finally {
                input.release.countDown()
                if (blocked) withContext(Dispatchers.IO) { check(input.returned.await(2,TimeUnit.SECONDS)) }
                engine.settleReaderAfterFence() // actual fixture thread joined; ledger UNKNOWN remains unchanged
                socket.teardown()
            }
        }
    }
    @Test fun allocationProducerMustSettleAndLaterCaptureCannotEraseFirstCloseFailure() {
        val socket = Raw(); val ledger = SftpOwnedResources(socket); val ch = channel()
        val entered = CountDownLatch(1); val proceed = CountDownLatch(1)
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val producer = executor.submit<Session> { ledger.session { entered.countDown(); check(proceed.await(3,TimeUnit.SECONDS)); ch.session } }
        try {
            check(entered.await(2,TimeUnit.SECONDS)); socket.close()
            try { ledger.closeAll(); fail("Producer unsettled") } catch (_: IOException) {}
            assertEquals(0,ch.closes.get())
            proceed.countDown(); assertSame(ch.session,producer.get(2,TimeUnit.SECONDS))
            repeat(2) { try { ledger.closeAll(); fail("First failure sticky") } catch (_: IOException) {} }
            assertEquals(1,ch.closes.get())
        } finally { proceed.countDown(); executor.shutdown(); check(executor.awaitTermination(3,TimeUnit.SECONDS)); socket.teardown() }
    }
    @Test fun revokedUnknownOutputCannotBeNewlyWrittenByLaterResourceCleanup() {
        val nativeWrites = AtomicInteger()
        val socket = object: Raw() {
            override fun nativeOutputStream() = object: OutputStream() {
                override fun write(value: Int) { nativeWrites.incrementAndGet(); throw IOException("Original UNKNOWN write") }
            }
        }
        val output = socket.getOutputStream(); val ledger = SftpOwnedResources(socket)
        val ch = channel(closeAction = { output.write(2) })
        try {
            ledger.session { ch.session }
            try { output.write(1); fail("Original write") } catch (_: IOException) {}
            assertTrue(socket.outputRevoked()); assertEquals(1,nativeWrites.get())
            try { ledger.closeAll(); fail("Raw unconfirmed") } catch (_: IllegalStateException) {}
            assertEquals(0,ch.closes.get())
            socket.close()
            repeat(2) { try { ledger.closeAll(); fail("Cleanup output revoked") } catch (_: IOException) {} }
            assertEquals(1,nativeWrites.get()); assertEquals(1,ch.closes.get())
        } finally { socket.teardown() }
    }
    @Test fun newModeNativeBackgroundLeaseMustSettleBeforeAnyResourceCleanup() = runBlocking<Unit> {
        val entered = CountDownLatch(1); val proceed = CountDownLatch(1)
        val socket = object: Raw() {
            override fun nativeOutputStream() = object: OutputStream() {
                override fun write(value: Int) { entered.countDown(); check(proceed.await(4,TimeUnit.SECONDS)) }
            }
        }
        val ledger = SftpOwnedResources(socket); val ch = channel(); ledger.session { ch.session }
        val state = SftpOwnedState(socket,ledger); state.configured({}, {}, {})
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val output = socket.getOutputStream(); val writing = executor.submit { output.write(1) }
        try {
            withContext(Dispatchers.IO) { check(entered.await(2,TimeUnit.SECONDS)) }
            val waiting = async { state.awaitRetirement() }
            withTimeout(3000) { while (!socket.rawCloseConfirmed()) delay(5) }
            assertEquals(0,ch.closes.get()); assertFalse(waiting.isCompleted)
            proceed.countDown(); withContext(Dispatchers.IO) { writing.get(2,TimeUnit.SECONDS) }
            assertTrue(withTimeout(3000) { waiting.await() }.retired); assertEquals(1,ch.closes.get())
        } finally { proceed.countDown(); executor.shutdown(); check(executor.awaitTermination(3,TimeUnit.SECONDS)); socket.teardown() }
    }

    @Test fun actualReaderInterruptedAndJoinedEvenWhenSubCloseThrowsBeforeEngineInterrupt() = runBlocking<Unit> {
        val input = Input(true,false); val socket = Raw(); val ledger = SftpOwnedResources(socket)
        val ch = channel(input,closeFault=true)
        val engine = ledger.engine { OwnedSftpEngine(ownedSftpSessions(ch.factory,socket,ledger),ledger) }
        try {
            engine.init(); withContext(Dispatchers.IO) { check(input.entered.await(2,TimeUnit.SECONDS)) }
            socket.close()
            try { ledger.closeAll(); fail("Sub close failure") } catch (_: IOException) {}
            check(input.returned.await(1,TimeUnit.SECONDS)) // actual interrupt reached the real reader's blocking input
            assertEquals(1,ch.closes.get())
            try { engine.init(); fail("Fenced") } catch (_: IllegalStateException) {}
        } finally { input.release.countDown(); engine.settleReaderAfterFence(); socket.teardown() }
    }
    @Test fun actualSshClientCapturedBeforeLaterFaultAndItsOwnerCloseAttemptIsSticky() = runBlocking<Unit> {
        for (closeFault in listOf(false,true)) {
            val socket = Raw(); val ledger = SftpOwnedResources(socket); val closes = AtomicInteger()
            val state = SftpOwnedState(socket,ledger)
            val actual = object: net.schmizz.sshj.SSHClient(net.schmizz.sshj.DefaultSecurityProviderConfig().also { it.loggerFactory = logger }) {
                override fun close() { closes.incrementAndGet(); super.close(); if (closeFault) throw IOException("After real SSHClient close") }
            }
            try {
                assertSame(actual,ledger.ssh { actual })
                val original = CancellationException("Later setter/callback fault")
                // Actual object already retained before a later callback/getter can throw.
                try { throw original } catch (caught: CancellationException) { assertSame(original,caught); state.constructionFailed({}, {}) }
                val result = withTimeout(3000) { state.awaitRetirement() }
                assertEquals(!closeFault,result.retired); assertEquals(1,closes.get())
                state.requestClose(); state.awaitRetirement(); assertEquals(1,closes.get())
            } finally { socket.teardown() }
        }
    }

}
