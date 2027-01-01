// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.ui.Overlay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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

    @Test fun untouchedFormClosesAtOnce() {
        assertFalse(connectionFormChanged(blank, formConnection(blank, ""), Secrets()))
        assertFalse(connectionFormChanged(saved, formConnection(saved, "2222"), Secrets()))
    }

    @Test fun anyEditIsWorthAQuestion() {
        val edits = listOf(saved.copy(label = "x"), saved.copy(host = "x"), saved.copy(username = "x"), saved.copy(hostKey = null),
            saved.copy(startPath = "/x"), saved.copy(tmuxSession = "x"), saved.copy(saveSecrets = true),
            saved.copy(sftpAuth = SftpAuth.KEY), saved.copy(protocol = Protocol.WEBDAV))
        for (edit in edits) assertTrue(edit.toString(), connectionFormChanged(saved, formConnection(edit, "2222"), Secrets()))
        assertTrue(connectionFormChanged(saved, formConnection(saved, ""), Secrets()))
        assertTrue(connectionFormChanged(blank, formConnection(blank.copy(host = "x"), ""), Secrets()))
        for (typed in listOf(Secrets(password = "x"), Secrets(privateKey = "x"), Secrets(passphrase = "x"))) {
            assertTrue(connectionFormChanged(saved, saved, typed))
        }
    }

    @Test fun formFillsInThePortAndName() {
        assertEquals(blank.copy(label = "host", host = "host", port = 22), formConnection(blank.copy(host = " host "), ""))
        assertEquals(443, formConnection(blank.copy(protocol = Protocol.WEBDAV), "").port)
        assertEquals(8022, formConnection(blank, "8022").port)
    }

    // ---- Testing ----

    @Test fun resultForChangedSettingsCarriesNoTrust() {
        val report = Remote.TestReport(true, listOf("Signed in"), pin, null)
        assertEquals(TestState.Done(report), testFinished(Result.success(report), sameSettings = true))
        assertTrue(testFinished(Result.success(report), sameSettings = false) is TestState.Note)
        assertTrue(testFinished(Result.failure(IOException("x")), sameSettings = false) is TestState.Note)
    }

    @Test fun resultIsHiddenOnceTheFormDiffersFromWhatWasTested() {
        val form = TestedForm(saved.copy(hostKey = null), Secrets(password = "a"))
        val done = TestState.Done(Remote.TestReport(true, listOf("Signed in"), pin, null))
        val tested = form.after(done)
        assertEquals(pin, tested.settings.hostKey)
        for (state in listOf(done, TestState.Problem("x"))) {
            assertEquals(state, testShown(state, tested, form.copy(settings = form.settings.copy(hostKey = pin))))
            val others = listOf(form, tested.copy(typed = Secrets(password = "b")), tested.copy(typed = Secrets()),
                tested.copy(settings = tested.settings.copy(sftpAuth = SftpAuth.KEY)),
                tested.copy(settings = tested.settings.copy(smbRequireEncryption = !tested.settings.smbRequireEncryption)),
                tested.copy(settings = tested.settings.copy(startPath = "/x")),
                tested.copy(settings = tested.settings.copy(tmuxSession = "x")))
            for (other in others) assertEquals(TestState.Idle, testShown(state, tested, other))
        }
        assertEquals(form, form.after(TestState.Problem("x")))
        for (state in listOf(TestState.Running, TestState.Note("x"))) assertEquals(state, testShown(state, null, form))
    }

    @Test fun unexpectedTestFailuresNeverShowExceptionText() {
        for (failure in listOf(IllegalArgumentException("raw"), IllegalStateException("raw"))) {
            assertEquals(TestState.Problem("Could not test the connection. Try again."),
                testFinished(Result.failure(failure), sameSettings = true))
        }
    }

    @Test fun missingFieldIsReportedAtTheTest() {
        assertEquals(TestState.Problem("Enter the server address"),
            testFinished(Result.failure(FsException(FsError.INVALID, "Enter the server address")), sameSettings = true))
        assertEquals(TestState.Problem("Could not test the connection. Try again."),
            testFinished(Result.failure(IOException("EIO")), sameSettings = true))
    }

    @Test fun newAddressStopsTheTestAndSaysSo() {
        val stopped = testAfterEndpointChange(TestState.Running)
        assertTrue(stopped is TestState.Note)
        assertEquals(stopped, testAfterEndpointChange(stopped)) // still there after the next letter
        assertEquals(TestState.Idle, testAfterEndpointChange(TestState.Done(Remote.TestReport(true, emptyList(), null, null))))
        assertEquals(TestState.Idle, testAfterEndpointChange(TestState.Problem("x")))
        assertEquals(TestState.Idle, testAfterEndpointChange(TestState.Idle))
    }

    /** What was typed to sign in is removed from the form only when this says no. */
    @Test fun onlyTheServerDecidesWhetherTypedSecretsStay() {
        for (c in listOf(saved.copy(username = "other"), saved.copy(share = "files"), saved.copy(domain = "WORK"),
            saved.copy(basePath = "/dav"), saved.copy(hostKey = null), saved)) assertTrue(sameServer(saved, "2222", c, "2222"))
        assertTrue(sameServer(saved, "2222", saved.copy(host = " host "), "2222"))
        assertTrue(sameServer(saved, "", saved, "22"))
        assertFalse(sameServer(saved, "2222", saved.copy(host = "host2"), "2222"))
        assertFalse(sameServer(saved, "2222", saved.copy(protocol = Protocol.SMB), "2222"))
        assertFalse(sameServer(saved, "2222", saved, "222"))
        assertFalse(sameServer(saved, "", saved, "2222"))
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
