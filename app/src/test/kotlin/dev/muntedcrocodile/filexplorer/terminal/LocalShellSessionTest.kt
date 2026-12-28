// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.content.Context
import android.content.ContextWrapper
import java.io.File
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class LocalShellSessionTest {
    @Test fun exitAllPersistsAcrossPaneRecreationUntilRestartOrTabRemoval() {
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        val tab = "notification-close"
        fun mount() = TerminalRegistry.getOrStart(context, tab, "/")
        try {
            val initial = mount()
            TerminalRegistry.closeAll()
            val recreated = mount()
            assertSame(initial, recreated)
            recreated.startIfNeeded()
            assertEquals(LocalShellSession.CLOSED, recreated.exitCode.value)
            assertNull(TerminalRegistry.get(tab))
            val restarted = TerminalRegistry.restartClosed(context, tab, "/")
            assertNotSame(initial, restarted)
            assertSame(restarted, mount())
            assertNull(restarted.exitCode.value)
            TerminalRegistry.closeAll()
            TerminalRegistry.close(tab)
            assertNull(mount().exitCode.value)
        } finally {
            TerminalRegistry.close(tab)
        }
    }

    /** A system that only counts who uses it. */
    private class Counted : ShellSystem {
        var users = 0
        var fails = false
        override fun ready(context: Context) = true
        override fun enter(context: Context) { if (fails) throw IOException("no space") else users++ }
        override fun leave(context: Context) { users-- }
        override fun prepareEarly(context: Context) = true
        override fun notice(context: Context) = "[Something is missing]"
    }

    /** A session in Linux. What it wants to do on the main thread waits for [turn]. */
    private class InSystem(private val counted: Counted, private val requests: File?) : LocalShellSession(
        ContextWrapper(null), "tab", "/",
        listOf(object : LocalShell("fish in Linux") {
            override val system get() = counted
            override fun prepare(context: Context) = ShellEnvironment(File("fish"), listOf("fish"), emptyMap(), requests)
        }), {}, ShellKind.LINUX,
    ) {
        private val actions = LinkedBlockingQueue<() -> Unit>()
        var exit: ((Int) -> Unit)? = null
        val typed = StringBuilder()

        init {
            TerminalSession::class.java.methods.single { it.name.startsWith("setPost") }.invoke(terminal, { r: Runnable -> r.run() })
        }

        fun turn() = actions.poll(20, TimeUnit.SECONDS)!!()
        override fun onMain(action: () -> Unit) { actions += action }
        override fun connect(env: ShellEnvironment, dir: String, onReport: (ShellProtocol.Message) -> Unit) =
            object : LocalPtyTransport(env.executable.path, env.argv, env.environment, dir) {
                override fun start(cols: Int, rows: Int, onOutput: (ByteArray, Int) -> Unit, onExit: (Int) -> Unit) {
                    onReport(ShellProtocol.Message.Idle)
                    exit = onExit
                }
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    assertNotNull("not started yet", exit)
                    typed.append(String(bytes, offset, length))
                }
            }
    }

    @Test fun theSystemIsHeldFromTheStartUntilTheShellHasEnded() {
        val counted = Counted()
        val session = InSystem(counted, File("requests"))
        session.startIfNeeded()
        assertTrue(session.isPreparing)
        session.requestCd("/opened/meanwhile")
        assertEquals("/opened/meanwhile", session.pendingCd.value)
        session.turn()
        assertTrue(session.isAlive)
        assertEquals(1, counted.users)
        assertTrue("[Something is missing]" in session.terminal.emulator.screen.transcriptText)
        session.exit!!(0)
        assertEquals(0, counted.users)

        session.restart()
        session.close()
        session.turn()
        assertFalse("a closed session must not start", session.isAlive)
        assertEquals(0, counted.users)

        counted.fails = true
        val failing = InSystem(counted, null)
        failing.startIfNeeded()
        failing.turn()
        assertEquals(-1, failing.exitCode.value)
        assertEquals(0, counted.users)
    }

    @Test fun whatIsTypedWhileLinuxIsPreparedGoesToItsShell() {
        val counted = Counted()
        val session = InSystem(counted, null)
        session.startIfNeeded()
        session.terminal.write("ls ")
        session.terminal.paste("/tmp")
        assertEquals("", session.typed.toString())
        session.turn()
        session.terminal.write("\r")
        assertEquals("ls /tmp\r", session.typed.toString())
        session.exit!!(0)

        counted.fails = true
        session.restart()
        session.terminal.write("rm old\r")
        session.turn()
        assertFalse(session.terminal.takesInput)
        counted.fails = false
        session.restart()
        session.turn()
        assertEquals("a later shell must not run it", "ls /tmp\r", session.typed.toString())
        session.exit!!(0)
    }

    @Test fun aShellWithoutRequestsHasNoFolderSync() {
        val session = InSystem(Counted(), null)
        session.startIfNeeded()
        session.turn()
        session.requestCd("/somewhere")
        assertNull(session.pendingCd.value)
        assertEquals("Shell directory sync is unavailable", session.lastCdError.value)
        session.exit!!(0)
    }

    /** Shells of which each does what [behaviour] says when it is started. */
    private class Session(vararg behaviour: Pair<String, (report: (ShellProtocol.Message) -> Unit) -> Int?>) : LocalShellSession(
        ContextWrapper(null), "tab", "/",
        behaviour.map { (name, _) ->
            object : LocalShell(name) {
                override fun prepare(context: Context) =
                    if (name == "missing") throw IOException("no such program") else ShellEnvironment(File(name), listOf(name), emptyMap())
            }
        }, {},
    ) {
        private val behaviour = behaviour.toMap()
        val started = mutableListOf<String>()

        init {
            // A plain JVM has no main thread to post to.
            TerminalSession::class.java.methods.single { it.name.startsWith("setPost") }.invoke(terminal, { r: Runnable -> r.run() })
        }

        override fun connect(env: ShellEnvironment, dir: String, onReport: (ShellProtocol.Message) -> Unit) =
            object : LocalPtyTransport(env.executable.path, env.argv, env.environment, dir) {
                override fun start(cols: Int, rows: Int, onOutput: (ByteArray, Int) -> Unit, onExit: (Int) -> Unit) {
                    started += env.argv.first()
                    behaviour.getValue(env.argv.first())(onReport)?.let(onExit)
                }
            }

        val screen: String get() = terminal.emulator.screen.transcriptText
    }

    private val works = { report: (ShellProtocol.Message) -> Unit -> report(ShellProtocol.Message.Idle); null }

    @Test fun aShellThatCrashesAtStartIsReplacedByTheNextOneWithANotice() {
        val session = Session("fish" to { 159 }, "sh" to works)
        session.startIfNeeded()
        assertEquals(listOf("fish", "sh"), session.started)
        assertNull(session.exitCode.value)
        assertTrue(session.screen, "[fish could not start. This is sh instead.]" in session.screen)
    }

    @Test fun aMissingShellIsReplacedAndTheLastFailureIsShown() {
        val session = Session("missing" to { null }, "sh" to { 126 })
        session.startIfNeeded()
        assertEquals(listOf("sh"), session.started)
        assertEquals(126, session.exitCode.value)
        assertTrue(session.screen, "[missing could not start. This is sh instead.]" in session.screen)
        assertTrue(session.screen, "[Shell exited with status 126]" in session.screen)
    }

    @Test fun aShellThatReachedItsPromptOrLeftOnPurposeIsNotReplaced() {
        for (exit in listOf<(((ShellProtocol.Message) -> Unit) -> Int?)>({ works(it); 1 }, { 0 })) {
            val session = Session("fish" to exit, "sh" to works)
            session.startIfNeeded()
            assertEquals(listOf("fish"), session.started)
            assertNotNull(session.exitCode.value)
        }
    }

    private val sent = mutableListOf<String>()
    private val sync = LocalDirectorySync { _, path -> sent.add(path) }.apply { start() }
    private val ready = ShellProtocol.Message.Ready(ShellProtocol.VERSION)

    @Test fun waitsForReadyAndKeepsOnlyLatestRequest() {
        sync.handle(ShellProtocol.Message.Cwd("/unexpected"))
        assertNull(sync.cwd.value)
        sync.requestCd("/first")
        sync.requestCd("/next")
        assertTrue(sent.isEmpty())
        sync.handle(ready)
        sync.handle(ready)
        assertEquals(listOf("/next"), sent)
        sync.handle(ShellProtocol.Message.CdOk(2, "/next"))
        assertEquals("/next", sync.cwd.value)
        assertNull(sync.pendingCd.value)
    }

    @Test fun aRefusedFolderIsForgottenOnceTheShellIsSomewhereElseOrWhereTheUserWants() {
        val sync = LocalDirectorySync { _, _ -> true }
        sync.start()
        sync.handle(ShellProtocol.Message.Ready(ShellProtocol.VERSION))
        sync.handle(ShellProtocol.Message.Cwd("/a"))
        sync.refuse("no")
        sync.handle(ShellProtocol.Message.Idle)
        assertEquals("no", sync.lastCdError.value)
        sync.handle(ShellProtocol.Message.Cwd("/b"))
        assertNull(sync.lastCdError.value)
        sync.refuse("no")
        sync.requestCd("/b")
        assertNull(sync.lastCdError.value)
        assertNull(sync.pendingCd.value)
    }

    @Test fun unavailableOrMismatchedChannelCannotPublishPaths() {
        sync.requestCd("/waiting")
        sync.handle(ShellProtocol.Message.Ready("unsupported"))
        sync.handle(ready)
        sync.handle(ShellProtocol.Message.Cwd("/unexpected"))
        assertTrue(sent.isEmpty())
        assertFalse(sync.syncAvailable.value)
        assertNull(sync.cwd.value)
        assertNull(sync.pendingCd.value)
        assertNotNull(sync.lastCdError.value)
    }

    @Test fun closureClearsPendingStateAndRejectsLateReports() {
        sync.handle(ready)
        sync.handle(ShellProtocol.Message.Cwd("/old"))
        sync.requestCd("/new")
        sync.stop(clearCwd = true)
        sync.handle(ShellProtocol.Message.CdOk(1, "/new"))
        sync.unavailable()
        assertFalse(sync.syncAvailable.value)
        assertNull(sync.pendingCd.value)
        assertNull(sync.lastCdError.value)
        assertNull(sync.cwd.value)
    }

    @Test fun eofCancelsRequestAndRestartRequiresNewHandshake() {
        sync.handle(ready)
        sync.requestCd("/new")
        sync.unavailable()
        assertNull(sync.pendingCd.value)
        assertNotNull(sync.lastCdError.value)
        sync.stop()
        sync.start()
        assertFalse(sync.syncAvailable.value)
        assertNull(sync.lastCdError.value)
        sync.handle(ready)
        assertTrue(sync.syncAvailable.value)
        assertEquals(listOf("/new"), sent)
    }
}
