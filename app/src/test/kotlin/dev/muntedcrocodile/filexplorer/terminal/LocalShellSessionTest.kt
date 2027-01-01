// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.terminal

import android.content.Context
import android.content.ContextWrapper
import java.io.File
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
            val restarted = TerminalRegistry.restart(context, tab, "/")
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
        var ready = true
        var paths: LinuxPaths? = null
        override fun ready(context: Context) = ready
        override fun enter(context: Context) { if (fails) throw IOException("no space") else users++ }
        override fun leave(context: Context) { users-- }
        override fun prepareEarly(context: Context) = true
        var notice: String? = "[Something is missing]"
        override fun notice(context: Context) = notice
    }

    /** A session in Linux. What it wants to do on the main thread waits for [turn]. */
    private class InSystem(
        val counted: Counted, private val requests: File?, start: String = "/", first: String = start, changed: () -> Unit = {},
    ) : LocalShellSession(
        ContextWrapper(null), start,
        listOf(object : LocalShell("fish in Linux") {
            override val system get() = counted
            override fun prepare(context: Context) = ShellEnvironment(File("fish"), listOf("fish"), emptyMap(), requests, counted.paths)
        }), changed, ShellKind.LINUX, first,
    ) {
        private val actions = LinkedBlockingQueue<() -> Unit>()
        var exit: ((Int) -> Unit)? = null
        val startedIn = mutableListOf<String>()
        lateinit var report: (ShellProtocol.Message) -> Unit

        init {
            TerminalSession::class.java.methods.single { it.name.startsWith("setPost") }.invoke(terminal, { r: Runnable -> r.run() })
        }

        fun turn() = actions.poll(20, TimeUnit.SECONDS)!!()
        override fun onMain(action: () -> Unit) { actions += action }
        override fun connect(env: ShellEnvironment, dir: String, onReport: (ShellProtocol.Message) -> Unit) =
            object : LocalPtyTransport(env.executable.path, env.argv, env.environment, dir, withSideChannel = env.requestFile != null) {
                override fun start(cols: Int, rows: Int, onOutput: (ByteArray, Int) -> Unit, onExit: (Int) -> Unit) {
                    onReport(ShellProtocol.Message.Idle)
                    startedIn += dir
                    report = onReport
                    exit = onExit
                }
            }
    }

    @Test fun theTemporaryFolderIsKeptFromThePreparationUntilTheShellHasEnded() {
        val cache = java.nio.file.Files.createTempDirectory("shell-session").toFile()
        val temp = ShellTemp(cache, { false }) { it() }
        val made = File(ShellTemp.linux(cache), "made")
        var android = 1
        lateinit var session: InSystem
        // As the registry counts.
        fun changed() = temp.running(android + if (session.isAlive || session.isPreparing) 1 else 0)
        session = InSystem(Counted(), null) { changed() }
        temp.running(android)
        session.startIfNeeded()
        assertTrue(made.mkdirs()) // the preparation does this on its own thread
        android = 0
        changed() // the only other shell ends
        assertTrue(made.exists())
        session.turn()
        assertTrue(made.exists())
        session.exit!!(0)
        assertEquals(0, cache.list()!!.size)
        cache.delete()
    }

    /** Runs [block] with a registry whose sessions are [InSystem]. */
    private fun withRegistry(temp: ShellTemp?, block: (context: Context, made: List<InSystem>) -> Unit) {
        val context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        val create = TerminalRegistry.create
        val made = mutableListOf<InSystem>()
        TerminalRegistry.temp = temp
        TerminalRegistry.create = { _, start, _, first, changed ->
            InSystem(Counted(), File("requests"), start, first, changed).also { made += it }
        }
        try {
            block(context, made)
        } finally {
            TerminalRegistry.create = create
            TerminalRegistry.temp = null
        }
    }

    @Test fun aTabClosedDuringThePreparationKeepsTheTemporaryFolderUntilThePreparationEnds() {
        val cache = java.nio.file.Files.createTempDirectory("shell-registry").toFile()
        val folder = File(ShellTemp.linux(cache), "made")
        withRegistry(ShellTemp(cache, { false }) { it() }) { context, made ->
            for (fails in listOf(false, true)) {
                TerminalRegistry.getOrStart(context, "running", cache.path).startIfNeeded()
                val running = made.last()
                running.turn()
                TerminalRegistry.getOrStart(context, "closed", cache.path).startIfNeeded()
                val closed = made.last()
                closed.counted.fails = fails
                TerminalRegistry.close("closed")
                assertTrue(folder.mkdirs()) // the preparation goes on
                running.exit!!(0)
                assertTrue("Linux can't be removed yet", TerminalRegistry.inUse(ShellKind.LINUX))
                assertEquals("only running shells need the service", 0, TerminalRegistry.liveCount.value)
                assertTrue(folder.exists())
                closed.turn()
                assertFalse(closed.isAlive)
                assertEquals("given back", 0, cache.list()!!.size)
                assertFalse(TerminalRegistry.inUse(ShellKind.LINUX))
                TerminalRegistry.close("running")
            }
        }
        cache.delete()
    }

    @Test fun aShellOfTheOtherKindStartsAtTheTabsFirstFolderAndElseAtHome() {
        val first = java.nio.file.Files.createTempDirectory("shell-first").toFile()
        val gone = java.nio.file.Files.createTempDirectory("shell-gone").toFile()
        withRegistry(null) { context, made ->
            TerminalRegistry.getOrStart(context, "tab", first.path)
            TerminalRegistry.choose(context, "tab", ShellKind.LINUX, gone.path)
            TerminalRegistry.getOrStart(context, "tab", gone.path).startIfNeeded()
            assertTrue(gone.delete()) // cleared before the shell starts
            val session = made.last()
            session.turn()
            session.exit!!(0)
            assertTrue(first.delete())
            session.restart(first.path)
            session.turn()
            session.exit!!(0)
            assertEquals(listOf(first.path, "home"), session.startedIn.map { if (it == first.path) it else File(it).name })
            TerminalRegistry.close("tab")
        }
    }

    /** Runs [block] with a shell on the screen. Its function shows a tab's terminal, as the pane does. */
    private fun withShellOnScreen(
        block: (shell: InSystem, enter: (String) -> InSystem, choose: (ShellKind) -> Unit) -> Unit,
    ) = withRegistry(null) { context, made ->
        val enter = { tab: String -> (TerminalRegistry.entered(context, tab, tabFolder) as InSystem).also { it.startIfNeeded() } }
        try {
            block(enter("tab").also { it.turn() }, enter) { TerminalRegistry.choose(context, "tab", it, "/") }
        } finally {
            leave()
            TerminalRegistry.close("tab")
            TerminalRegistry.close("other")
            made.filter { it.isAlive }.forEach { it.exit!!(0) } // the registry counts them until then
        }
    }

    private fun leave() = TerminalRegistry.left(recreating = false)

    // The folder of the file list, which the pane passes on.
    private var tabFolder = "/"

    @Test fun aShellThatExitedStartsAgainWhereItWasWhenItsTerminalComesOnScreen() {
        val last = java.nio.file.Files.createTempDirectory("shell-last").toFile()
        withShellOnScreen { shell, enter, _ ->
            shell.report(ShellProtocol.Message.Ready(ShellProtocol.VERSION))
            shell.report(ShellProtocol.Message.Cwd(last.path))
            tabFolder = last.path // the file list follows the shell
            shell.terminal.printNotice("old output")
            shell.exit!!(0)
            leave()
            assertSame(shell, enter("tab"))
            assertNull(shell.exitCode.value) // so there is no banner
            shell.turn()
            assertEquals(listOf("/", last.path), shell.startedIn)
            assertTrue("old output" in shell.terminal.emulator.screen.transcriptText)
            // It runs now, and is left alone.
            leave()
            assertSame(shell, enter("tab"))
            assertEquals(2, shell.startedIn.size)
        }
        last.delete()
    }

    @Test fun aNewShellStartsInTheFolderThatTheUserOpenedMeanwhile() {
        val (last, opened) = List(2) { java.nio.file.Files.createTempDirectory("shell-folder").toFile() }
        withShellOnScreen { shell, enter, _ ->
            shell.report(ShellProtocol.Message.Ready(ShellProtocol.VERSION))
            shell.report(ShellProtocol.Message.Cwd(last.path))
            shell.exit!!(0)
            leave()
            tabFolder = opened.path
            enter("tab").turn()
            assertEquals(listOf("/", opened.path), shell.startedIn)
            TerminalRegistry.closeAll()
            shell.exit!!(0)
            leave()
            val next = enter("tab")
            next.turn()
            assertEquals(listOf(opened.path), next.startedIn)
        }
        last.delete()
        opened.delete()
    }

    @Test fun aNewShellStartsInItsLastFolderIfItCannotStartInTheTabs() {
        val (last, opened) = List(2) { java.nio.file.Files.createTempDirectory("shell-folder").toFile() }
        val session = InSystem(Counted().apply { paths = LinuxPaths(File("/no/system"), listOf(last)) }, File("requests"), last.path, "/")
        fun startIn(folder: File) {
            session.restart(folder.path)
            session.turn()
            session.report(ShellProtocol.Message.Ready(ShellProtocol.VERSION))
            session.report(ShellProtocol.Message.Cwd(File(last, "inner").path))
            session.exit!!(0)
        }
        assertTrue(File(last, "inner").mkdir())
        startIn(last)
        startIn(opened) // only Android sees it
        session.counted.paths = null
        startIn(opened)
        assertTrue(opened.delete())
        startIn(opened) // gone
        assertEquals(listOf(last.path, "$last/inner", opened.path, "$last/inner"), session.startedIn)
        last.deleteRecursively()
    }

    @Test fun aClosedShellIsReplacedWhenItsTerminalComesOnScreen()= withShellOnScreen { shell, enter, _ ->
        TerminalRegistry.closeAll()
        leave()
        val next = enter("tab")
        assertNotSame(shell, next)
        assertNull(next.exitCode.value)
        next.turn()
        assertEquals(listOf("/"), next.startedIn)
    }

    @Test fun onlyTheTabAndTheKindThatComeOnScreenGetANewShell() = withShellOnScreen { shell, enter, choose ->
        shell.exit!!(0)
        leave()
        enter("other").turn()
        assertEquals(0, shell.exitCode.value)
        leave()
        enter("tab").turn()
        assertEquals(2, shell.startedIn.size)
        shell.exit!!(0)
        leave()
        val (shown, hidden) = ShellKind.entries.sortedBy { it != TerminalRegistry.kind("tab") }
        choose(hidden)
        assertNotSame(shell, enter("tab").also { it.turn() })
        assertEquals(0, shell.exitCode.value)
        leave()
        choose(shown)
        assertSame(shell, enter("tab"))
        shell.turn()
        assertEquals(3, shell.startedIn.size)
    }

    @Test fun aShellThatEndsOnScreenStaysEndedAlsoInARecreatedActivity() = withShellOnScreen { shell, enter, _ ->
        fun stays(code: Int) {
            TerminalRegistry.left(recreating = true)
            assertSame(shell, enter("tab"))
            assertEquals(code, shell.exitCode.value)
            assertEquals(1, shell.startedIn.size)
        }
        shell.exit!!(3)
        stays(3)
        TerminalRegistry.closeAll()
        stays(LocalShellSession.CLOSED)
    }

    @Test fun aShellThatEndsAtOnceStartsOnceEachTimeItsTerminalComesOnScreen() = withShellOnScreen { shell, enter, _ ->
        shell.exit!!(1)
        for (starts in 2..3) {
            leave()
            enter("tab").turn()
            shell.exit!!(1)
            assertEquals(1, shell.exitCode.value)
            assertFalse(shell.isPreparing)
            assertEquals(starts, shell.startedIn.size)
        }
    }

    @Test fun aShellThatCouldNotStartWaitsForTheUser() = withRegistry(null) { context, made ->
        try {
            TerminalRegistry.entered(context, "tab", "/")
            val shell = made.single()
            shell.counted.fails = true
            shell.startIfNeeded()
            shell.turn()
            shell.counted.fails = false
            leave()
            assertSame(shell, TerminalRegistry.entered(context, "tab", "/"))
            assertEquals(LocalShellSession.NOT_STARTED, shell.exitCode.value)
            assertFalse(shell.isPreparing)
            assertSame(shell, TerminalRegistry.restart(context, "tab", "/"))
            shell.turn()
            assertEquals(listOf("/"), shell.startedIn)
            shell.exit!!(0)
        } finally {
            leave()
            TerminalRegistry.close("tab")
        }
    }

    @Test fun aRestartDoesNotNeedAFolderThatIsGone() {
        val gone = java.nio.file.Files.createTempDirectory("shell-gone").toFile()
        val first = java.nio.file.Files.createTempDirectory("shell-first").toFile()
        val session = InSystem(Counted(), File("requests"), first.path)
        fun runIn(folder: File) {
            session.turn()
            session.report(ShellProtocol.Message.Ready(ShellProtocol.VERSION))
            session.report(ShellProtocol.Message.Cwd(folder.path))
        }
        session.startIfNeeded()
        runIn(gone)
        session.exit!!(0)
        session.restart(gone.path)
        runIn(gone)
        assertTrue(gone.delete())
        session.exit!!(0)
        session.restart(gone.path)
        session.turn()
        session.exit!!(0)
        assertEquals(listOf(first.path, gone.path, first.path), session.startedIn)
        first.delete()
    }

    @Test fun theSystemIsHeldFromTheStartUntilTheShellHasEnded() {
        val counted = Counted()
        val session = InSystem(counted, File("requests"))
        session.startIfNeeded()
        assertTrue(session.isPreparing)
        assertTrue("Starting Linux…" in session.terminal.emulator.screen.transcriptText)
        session.requestCd("/opened/meanwhile")
        assertEquals("/opened/meanwhile", session.folder.value.pending)
        session.turn()
        assertTrue(session.isAlive)
        assertEquals(1, counted.users)
        assertFalse("Starting Linux…" in session.terminal.emulator.screen.transcriptText)
        assertTrue("[Something is missing]" in session.terminal.emulator.screen.transcriptText)
        session.exit!!(0)
        assertEquals(0, counted.users)

        session.restart("/")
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

    /** The lines on the screen and above it. */
    private fun InSystem.lines(): List<String> = terminal.emulator.screen.transcriptText.lines().map { it.trimEnd() }
    private fun InSystem.atLineStart() = terminal.emulator.cursorCol == 0

    @Test fun whatSaysThatLinuxStartsOrIsPreparedLeavesNothingBehind() {
        val counted = Counted().apply { notice = null }
        for (first in listOf(true, false)) {
            counted.ready = !first
            val session = InSystem(counted, File("requests"))
            session.startIfNeeded()
            assertEquals(listOf("Starting Linux…"), session.lines())
            if (first) {
                session.turn()
                assertEquals(listOf("Preparing Linux…"), session.lines())
            }
            session.turn()
            assertTrue(session.isAlive)
            assertEquals(listOf(""), session.lines())
            assertTrue(session.atLineStart() && session.terminal.emulator.cursorRow == 0)

            // On a full screen, where each new line moves the others up.
            session.terminal.printNotice((1..100).joinToString("") { "line $it\n" })
            session.exit!!(0)
            val before = session.lines()
            session.restart("/")
            if (first) session.turn()
            session.turn()
            assertTrue(session.isAlive)
            assertEquals(before + listOf("", "[Restarting shell]"), session.lines())
            assertTrue(session.atLineStart())
            session.exit!!(0)
        }
    }

    @Test fun theReasonStaysWhenLinuxCannotBePrepared() {
        val session = InSystem(Counted().apply { ready = false; fails = true }, null)
        session.startIfNeeded()
        repeat(2) { session.turn() }
        assertEquals(-1, session.exitCode.value)
        val text = session.terminal.emulator.screen.transcriptText
        assertTrue(text, "[The local shell could not start." in text)
        assertFalse(text, "Linux…" in text)
    }

    @Test fun aShellWithoutRequestsHasNoFolderSync() {
        val session = InSystem(Counted(), null)
        session.startIfNeeded()
        session.turn()
        session.requestCd("/somewhere")
        assertNull(session.folder.value.pending)
        assertEquals("Shell directory sync is unavailable", session.folder.value.error)
        session.exit!!(0)
    }

    /** Shells of which each does what [behaviour] says when it is started. */
    private class Session(vararg behaviour: Pair<String, (report: (ShellProtocol.Message) -> Unit) -> Int?>) : LocalShellSession(
        ContextWrapper(null), "/",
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

    /** The shell refuses faster than the main thread looks, and stays in the same folder. */
    @Test fun aRefusalBetweenTwoLooksIsSeenWithItsReason() = runBlocking {
        val session = InSystem(Counted(), File("requests"))
        session.startIfNeeded()
        session.turn()
        session.report(ShellProtocol.Message.Ready(ShellProtocol.VERSION))
        session.report(ShellProtocol.Message.Cwd("/a"))
        var looks = 0
        var seen: String? = null
        val looking = launch { session.folder.collect { looks++; seen = it.error } }
        delay(100)
        val before = looks
        assertTrue(before > 0)
        session.requestCd("/locked")
        assertEquals("/locked", session.folder.value.pending)
        session.report(ShellProtocol.Message.CdError(1, "/locked", "denied"))
        assertNull(session.folder.value.pending)
        withTimeout(5000) { while (looks == before) delay(5) }
        assertEquals("/locked: permission denied", seen)
        looking.cancel()
    }

    private val sent = mutableListOf<String>()
    private val sync = LocalDirectorySync { _, path -> sent.add(path) }.apply { start() }
    private val ready = ShellProtocol.Message.Ready(ShellProtocol.VERSION)

    @Test fun waitsForReadyAndKeepsOnlyLatestRequest() {
        sync.handle(ShellProtocol.Message.Cwd("/unexpected"))
        assertNull(sync.folder.value.cwd)
        sync.requestCd("/first")
        sync.requestCd("/next")
        assertTrue(sent.isEmpty())
        sync.handle(ready)
        sync.handle(ready)
        assertEquals(listOf("/next"), sent)
        sync.handle(ShellProtocol.Message.CdOk(2, "/next"))
        assertEquals("/next", sync.folder.value.cwd)
        assertNull(sync.folder.value.pending)
    }

    @Test fun aRefusedFolderIsForgottenOnceTheShellIsSomewhereElseOrWhereTheUserWants() {
        val sync = LocalDirectorySync { _, _ -> true }
        sync.start()
        sync.handle(ShellProtocol.Message.Ready(ShellProtocol.VERSION))
        sync.handle(ShellProtocol.Message.Cwd("/a"))
        sync.refuse("no")
        sync.handle(ShellProtocol.Message.Idle)
        assertEquals("no", sync.folder.value.error)
        sync.handle(ShellProtocol.Message.Cwd("/b"))
        assertNull(sync.folder.value.error)
        sync.refuse("no")
        sync.requestCd("/b")
        assertNull(sync.folder.value.error)
        assertNull(sync.folder.value.pending)
    }

    @Test fun unavailableOrMismatchedChannelCannotPublishPaths() {
        sync.requestCd("/waiting")
        sync.handle(ShellProtocol.Message.Ready("unsupported"))
        sync.handle(ready)
        sync.handle(ShellProtocol.Message.Cwd("/unexpected"))
        assertTrue(sent.isEmpty())
        assertFalse(sync.folder.value.synced)
        assertNull(sync.folder.value.cwd)
        assertNull(sync.folder.value.pending)
        assertNotNull(sync.folder.value.error)
    }

    @Test fun closureClearsPendingStateAndRejectsLateReports() {
        sync.handle(ready)
        sync.handle(ShellProtocol.Message.Cwd("/old"))
        sync.requestCd("/new")
        sync.stop(clearCwd = true)
        sync.handle(ShellProtocol.Message.CdOk(1, "/new"))
        sync.unavailable()
        assertFalse(sync.folder.value.synced)
        assertNull(sync.folder.value.pending)
        assertNull(sync.folder.value.error)
        assertNull(sync.folder.value.cwd)
    }

    @Test fun eofCancelsRequestAndRestartRequiresNewHandshake() {
        sync.handle(ready)
        sync.requestCd("/new")
        sync.unavailable()
        assertNull(sync.folder.value.pending)
        assertNotNull(sync.folder.value.error)
        sync.stop()
        sync.start()
        assertFalse(sync.folder.value.synced)
        assertNull(sync.folder.value.error)
        sync.handle(ready)
        assertTrue(sync.folder.value.synced)
        assertEquals(listOf("/new"), sent)
    }
}
