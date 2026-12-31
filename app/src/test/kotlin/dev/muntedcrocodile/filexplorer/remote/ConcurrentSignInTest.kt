// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.jobs.ForegroundSession
import dev.muntedcrocodile.filexplorer.jobs.InvalidCheckpoint
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.JobForeground
import dev.muntedcrocodile.filexplorer.jobs.JobJournal
import dev.muntedcrocodile.filexplorer.jobs.JobKind
import dev.muntedcrocodile.filexplorer.jobs.JobQueue
import dev.muntedcrocodile.filexplorer.jobs.JobStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Sign-ins to one connection that start together, as from a folder, a terminal and a job. */
class ConcurrentSignInTest {
    @get:Rule val temp = TemporaryFolder()
    private val key = TrustedHostKey("ssh-ed25519", "first")
    private val profile = Connection("a", Protocol.SFTP, "server", "host", username = "me", hostKey = key)
    private val store by lazy { ConnectionStore(temp.root, temp.root, null).also { it.save(profile) } }
    private val creds by lazy { InteractiveCredentials(store) }
    private val current get() = store.get("a")!!

    // The server.
    @Volatile private var serverKey = key
    @Volatile private var afterPassword: () -> Unit = {}
    private val sent = CopyOnWriteArrayList<String>()
    private val open = AtomicInteger()
    private val arrived = AtomicInteger()

    @After fun nothingIsLeft() {
        LocalNetwork.missing = { false }
        RemotePrompts.pending.value.forEach { RemotePrompts.answer(it.id, PromptAnswer.Cancel) }
        await("turns left") { store.signIns.count == 0 && RemotePrompts.pending.value.isEmpty() }
    }

    /** Asks and answers in the order of the real protocols: server key, password, up to three attempts. */
    private fun login(c: Connection, from: RemoteCredentials = creds) = from.signIn(c) { login ->
        arrived.incrementAndGet()
        open.incrementAndGet()
        try {
            if (c.hostKey != serverKey) throw FsException(FsError.AUTH, "The server's identity has changed")
            var attempt = 0
            while (true) {
                val password = login.password(c, retry = attempt > 0)
                sent += password
                afterPassword()
                if (password == "right") break
                login.rejected(c, password = true)
                if (++attempt == 3) throw FsException(FsError.AUTH, "Not accepted")
            }
            login.authenticated(c)
        } finally {
            open.decrementAndGet()
        }
    }

    private inner class SignIn(c: Connection = current) {
        val scope = RemoteCancellation()
        private val result = CompletableFuture<Throwable?>()
        val thread = thread { result.complete(runCatching { scope.run { login(c) } }.exceptionOrNull()) }
        val done get() = result.isDone
        fun failure(): Throwable? = result.get(10, TimeUnit.SECONDS)
        fun succeeds() = failure()?.let { throw AssertionError("Sign-in failed", it) }
    }

