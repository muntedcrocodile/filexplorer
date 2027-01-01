// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.ui.Overlay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class ConnectionsScreenTest {
    @get:Rule val folder = TemporaryFolder()
    /** Lets the store save secrets, so a test can tell that nothing was saved. */
    private val cipher = object : SecretCipher {
        override fun encrypt(plain: ByteArray, aad: ByteArray) = plain
        override fun decrypt(blob: ByteArray, aad: ByteArray?) = blob
    }
    private val store by lazy { ConnectionStore(folder.root, folder.root, cipher) }
    private val pin = TrustedHostKey("ssh-ed25519", "SHA256:abc")
    private val saved = Connection("a", Protocol.SFTP, "Home", "host", port = 2222, username = "me", hostKey = pin)
    private val blank = Connection("b", Protocol.SFTP, "", "")

    @Test fun theSameScreenKeepsTheOriginalConnectionAndUnfinishedFields() {
        val screen = Overlay.Connections()
        val form = ConnectionForm(saved, isNew = false)
        screen.editing.value = form
        form.settings.value = saved.copy(label = "Changed", startPath = "/notes")
        form.port.value = ""
        val reopened = screen.editing.value!!
        assertSame(saved, reopened.initial)
        assertEquals("Changed", reopened.settings.value.label)
        assertEquals("/notes", reopened.settings.value.startPath)
        assertEquals("", reopened.port.value)
        assertNull(Overlay.Connections().editing.value)
        screen.editing.value = ConnectionForm(blank, isNew = true)
        assertEquals("", screen.editing.value!!.port.value)
    }

    // ---- One attempt at a time ----

    @Test fun cancelledAttemptThatEndsLaterReportsNothing() {
        val results = mutableListOf<Result<String>>()
        runBlocking {
            for (fails in listOf(false, true)) {
                val lookup = CompletableDeferred<Unit>()
                val attempt = LatestAttempt(this)
                attempt.start({
                    withContext(NonCancellable) { lookup.await() } // like a name lookup, which cannot be interrupted
                    if (fails) throw FsException(FsError.DISCONNECTED, "closed")
                    "late"
                }) { results += it }
                yield()
                attempt.cancel()
                lookup.complete(Unit)
            }
        }
        assertTrue(results.isEmpty())
    }

    @Test fun nextAttemptReplacesTheRunningOne() {
        val results = mutableListOf<String>()
        var stopped = false
        runBlocking {
            withTimeout(5000) {
                val attempt = LatestAttempt(this)
                attempt.start<String>({ try { awaitCancellation() } finally { stopped = true } }) { results += "first" }
                yield()
                attempt.start({ "second" }) { results += it.getOrThrow() }
            }
        }
        assertTrue(stopped)
        assertEquals(listOf("second"), results)
    }

    @Test fun failureOfTheCurrentAttemptIsReportedOnce() {
        val results = mutableListOf<Result<Unit>>()
        runBlocking { LatestAttempt(this).start<Unit>({ throw FsException(FsError.IO, "x") }) { results += it } }
        assertEquals("x", results.single().exceptionOrNull()?.message)
    }

    @Test fun lateAnswerIsSavedOnlyWhenTheOpenWasNotCancelled() {
        for (cancelled in listOf(true, false)) answerAfter(cancelled)
    }

    private fun answerAfter(cancelled: Boolean) {
        store.save(saved)
        val c = store.get(saved.id)!!
        val login = InteractiveCredentials(store).forAttempt()
        val results = mutableListOf<Result<Unit>>()
        runBlocking {
            val attempt = LatestAttempt(this)
            attempt.start({
                withContext(Dispatchers.IO) {
                    withRemoteCancellation {
                        try {
                            login.password(c, false)
                            login.authenticated(c)
                        } finally {
                            login.ended(c, null)
                        }
                    }
                }
            }) { results += it }
            withTimeout(5000) {
                val prompt = RemotePrompts.pending.first { it.isNotEmpty() }.single()
                if (cancelled) attempt.cancel()
                RemotePrompts.answer(prompt.id, PromptAnswer.Text("late", save = true))
                RemotePrompts.pending.first { it.isEmpty() }
            }
        }
        assertEquals(if (cancelled) 0 else 1, results.size)
        assertEquals(if (cancelled) null else "late", store.secrets(saved.id).password)
        assertEquals(!cancelled, store.get(saved.id)!!.saveSecrets)
    }

    // ---- What to say when a connection did not open ----

    @Test fun cancellingTheSignInQuestionIsNotAnError() {
        store.save(saved)
        val c = store.get(saved.id)!!
        val ask = listOf<(RemoteCredentials) -> String>({ it.password(c, false) }, { it.privateKey(c, false) }, { it.passphrase(c, false) })
        for (question in ask) {
            val error = runBlocking {
                withTimeout(5000) {
                    val reply = async(Dispatchers.IO) { runCatching { InteractiveCredentials(store).signIn(c, question) }.exceptionOrNull() }
                    RemotePrompts.answer(RemotePrompts.pending.first { it.isNotEmpty() }.single().id, PromptAnswer.Cancel)
                    reply.await()
                }
            }
            assertEquals(FsError.AUTH, (error as FsException).error)
            assertNull(openProblem(c, error))
            assertNull(openProblem(c, FsException(FsError.IO, "wrapped", error)))
        }
    }

    @Test fun unansweredQuestionIsNotTheUsersCancel() {
        val prompt = RemotePrompt.Secret(RemotePrompts.nextId(), "Home", saved.address, SecretKind.PASSWORD, "me", retry = false, canSave = true)
        assertEquals(PromptAnswer.TimedOut, RemotePrompts.ask(prompt, timeoutMinutes = 0))
        assertTrue(RemotePrompts.pending.value.isEmpty())
    }

    @Test fun everySignInQuestionTellsATimeoutFromACancel() {
        val timeout = runCatching { PromptAnswer.TimedOut.typed() }.exceptionOrNull() as FsException
        assertEquals("Sign-in was not answered in time. Try again.", timeout.userMessage)
        assertFalse(isSignInCancelled(timeout))
        assertTrue(isSignInCancelled(runCatching { PromptAnswer.Cancel.typed() }.exceptionOrNull()!!))
        assertEquals("x", PromptAnswer.Text("x", save = false).typed().value)
    }

    @Test fun failedOpenNamesTheConnectionAndCanBeRetried() {
        assertEquals(ConnectionProblem("Home: Cannot reach host.", "a"),
            openProblem(saved, FsException(FsError.DISCONNECTED, "Cannot reach host.")))
        assertEquals(ConnectionProblem("Home: The connection was interrupted. Try again.", "a"),
            openProblem(saved, CancellationException("Remote operation cancelled")))
        assertEquals(ConnectionProblem("Home: Could not connect. Check the connection's settings and try again.", "a"),
            openProblem(saved, IOException("EACCES")))
    }

    @Test fun formShowsOwnMessagesButNoSystemText() {
        assertEquals("Enter a name", formProblem(IllegalArgumentException("Enter a name"), "fallback"))
        assertEquals("Storage", formProblem(IllegalStateException("Storage"), "fallback"))
        assertEquals("Cannot unlock", formProblem(FsException(FsError.AUTH, "Cannot unlock"), "fallback"))
        assertEquals("fallback", formProblem(IOException("open failed: ENOSPC"), "fallback"))
        assertEquals("fallback", formProblem(CancellationException("Remote operation cancelled"), "fallback"))
    }

    // ---- Leaving the editor ----

    private val report = Remote.TestReport(true, listOf("Signed in"), null, null)

    /** An editor as it opens. A new connection has no port yet. */
    private fun CoroutineScope.editor(c: Connection, isNew: Boolean = false) =
        ConnectionFields(ConnectionForm(c, isNew), LatestAttempt(this))

    @Test fun untouchedFormClosesAtOnce() = runBlocking {
        assertFalse(editor(blank, isNew = true).changed)
        assertFalse(editor(saved).changed)
    }

    @Test fun anyEditIsWorthAQuestion() = runBlocking {
        val edits = listOf<ConnectionFields.() -> Unit>(
            { c = c.copy(label = "x") }, { c = c.copy(host = "x") }, { c = c.copy(username = "x") }, { c = c.copy(hostKey = null) },
            { c = c.copy(startPath = "/x") }, { c = c.copy(tmuxSession = "x") }, { c = c.copy(saveSecrets = true) },
            { c = c.copy(sftpAuth = SftpAuth.KEY) }, { c = c.copy(protocol = Protocol.WEBDAV) }, { changeEndpoint(saved, port = "") },
            { password = "x" }, { privateKey = "x" }, { passphrase = "x" }, { changeCertificate("not a certificate") },
        )
        edits.forEachIndexed { i, edit -> assertTrue("edit $i", editor(saved).apply(edit).changed) }
        assertTrue(editor(blank, isNew = true).apply { c = c.copy(host = "x") }.changed)
    }

    @Test fun formFillsInThePortAndName() = runBlocking {
        fun filledIn(typed: Connection, port: String) =
            editor(blank, isNew = true).apply { changeEndpoint(typed, port) }.content().connection
        assertEquals(blank.copy(label = "host", host = "host", port = 22), filledIn(blank.copy(host = " host "), ""))
        assertEquals(443, filledIn(blank.copy(protocol = Protocol.WEBDAV), "").port)
        assertEquals(8022, filledIn(blank, "8022").port)
    }

    @Test fun anotherServerClearsSecretsTrustAndCertificateButAnotherCertificateDoesNot() = runBlocking {
        val fields = editor(saved)
        fun type() = with(fields) { password = "a"; privateKey = "b"; passphrase = "c" }
        type()
        val before = fields.revision
        fields.changeCertificate("unfinished")
        assertEquals(Secrets("a", "b", "c"), fields.content().typed)
        assertEquals(pin, fields.c.hostKey)
        assertNotEquals(before, fields.revision)
        fields.changeEndpoint(fields.c.copy(host = "other"))
        assertEquals(Secrets(), fields.content().typed)
        assertNull(fields.c.hostKey)
        assertEquals("", fields.certificate)
        assertTrue(fields.certificateChecked)
        assertEquals("2222", fields.port)
    }

    @Test fun onlyTheServerDecidesWhetherTypedSecretsStay() = runBlocking {
        fun stays(next: Connection, from: String = "2222", to: String = "2222"): Boolean {
            val fields = editor(saved).apply { changeEndpoint(c, from); password = "a"; changeCertificate("unfinished"); changeEndpoint(next, to) }
            assertNull(fields.c.hostKey)
            assertEquals(fields.certificate == "unfinished", fields.password == "a")
            assertEquals(fields.password.isEmpty(), fields.typedRemoved)
            return fields.password == "a"
        }
        for (c in listOf(saved.copy(username = "other"), saved.copy(share = "files"), saved.copy(domain = "WORK"),
            saved.copy(basePath = "/dav"), saved.copy(hostKey = null), saved)) assertTrue(stays(c))
        assertTrue(stays(saved.copy(host = " host ")))
        assertTrue(stays(saved, "", "22"))
        assertFalse(stays(saved.copy(host = "host2")))
        assertFalse(stays(saved.copy(protocol = Protocol.SMB)))
        assertFalse(stays(saved, "2222", "222"))
        assertFalse(stays(saved, "", "2222"))
        // Nothing was typed, so there is nothing to say. What is typed again ends the message.
        assertFalse(editor(saved).apply { changeEndpoint(c.copy(host = "host2")) }.typedRemoved)
        assertFalse(editor(saved).apply { password = "a"; changeEndpoint(c.copy(host = "host2")); password = "b" }.typedRemoved)
    }

    @Test fun anotherTypeKeepsOnlyAPortOfTheUsersOwn() = runBlocking {
        for ((port, kept) in listOf("2222" to "2222", "22" to "", "443" to "", "" to "")) {
            val fields = editor(saved).apply { changeEndpoint(c, port) }
            fields.changeProtocol(Protocol.SMB)
            assertEquals(kept, fields.port)
            assertEquals(Protocol.SMB, fields.c.protocol)
        }
    }

    // ---- Testing ----

    /** Runs a test that ends with [result], after [during]. Returns how often there was something to look at. */
    private suspend fun ConnectionFields.testWith(
        result: Result<Remote.TestReport>, during: ConnectionFields.() -> Unit = {},
    ): Int {
        var looked = 0
        val answer = CompletableDeferred<Unit>()
        startTest({ answer.await(); result.getOrThrow() }) { looked++ }
        yield()
        assertEquals(TestState.Running, testShown)
        during()
        answer.complete(Unit)
        repeat(3) { yield() }
        return looked
    }

    @Test fun resultForChangedSettingsCarriesNoTrust() = runBlocking {
        val trusting = report.copy(acceptedHostKey = pin)
        val untrusted = saved.copy(hostKey = null)
        val kept = editor(untrusted)
        assertEquals(1, kept.testWith(Result.success(trusting)))
        assertEquals(TestState.Done(trusting), kept.testShown)
        assertEquals(pin, kept.c.hostKey)
        for (result in listOf(Result.success(trusting), Result.failure(IOException("x")))) {
            for (change in listOf<ConnectionFields.() -> Unit>({ c = c.copy(startPath = "/x") }, { password = "x" })) {
                val changed = editor(untrusted)
                assertEquals(0, changed.testWith(result, change))
                assertEquals(TestState.Note("The settings changed during the test, so its result does not apply. Test again."), changed.testShown)
                assertNull(changed.c.hostKey)
            }
        }
    }

    @Test fun resultIsHiddenOnceTheFormDiffersFromWhatWasTested() = runBlocking {
        val changes = listOf<ConnectionFields.() -> Unit>(
            { c = c.copy(hostKey = null) }, { password = "b" }, { password = "" }, { c = c.copy(sftpAuth = SftpAuth.KEY) },
            { c = c.copy(smbRequireEncryption = true) }, { c = c.copy(startPath = "/x") }, { c = c.copy(tmuxSession = "x") },
        )
        for (result in listOf(Result.success(report.copy(acceptedHostKey = pin)), Result.failure(FsException(FsError.IO, "x")))) {
            for (change in changes) {
                val fields = editor(saved).apply { password = "a" }
                fields.testWith(result)
                val tested = fields.c
                assertNotEquals(TestState.Idle, fields.testShown)
                fields.change()
                assertEquals(TestState.Idle, fields.testShown)
                fields.c = tested
                fields.password = "a"
                assertNotEquals(TestState.Idle, fields.testShown)
            }
        }
    }

    @Test fun failedTestSaysWhyButNeverShowsExceptionText() = runBlocking {
        val unknown = "Could not test the connection. Try again."
        for ((failure, text) in listOf(IllegalArgumentException("raw") to unknown, IllegalStateException("raw") to unknown,
            IOException("EIO") to unknown, FsException(FsError.INVALID, "Enter the server address") to "Enter the server address")) {
            val fields = editor(saved)
            assertEquals(1, fields.testWith(Result.failure(failure)))
            assertEquals(TestState.Problem(text), fields.testShown)
        }
    }

    @Test fun unreadableCertificateIsNotTested() = runBlocking {
        val fields = editor(saved.copy(protocol = Protocol.WEBDAV)).apply { changeCertificate("unfinished") }
        var looked = 0
        fields.startTest({ fail("Tested without the certificate"); report }) { looked++ }
        yield()
        assertEquals(1, looked)
        assertEquals(TestState.Problem(CERTIFICATE_PROBLEM), fields.testShown)
    }

    @Test fun newAddressOrCertificateStopsTheTestAndSaysSo() = runBlocking {
        val stopped = TestState.Note("The test was stopped because the settings changed. Test again.")
        for (change in listOf<ConnectionFields.() -> Unit>({ changeEndpoint(c.copy(host = c.host + "x")) }, { changeCertificate(certificate + "x") })) {
            val fields = editor(saved)
            assertEquals(0, fields.testWith(Result.success(report), change))
            assertEquals(stopped, fields.testShown)
            fields.change() // still there after the next letter
            assertEquals(stopped, fields.testShown)
            for (result in listOf(Result.success(report), Result.failure(IOException("x")))) {
                val finished = editor(saved)
                finished.testWith(result)
                finished.change()
                assertEquals(TestState.Idle, finished.testShown)
            }
        }
        val fields = editor(saved)
        assertEquals(0, fields.testWith(Result.success(report)) { cancelTest() })
        assertEquals(TestState.Note("Test cancelled."), fields.testShown)
    }

    // ---- List labels ----

    @Test fun rowUsesTheEditorsNamesAndSentences() {
        assertEquals(listOf("SFTP", "SMB", "WebDAV"), Protocol.entries.map(::protocolTag))
        for (p in Protocol.entries) assertTrue(p.title.startsWith(protocolTag(p)))
        assertEquals("Terminal not allowed by this server", terminalNote(saved.copy(tmuxSession = "main"), shell = false))
        assertEquals("Terminal: tmux session main", terminalNote(saved.copy(tmuxSession = "main"), shell = null))
        assertNull(terminalNote(saved, shell = true))
        assertNull(terminalNote(saved.copy(protocol = Protocol.SMB), shell = false))
    }
}
