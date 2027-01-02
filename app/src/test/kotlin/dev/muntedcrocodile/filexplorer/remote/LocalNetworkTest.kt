// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.ForegroundSession
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.JobForeground
import dev.muntedcrocodile.filexplorer.jobs.JobJournal
import dev.muntedcrocodile.filexplorer.jobs.JobKind
import dev.muntedcrocodile.filexplorer.jobs.JobQueue
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import dev.muntedcrocodile.filexplorer.ops.Noted
import dev.muntedcrocodile.filexplorer.ops.pasteProblem
import dev.muntedcrocodile.filexplorer.workspace.TransferDefaults
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LocalNetworkTest {
    @get:Rule val folder = TemporaryFolder()
    private val lan = InetAddress.getByName("192.168.1.20")
    private val conn = Connection("lan", Protocol.SFTP, "server", "192.168.1.20", username = "me")
    private val root = Location.Remote(conn.id, "/", conn.address, conn.fingerprint)

    private val profiles = listOf(conn, conn.copy(protocol = Protocol.SMB, share = "data"),
        conn.copy(protocol = Protocol.WEBDAV, port = 443))

    private class FixedLogin : NoSignIn() {
        var asked = 0
        override fun secret(c: Connection, kind: SecretKind, retry: Boolean): String {
            check(kind == SecretKind.PASSWORD)
            return "pw${++asked}"
        }
        override fun rejected(c: Connection, kind: SecretKind) = Unit
        override fun trustNewHostKey(c: Connection, key: TrustedHostKey) = false
    }

    @Before fun homeNetwork() {
        LocalNetwork.missing = { true }
        LocalNetwork.defaultNetwork = home
        LocalNetwork.nearby = { false }
    }

    @After fun reset() {
        LocalNetwork.missing = { false }
        LocalNetwork.defaultNetwork = { emptyList() }
        LocalNetwork.nearby = { false }
        LocalNetwork.hosts.set(0)
        LocalNetwork.question.value?.answer?.complete(false)
    }

    /** The phone's Wi-Fi, which is also its default network. */
    private val home = { listOf(ip("192.168.1.7") to 24, ip("fe80::7") to 64, ip("2001:db8:1::7") to 64) }
    private fun ip(address: String) = InetAddress.getByName(address)
    private fun blockedAt(address: InetAddress) = FsException(FsError.DISCONNECTED, "Cannot reach it",
        LocalNetwork.failure(address, SocketTimeoutException("connect timed out")))

    @Test fun manifestDeclaresThePermissionWhileTheAppTargetsAndroid17() {
        val target = Regex("""targetSdk = (\d+)""").find(File("build.gradle.kts").readText())!!.groupValues[1].toInt()
        val declared = "android:name=\"${LocalNetwork.PERMISSION}\"" in File("src/main/AndroidManifest.xml").readText()
        assertTrue("Declare ${LocalNetwork.PERMISSION} for targetSdk $target", target < 37 || declared)
    }

    @Test fun permissionIsNeededOnlyOnAndroid17WithAMatchingTarget() {
        assertTrue(LocalNetwork.needed(device = 37, target = 37) { false })
        assertFalse(LocalNetwork.needed(device = 37, target = 37) { true })
        assertFalse(LocalNetwork.needed(device = 37, target = 36) { error("Not asked") })
        for (device in 35..36) assertFalse(LocalNetwork.needed(device, target = 37) { error("Not asked") })
    }

    @Test fun addressesAreSortedByWhatAndroidDocuments() {
        for (a in listOf("192.168.1.20", "192.168.1.254", "fe80::1", "2001:db8:1::5"))
            assertEquals(a, LocalNetwork.Reach.LOCAL, LocalNetwork.reach(ip(a)))
        // Listed ranges that a VPN or another route may serve.
        for (a in listOf("10.0.0.1", "172.16.0.1", "172.31.255.254", "192.168.2.1", "100.64.0.1", "100.127.255.254", "fd12::1", "fc00::1",
            "169.254.3.4", "224.0.0.251", "ff02::fb"))
            assertEquals(a, LocalNetwork.Reach.PERHAPS, LocalNetwork.reach(ip(a)))
        for (a in listOf("127.0.0.1", "127.8.8.8", "::1", "8.8.8.8", "172.32.0.1", "100.63.255.255", "100.128.0.1", "192.169.0.1", "2001:db8::1"))
            assertEquals(a, LocalNetwork.Reach.ELSEWHERE, LocalNetwork.reach(ip(a)))
        // Android counts every directly connected IPv6 network, but of IPv4 only the ranges above.
        LocalNetwork.defaultNetwork = { listOf(ip("8.8.8.1") to 24, ip("192.169.0.7") to 16) }
        LocalNetwork.nearby = { true }
        for (a in listOf("8.8.8.8", "192.169.0.1", "127.0.0.1"))
            assertEquals(a, LocalNetwork.Reach.ELSEWHERE, LocalNetwork.reach(ip(a)))
    }

    /** The Wi-Fi is up and has the same range, but the phone's traffic goes another way, or nobody knows which. */
    @Test fun onlyTheDefaultNetworkMakesAnAddressCertain() {
        LocalNetwork.nearby = { true }
        for (ranges in listOf(emptyList(), listOf(ip("10.20.0.3") to 30))) {
            LocalNetwork.defaultNetwork = { ranges }
            for (a in listOf(lan, ip("fe80::1"), ip("2001:db8:1::5")))
                assertEquals("$a", LocalNetwork.Reach.PERHAPS, LocalNetwork.reach(a))
            val pause = LocalNetwork.blocked(conn, blockedAt(lan))!!.cause as LocalNetworkPause
            assertFalse(pause.certain)
        }
        LocalNetwork.defaultNetwork = home
        assertEquals(LocalNetwork.Reach.LOCAL, LocalNetwork.reach(lan))
        assertTrue((LocalNetwork.blocked(conn, blockedAt(lan))!!.cause as LocalNetworkPause).certain)
    }

    @Test fun aCertainAddressIsRefusedAtOnce() {
        val e = assertThrows(LocalNetworkBlocked::class.java) { LocalNetworkSocket().use { it.connect(InetSocketAddress(lan, 9), 5000) } }
        assertNull("Refused before any packet", e.cause)
    }

    @Test fun prefixesCompareBitByBit() {
        assertTrue(LocalNetwork.samePrefix(ip("10.1.2.3"), ip("10.1.3.200"), 23))
        assertFalse(LocalNetwork.samePrefix(ip("10.1.2.3"), ip("10.1.3.200"), 24))
        assertTrue(LocalNetwork.samePrefix(ip("2001:db8::1"), ip("2001:db8::ffff"), 64))
        assertFalse(LocalNetwork.samePrefix(ip("10.1.2.3"), ip("2001:db8::1"), 8))
        assertFalse(LocalNetwork.samePrefix(ip("10.1.2.3"), ip("8.8.8.8"), 0))
    }

    @Test fun onlyABlockLikeFailureOfALocalAddressIsExplained() {
        val timeout = SocketTimeoutException("connect timed out")
        val denied = ConnectException("connect failed: EPERM (Operation not permitted)")
        val refused = ConnectException("connect failed: ECONNREFUSED (Connection refused)")
        for (a in listOf("192.168.1.20", "100.64.0.1", "10.0.0.1")) {
            assertTrue(LocalNetwork.failure(ip(a), timeout) is LocalNetworkBlocked)
            assertTrue(LocalNetwork.failure(ip(a), denied) is LocalNetworkBlocked)
            assertSame(refused, LocalNetwork.failure(ip(a), refused))
        }
        assertSame(timeout, LocalNetwork.failure(ip("8.8.8.8"), timeout))
        assertSame(timeout, LocalNetwork.failure(ip("127.0.0.1"), timeout))
        LocalNetwork.missing = { false }
        assertSame(timeout, LocalNetwork.failure(lan, timeout))
    }

    @Test fun loopbackConnectsWithoutThePermission() {
        ServerSocket(0, 1, ip("127.0.0.1")).use { server ->
            LocalNetworkSocket().use { it.connect(InetSocketAddress("127.0.0.1", server.localPort), 5000) }
        }
    }

    @Test fun everyConnectionToALocalServerSaysWhatIsMissing() {
        for (c in profiles) {
            val pool = SessionPool({ c }, FixedLogin(), scheduleReaper = false)
            try {
                val e = assertThrows(FsException::class.java) {
                    pool.use(Location.Remote(c.id, "/", c.address, c.fingerprint)) {}
                }
                assertEquals(LocalNetwork.refusedText(c.host), e.userMessage)
                assertEquals(FsError.DISCONNECTED, e.error)
            } finally { pool.shutdown() }
        }
        assertNull(LocalNetwork.question.value)
    }

    @Test fun aTerminalSaysWhatIsMissingAndNeverAsks() {
        LocalNetwork.hosts.set(1)
        val ssh = SshShellTransport(conn.id, null, conn.fingerprint, { conn }, { FixedLogin() })
        val e = assertThrows(FsException::class.java) { ssh.start(80, 24, { _, _ -> }, {}) }
        assertEquals(LocalNetwork.refusedText(conn.host), e.userMessage)
        assertNull(LocalNetwork.question.value)
    }

    private val missing = "FileXplorer could not reach ${conn.host}. It is not allowed to connect to devices on your local network."
    private val inConnections = "$missing Open or test the connection again to allow it."

    /** Each place names what asks there. */
    @Test fun theMessageNamesAWayThatAsks() {
        val sure = blockedAt(lan).let { LocalNetwork.blocked(conn, it)!! }
        assertEquals("Paused. $missing Choose Resume to allow it and go on.", (sure.cause as LocalNetworkPause).prompt)
        assertEquals("$missing Choose Retry to allow it.", LocalNetwork.inTab(sure).userMessage)
        assertSame(sure.cause, LocalNetwork.inTab(sure).cause)
        assertTrue(sure.userMessage, "open the server from Connections" in sure.userMessage)

        // Resume and Retry ask only for an address that is certainly local.
        val perhaps = LocalNetwork.blocked(conn, FsException(FsError.DISCONNECTED, "No answer.", LocalNetworkBlocked(null, certain = false)))!!
        assertTrue("Open the server from Connections" in (perhaps.cause as LocalNetworkPause).prompt)
        assertSame(perhaps, LocalNetwork.inTab(perhaps))
        val other = FsException(FsError.IO, "Other")
        assertSame(other, LocalNetwork.inTab(other))
    }

    @Test fun openingAnyProtocolForTheUserAsks() = runBlocking<Unit> {
        LocalNetwork.hosts.set(1)
        for (c in profiles) {
            val login = FixedLogin()
            val pool = SessionPool({ c }, login, scheduleReaper = false)
            try {
                val result = async(Dispatchers.IO) { runCatching { LocalNetwork.asking { pool.openSession(c) } } }
                withTimeout(10_000) {
                    LocalNetwork.question.first { it != null }!!.answer.complete(false)
                    assertEquals(inConnections, (result.await().exceptionOrNull() as FsException).userMessage)
                    LocalNetwork.question.first { it == null }
                }
                assertTrue("${c.protocol}", login.asked <= 1)
            } finally { pool.shutdown() }
        }
    }

    @Test fun anUnresolvedLocalNameIsExplained() {
        val e = FsException(FsError.DISCONNECTED, "Cannot find the server", UnknownHostException("nas.local"))
        assertEquals(LocalNetwork.refusedText("nas.local"), LocalNetwork.blocked(conn.copy(host = "nas.local"), e)?.userMessage)
        assertNull(LocalNetwork.blocked(conn.copy(host = "example.org"), e))
        LocalNetwork.missing = { false }
        assertNull(LocalNetwork.blocked(conn.copy(host = "nas.local"), e))
    }

    @Test fun aBlockBehindAnotherFailedRouteIsFound() {
        val first = IOException("first route")
        first.addSuppressed(ConnectException("second route").apply { initCause(LocalNetworkBlocked(null)) })
        assertEquals(LocalNetwork.refusedText(conn.host),
            LocalNetwork.blocked(conn, FsException(FsError.DISCONNECTED, "failed", first))?.userMessage)
    }

    @Test fun oneCertainBlockKeepsTheReasonOfAnotherAddress() {
        val first = LocalNetworkBlocked(null, certain = false)
        first.addSuppressed(LocalNetworkBlocked(null))
        val e = LocalNetwork.blocked(conn, FsException(FsError.DISCONNECTED, "The server may be off.", first))!!
        assertEquals(LocalNetwork.refusedText(conn.host, "The server may be off."), e.userMessage)
    }

    @Test fun pasteSaysThatTheServerIsBlockedAndNotThatItIsReadOnly() {
        val pool = SessionPool({ conn }, FixedLogin(), scheduleReaper = false)
        try {
            val item = Entry(Location.Local("/folder/a.txt"), "a.txt", EntryType.FILE)
            val note = Noted("id", cut = false, listOf(item), Location.Local("/folder"), "tab", TransferDefaults())
            val capabilities = RemoteFileSystem(pool).capabilities(root)
            assertFalse(capabilities.write)
            assertEquals(LocalNetwork.refusedText(conn.host), pasteProblem(note, root, capabilities) { true })
        } finally {
            pool.shutdown()
        }
    }

    @Test fun aCertificateErrorIsKeptWhenAnotherAddressWasBlocked() {
        val refused = IOException("certificate")
        refused.addSuppressed(LocalNetworkBlocked(null))
        assertNull(LocalNetwork.blocked(conn, FsException(FsError.AUTH, "The certificate is not trusted.", refused)))
    }

    @Test fun aTimeoutThatMayHaveAnotherReasonIsNotBlamedOnThePermission() {
        val remote = conn.copy(host = "10.8.0.5")
        val off = LocalNetwork.failure(ip(remote.host), SocketTimeoutException("connect timed out"))
        val e = LocalNetwork.blocked(remote, Ssh.networkError(remote, off))!!
        assertTrue(e.userMessage, e.userMessage.startsWith("Cannot reach 10.8.0.5 on port 22. The server may be off or blocked."))
        assertTrue(e.userMessage, "may also need your permission" in e.userMessage)
        val pause = e.cause as LocalNetworkPause
        assertTrue(pause.prompt, "The server may be off or blocked." in pause.prompt)
        assertSame("Explained once", e, LocalNetwork.blocked(remote, e))
    }

    @Test fun androidsAnswerIsReadWithItsContext() {
        fun reply(granted: Boolean?, before: Boolean, after: Boolean) =
            LocalNetwork.reply(if (granted == null) emptyMap() else mapOf(LocalNetwork.PERMISSION to granted), before, after)
        assertEquals(LocalNetwork.Reply.ALLOWED, reply(true, before = false, after = false))
        assertEquals("First refusal", LocalNetwork.Reply.REFUSED, reply(false, before = false, after = true))
        assertEquals("Last refusal", LocalNetwork.Reply.REFUSED, reply(false, before = true, after = false))
        assertEquals("Android showed nothing", LocalNetwork.Reply.SILENT, reply(false, before = false, after = false))
        assertEquals(LocalNetwork.Reply.INTERRUPTED, reply(null, before = false, after = false))
    }

    @Test fun aLateAnswerNeverRefusesTheNextQuestion() {
        val first = LocalNetwork.Question("first")
        val second = LocalNetwork.Question("second")
        val requests = AndroidRequests()
        assertTrue(requests.launch(first))
        assertFalse("Android is asking already", requests.launch(first))
        assertTrue("The first one was cancelled", requests.launch(second))
        // Android interrupts the second request while the first is still open.
        requests.answered(LocalNetwork.Reply.INTERRUPTED)
        assertTrue(requests.launch(second))
        assertNull(requests.answered(LocalNetwork.Reply.REFUSED))
        assertTrue(requests.launch(second))
        assertSame(second, requests.answered(LocalNetwork.Reply.REFUSED))
    }

    @Test fun allowingItConnectsAgainAndRefusingItExplains() = runBlocking<Unit> {
        LocalNetwork.hosts.set(1)
        for (allow in listOf(true, false)) {
            var attempts = 0
            val result = async(Dispatchers.IO) {
                runCatching {
                    LocalNetwork.asking {
                        LocalNetwork.connecting(conn) { if (attempts++ == 0) throw blockedAt(lan) else "connected" }
                    }
                }
            }
            withTimeout(5000) {
                val question = LocalNetwork.question.first { it != null }!!
                assertEquals(conn.host, question.server)
                question.answer.complete(allow)
                val outcome = result.await()
                if (allow) assertEquals("connected", outcome.getOrThrow())
                else assertEquals(inConnections, (outcome.exceptionOrNull() as FsException).userMessage)
                LocalNetwork.question.first { it == null }
            }
            assertEquals(if (allow) 2 else 1, attempts)
        }
    }

    @Test fun nothingAsksUnlessTheUserIsConnecting() {
        LocalNetwork.hosts.set(1)
        // Jobs, restored tabs and thumbnails never call asking.
        assertThrows(FsException::class.java) { LocalNetwork.connecting<Unit>(conn) { throw blockedAt(lan) } }
        assertNull(LocalNetwork.question.value)
        val public = FsException(FsError.DISCONNECTED, "timeout", SocketTimeoutException())
        assertSame(public, assertThrows(FsException::class.java) {
            LocalNetwork.asking { LocalNetwork.connecting<Unit>(conn.copy(host = "8.8.8.8")) { throw public } }
        })
        assertNull(LocalNetwork.question.value)
        // Without the dialog on screen nobody could answer.
        LocalNetwork.hosts.set(0)
        assertThrows(FsException::class.java) {
            LocalNetwork.asking { LocalNetwork.connecting<Unit>(conn) { throw blockedAt(lan) } }
        }
        assertNull(LocalNetwork.question.value)
    }

    @Test fun resumeAsksOnlyForTheServerThatTheJobWaitsFor() = runBlocking<Unit> {
        val far = conn.copy(id = "far", host = "files.example.org")
        val other = conn.copy(id = "other", host = "printer.local")
        val servers = listOf(far, other, conn)
        val waits = LocalNetwork.pausedText(conn.host)
        // Without a screen to ask on, the job goes on and pauses again by itself.
        assertTrue(LocalNetwork.mayResume(waits, servers))
        LocalNetwork.hosts.set(1)
        // Not paused for the permission: its work on a local server may be done already.
        for (text in listOf(null, "Paused", "file.txt", LocalNetwork.pausedText(conn.host, "The server may be off.")))
            assertTrue(LocalNetwork.mayResume(text, servers))
        assertNull(LocalNetwork.question.value)
        suspend fun answer(allow: Boolean, text: String) = coroutineScope {
            val result = async { LocalNetwork.mayResume(text, servers) }
            withTimeout(5000) {
                val question = LocalNetwork.question.first { it != null }!!
                assertEquals(conn.host, question.server)
                // Another tap meanwhile gets no second question, and its job stays paused.
                assertFalse(LocalNetwork.mayResume(LocalNetwork.pausedText(other.host), servers))
                assertSame(question, LocalNetwork.question.value)
                if (allow) LocalNetwork.missing = { false }
                question.answer.complete(allow)
                result.await()
            }
        }
        assertFalse(answer(false, waits))
        assertNull(LocalNetwork.question.value)
        assertTrue(answer(true, "$waits Could not restore /folder."))
        assertTrue(LocalNetwork.mayResume(waits, servers))
    }

    @Test fun aTappedTabAsksOnlyIfTheServerIsCertainlyLocal() = runBlocking<Unit> {
        LocalNetwork.hosts.set(1)
        withContext(Dispatchers.IO + LocalNetwork.tapped()) {
            // It may also be behind a VPN or off.
            val e = assertThrows(FsException::class.java) { LocalNetwork.connecting<Unit>(conn) { throw blockedAt(ip("10.0.0.1")) } }
            assertTrue(e.userMessage, "may also need your permission" in e.userMessage)
        }
        val asked = async(Dispatchers.IO + LocalNetwork.tapped()) {
            var attempts = 0
            LocalNetwork.connecting(conn) { if (attempts++ == 0) throw blockedAt(lan) else "connected" }
        }
        withTimeout(5000) {
            LocalNetwork.question.first { it != null }!!.answer.complete(true)
            assertEquals("connected", asked.await())
        }
        // Neither this thread nor the pool's threads keep the mark.
        for (context in listOf(Dispatchers.IO, Dispatchers.Default)) withContext(context) {
            assertThrows(FsException::class.java) { LocalNetwork.connecting<Unit>(conn) { throw blockedAt(lan) } }
        }
        assertNull(LocalNetwork.question.value)
    }

    @Test fun cancellingTheConnectionRemovesTheQuestion() = runBlocking<Unit> {
        LocalNetwork.hosts.set(1)
        val job = launch(Dispatchers.IO) {
            withRemoteCancellation {
                LocalNetwork.asking { LocalNetwork.connecting<Unit>(conn) { throw blockedAt(lan) } }
            }
        }
        withTimeout(5000) {
            LocalNetwork.question.first { it != null }
            job.cancelAndJoin()
        }
        assertNull(LocalNetwork.question.value)
    }

    @Test fun aBackgroundJobPausesWithTheMessageAndResumes() = runBlocking<Unit> {
        val owner = Executors.newSingleThreadExecutor()
        val foreground = object : JobForeground {
            override fun start(session: ForegroundSession) = session.promoted()
            override fun stop(session: ForegroundSession) = Unit
        }
        val credentials = InteractiveCredentials(ConnectionStore(folder.root, folder.root, null))
        val sockets = SessionPool({ conn }, credentials, scheduleReaper = false)
        // Nothing answers at the address, so an allowed connection ends here.
        val pool = SessionPool({ conn }, credentials, scheduleReaper = false,
            opener = { if (LocalNetwork.missing()) sockets.openSession(it) else throw FsException(FsError.NOT_FOUND, "Reached") })
        val runs = AtomicInteger()
        val kind = object : JobKind {
            override val kind = "test"
            override suspend fun run(spec: JSONObject, ctx: JobContext) {
                runs.incrementAndGet()
                assertEquals("Reached", runCatching { pool.use(root) {} }.exceptionOrNull()?.message)
            }
        }
        try {
            val queue = JobQueue({ JobJournal(folder.newFolder("jobs")) }, mapOf("test" to kind), foreground, owner) { true }
            queue.start()
            withTimeout(10_000) {
                val id = queue.submit("test", "Job", JSONObject())
                val paused = queue.jobs.first { list -> list.any { it.id == id && it.status == JobStatus.PAUSED } }.single()
                assertEquals(LocalNetwork.pausedText(conn.host), paused.current)
                assertTrue(paused.results.isEmpty())
                LocalNetwork.missing = { false }
                queue.resume(id)
                queue.jobs.first { list -> list.any { it.id == id && it.status == JobStatus.COMPLETED } }
                assertEquals("It goes on and does not start over", 1, runs.get())
            }
        } finally {
            pool.shutdown()
            sockets.shutdown()
            owner.shutdown()
            assertTrue(owner.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun aPasswordTypedBeforeTheQuestionIsNotAskedTwice() {
        val login = OneAttempt(FixedLogin())
        assertEquals("pw1", login.forAttempt().secret(conn, SecretKind.PASSWORD, retry = false))
        assertEquals("pw1", login.forAttempt().secret(conn, SecretKind.PASSWORD, retry = false))
        assertEquals("pw2", login.secret(conn, SecretKind.PASSWORD, retry = true))
    }

    @Test fun aTypedPasswordIsOnlyRememberedAsThePassword() {
        var asked = 0
        val login = OneAttempt(object : NoSignIn() {
            override fun secret(c: Connection, kind: SecretKind, retry: Boolean) = "$kind ${++asked}"
        })
        fun ask(kind: SecretKind) = login.secret(conn, kind, retry = false)
        assertEquals("PRIVATE_KEY 1", ask(SecretKind.PRIVATE_KEY))
        assertEquals("PASSWORD 2", ask(SecretKind.PASSWORD))
        assertEquals("PRIVATE_KEY 3", ask(SecretKind.PRIVATE_KEY))
        assertEquals("PASSPHRASE 4", ask(SecretKind.PASSPHRASE))
        assertEquals("PASSWORD 2", ask(SecretKind.PASSWORD))
    }
}