    private fun await(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            assertTrue(what, System.nanoTime() < end)
            Thread.sleep(5)
        }
    }

    private val seen = mutableSetOf<Long>()
    /** The next question. There is never a second one beside it. */
    private fun question(): RemotePrompt {
        await("no question") { RemotePrompts.pending.value.any { it.id !in seen } }
        return RemotePrompts.pending.value.single().also { seen += it.id }
    }
    private fun type(text: String) = RemotePrompts.answer(question().id, PromptAnswer.Text(text, false))
    private fun noMoreQuestions(count: Int) {
        assertTrue(RemotePrompts.pending.value.isEmpty())
        assertEquals(count, seen.size)
    }

    /** One that asks and [others] that wait for it. While they wait only the first has a connection. */
    private fun together(others: Int = 1): List<SignIn> {
        val first = SignIn()
        await("no question") { RemotePrompts.pending.value.isNotEmpty() }
        val rest = List(others) { SignIn() }
        await("others did not get to the password") { arrived.get() == others + 1 }
        await("a waiting sign-in keeps its connection") { open.get() == 1 }
        return listOf(first) + rest
    }

    @Test fun oneAnswerSignsEveryoneIn() {
        val all = together(3)
        type("right")
        all.forEach { it.succeeds() }
        assertEquals(List(4) { "right" }, sent)
        noMoreQuestions(1)
        assertEquals(Secrets("right"), store.secrets("a"))
    }

    @Test fun aWrongPasswordIsSentOnce() {
        val all = together(2)
        type("wrong")
        assertTrue((question() as RemotePrompt.Password).retry)
        seen.clear()
        type("right")
        all.forEach { it.succeeds() }
        assertEquals(listOf("wrong", "right", "right", "right"), sent)
        noMoreQuestions(1)
    }

    @Test fun whenTheFirstGivesUpTheOthersEndWithItsReason() {
        val all = together(2)
        repeat(3) { type("wrong") }
        for (one in all) assertEquals("Not accepted", one.failure()?.message)
        assertEquals(3, sent.size)
        noMoreQuestions(3)
        assertTrue(store.secrets("a").isEmpty)
    }

    @Test fun cancellingOrIgnoringTheQuestionEndsEveryone() {
        for (answer in listOf(PromptAnswer.Cancel, PromptAnswer.TimedOut)) {
            arrived.set(0)
            seen.clear()
            val all = together(2)
            RemotePrompts.answer(question().id, answer)
            for (one in all) {
                val failure = one.failure() as FsException
                assertEquals(FsError.AUTH, failure.error)
                assertEquals(answer == PromptAnswer.Cancel, isSignInCancelled(failure))
                // What a tab shows, and what a job that pauses shows.
                val timeout = answer == PromptAnswer.TimedOut
                assertEquals(if (timeout) "server: Sign-in was not answered in time. Try again." else null, openProblem(current, failure)?.text)
                assertEquals(if (timeout) "Nobody answered the sign-in question in time. Choose Resume to be asked again."
                    else "Sign-in was cancelled. Choose Resume to sign in.", (failure.cause as InvalidCheckpoint).prompt)
            }
            noMoreQuestions(1)
        }
        assertTrue(sent.isEmpty())
    }

    private fun blocked() = LocalNetwork.blocked(current, FsException(FsError.DISCONNECTED, "No answer", LocalNetworkBlocked(null)))!!

    /** Android refused the connection. Nobody refused the sign-in. */
    @Test fun aBlockedConnectionDoesNotEndTheOthers() {
        LocalNetwork.missing = { true }
        val (first, second) = together()
        afterPassword = { afterPassword = {}; throw blocked() }
        type("right")
        val failure = first.failure() as FsException
        assertTrue("${failure.cause}", failure.cause is LocalNetworkPause)
        assertFalse(isSignInCancelled(failure))
        type("right") // the second one was not ended and has its own turn now
        second.succeeds()
        noMoreQuestions(2)
        assertEquals(listOf("right", "right"), sent)
    }

    @Test fun twoBlockedSignInsBothNameThePermission() {
        LocalNetwork.missing = { true }
        val (first, second) = together()
        afterPassword = { throw blocked() }
        type("right")
        type("right")
        for (one in listOf(first, second)) {
            val failure = one.failure() as FsException
            assertTrue("${failure.cause}", failure.cause is LocalNetworkPause)
            assertEquals(FsError.DISCONNECTED, failure.error)
        }
    }

    /** It waits for Resume without the turn, so a folder can sign in meanwhile. */
    @Test fun aBlockedJobNeverWaitsInsideItsSignIn() {
        LocalNetwork.missing = { true }
        val job = RemoteCancellation().apply { hold = { true } }
        val failure = assertThrows(FsException::class.java) {
            job.run {
                LocalNetwork.connecting(current) {
                    login(current, object : RemoteCredentials by creds {
                        override fun forAttempt() = object : RemoteCredentials by creds.forAttempt() {
                            override fun password(c: Connection, retry: Boolean): String {
                                if (LocalNetwork.waited(c, blocked())) throw AssertionError("Waited with the turn")
                                throw blocked()
                            }
                        }
                    })
                }
            }
        }
        assertTrue(failure.cause is LocalNetworkPause)
        assertEquals(0, job.holds)
    }

    /** A failed look at a server is often tolerated, and the operation then tries the next thing there. */
    @Test fun anOperationThatWaitedInVainAsksNothingLater() {
        val first = SignIn()
        val prompt = question()
        val scope = RemoteCancellation()
        val results = CompletableFuture<List<Throwable?>>()
        thread { results.complete(scope.run { List(3) { runCatching { login(current) }.exceptionOrNull() } }) }
        await("the other did not wait") { arrived.get() == 2 && open.get() == 1 }
        RemotePrompts.answer(prompt.id, PromptAnswer.Cancel)
        assertTrue(isSignInCancelled(first.failure()!!))
        for (failure in results.get(10, TimeUnit.SECONDS)) assertTrue("$failure", failure?.cause is SignInGivenUp)
        noMoreQuestions(1)
        // It may still use what another operation has signed in with.
        val later = SignIn()
        type("right")
        later.succeeds()
        scope.run { login(current) }
        noMoreQuestions(2)
    }

    @Test fun aStoredPasswordThatNoLongerWorksIsSentOnce() {
        store.remember("a", Secrets("old"))
        val all = together(2)
        type("right")
        all.forEach { it.succeeds() }
        assertEquals(listOf("old", "right", "right", "right"), sent)
        noMoreQuestions(1)
    }

    @Test fun aWaitingSignInCanStopAloneAndAtOnce() {
        val (first, cancelled, interrupted) = together(2)
        cancelled.scope.cancel()
        interrupted.thread.interrupt()
        assertTrue(cancelled.failure() is java.util.concurrent.CancellationException)
        assertTrue(isSignInCancelled(interrupted.failure()!!))
        assertFalse(first.done)
        type("right")
        first.succeeds()
        noMoreQuestions(1)
    }

    /** A closed tab, a closed terminal, a lost connection and an error in the app. */
    @Test fun withoutAVerdictExactlyOneOfTheOthersAsksNext() {
        val ways = listOf<(SignIn) -> Unit>(
            { it.scope.cancel() },
            { it.thread.interrupt() },
            { afterPassword = { afterPassword = {}; throw IOException("lost") }; type("right") },
            { afterPassword = { afterPassword = {}; throw IllegalStateException("unexpected") }; type("right") },
        )
        for (end in ways) {
            arrived.set(0)
            seen.clear()
            store.forget("a", password = true)
            val all = together(3)
            seen += RemotePrompts.pending.value.single().id.takeIf { end === ways[0] || end === ways[1] } ?: -1
            end(all[0])
            assertTrue(all[0].failure() != null)
            await("the others did not start again") { arrived.get() == 7 && open.get() == 1 }
            type("right")
            all.drop(1).forEach { it.succeeds() }
            assertTrue(RemotePrompts.pending.value.isEmpty())
        }
    }

    @Test fun anEditOrDeletionDuringTheWaitRefusesTheOldAnswer() {
        val changes = listOf<() -> Unit>(
            { store.save(current.copy(host = "other")) },
            { store.save(current.copy(username = "you")) },
            { store.save(current, Secrets("typed in the editor")) },
            { store.save(current.copy(label = "Remember off", saveSecrets = false)) },
            { store.delete("a") },
            { store.delete("a"); store.save(profile) },
        )
        for (change in changes) {
            store.delete("a")
            store.save(profile)
            arrived.set(0)
            sent.clear()
            val (first, waiting) = together()
            change()
            type("right")
            assertEquals(FsError.AUTH, (first.failure() as FsException).error)
            assertEquals(FsError.AUTH, (waiting.failure() as FsException).error)
            assertEquals("only the one that asked may send it", listOf("right"), sent)
            assertFalse(store.get("a") != null && store.secrets("a").password == "right")
            assertTrue(RemotePrompts.pending.value.isEmpty())
        }
    }

    @Test fun aServerKeyThatChangedDuringTheWaitNeverGetsThePassword() {
        val (first, waiting) = together()
        serverKey = key.copy(fingerprint = "second")
        type("right")
        first.succeeds()
        assertEquals("The server's identity has changed", waiting.failure()?.message)
        assertEquals(listOf("right"), sent)
        noMoreQuestions(1)
    }

    @Test fun anotherConnectionDoesNotWait() {
        store.save(profile.copy(id = "b"), Secrets("right"))
        val (first, _) = together()
        SignIn(store.get("b")!!).succeeds()
        assertFalse(first.done)
        type("right")
    }

    @Test fun keyAndPassphraseAreAskedOnce() {
        val waiting = AtomicInteger()
        fun signIn() = CompletableFuture.supplyAsync {
            creds.signIn(current) {
                waiting.incrementAndGet()
                val secrets = it.privateKey(current, false) to it.passphrase(current, false)
                it.authenticated(current)
                secrets
            }
        }
        val both = List(2) { signIn() }
        await("both started") { waiting.get() == 2 }
        assertTrue(question() is RemotePrompt.PrivateKey)
        RemotePrompts.answer(RemotePrompts.pending.value.single().id, PromptAnswer.Text("key", false))
        type("phrase")
        for (one in both) assertEquals("key" to "phrase", one.get(10, TimeUnit.SECONDS))
        noMoreQuestions(2)
    }

    @Test fun aDeclinedServerKeyIsAskedOnce() {
        store.save(profile.copy(host = "new", hostKey = null))
        val c = current
        val entered = AtomicInteger()
        val answers = List(3) { CompletableFuture<Any?>() }
        val threads = answers.map { thread { entered.incrementAndGet(); it.complete(runCatching { creds.trustNewHostKey(c, key) }.let { r -> r.exceptionOrNull() ?: r.getOrNull() }) } }
        val prompt = question()
        await("others did not wait") { entered.get() == 3 && threads.count { it.state == Thread.State.TIMED_WAITING } == 2 }
        RemotePrompts.answer(prompt.id, PromptAnswer.Cancel)
        // The one that asked is refused. The others learn why, and a job pauses on that cause.
        val results = answers.map { it.get(10, TimeUnit.SECONDS) }
        assertEquals(listOf<Any?>(false), results.filter { it !is FsException })
        for (failure in results.filterIsInstance<FsException>()) assertEquals(
            "You did not trust the server's identity, so the connection was not made. Choose Resume to check the key again.",
            (failure.cause as SignInGivenUp).prompt)
        noMoreQuestions(1)
        assertEquals(0, RemotePrompts.trustGateCount)
        // A later try asks again.
        val later = CompletableFuture.supplyAsync { creds.trustNewHostKey(c, key) }
        RemotePrompts.answer(question().id, PromptAnswer.Accept)
        assertTrue(later.get(10, TimeUnit.SECONDS))
    }

    /** A WebDAV server with a public top folder checks the password only later. */
    @Test fun aLateSignInMayBringTheSamePasswordButNoOther() {
        val began = store.snapshot(current)
        store.accept(current, began.revision, began.edit, Secrets("same"), Secrets())
        val stored = store.snapshot(current)
        store.accept(current, began.revision, began.edit, Secrets("same"), Secrets())
        assertEquals(stored, store.snapshot(current))
        assertThrows(FsException::class.java) { store.accept(current, began.revision, began.edit, Secrets("other"), Secrets()) }
        store.forget("a", password = true)
        assertThrows(FsException::class.java) { store.accept(current, began.revision, began.edit, Secrets("same"), Secrets()) }
        assertNull(store.secrets("a").password)
    }

    /** The question was the tab's. The job had done nothing wrong, so it can go on later. */
    @Test fun aJobWaitsForATabAndPausesIfTheTabGivesUp() = runBlocking {
        val owner = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, LinkedBlockingQueue(), ThreadPoolExecutor.DiscardPolicy())
        val foreground = object : JobForeground {
            override fun start(session: ForegroundSession) { session.promoted() }
            override fun stop(session: ForegroundSession) {}
        }
        val kind = object : JobKind {
            override val kind = "test"
            override suspend fun run(spec: JSONObject, ctx: JobContext) = login(current)
        }
        val journal = JobJournal(temp.newFolder())
        val queue = JobQueue({ journal }, mapOf("test" to kind), foreground, { error("No Android context") }, owner).also { it.start() }
        suspend fun ends(id: String, status: JobStatus) = withTimeout(20_000) {
            queue.jobs.first { all -> all.any { it.id == id && (it.status.finished || it.status == status) && it.status != JobStatus.RUNNING } }
                .single { it.id == id }.also { assertEquals("${it.current}", status, it.status) }
        }
        try {
            val tab = SignIn()
            await("no question") { RemotePrompts.pending.value.isNotEmpty() }
            val id = queue.submit("test", "Job", JSONObject())
            await("the job did not wait") { arrived.get() == 2 && open.get() == 1 }
            RemotePrompts.answer(question().id, PromptAnswer.Cancel)
            assertTrue(isSignInCancelled(tab.failure()!!))
            assertEquals("Sign-in was cancelled. Choose Resume to sign in.", ends(id, JobStatus.PAUSED).current)
            noMoreQuestions(1)
            queue.resume(id)
            type("right")
            ends(id, JobStatus.COMPLETED)

            // Pausing a job that waits leaves the question of the tab alone.
            store.forget("a", password = true)
            arrived.set(0)
            val other = SignIn()
            await("no question") { RemotePrompts.pending.value.isNotEmpty() }
            val paused = queue.submit("test", "Job", JSONObject())
            await("the job did not wait") { arrived.get() == 2 && open.get() == 1 }
            queue.pause(paused)
            ends(paused, JobStatus.PAUSED)
            assertFalse(other.done)
            type("right")
            other.succeeds()
            queue.resume(paused)
            ends(paused, JobStatus.COMPLETED)
            noMoreQuestions(3)
        } finally {
            owner.shutdown()
        }
    }
}
