package dev.muntedcrocodile.filexplorer.terminal

import android.content.Context
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal fun failure(code: FailureCode, message: String) = Outcome.Failed(Failure(code, message))

/** Application-process owner. Activity/View destruction must detach the View, not close the tab.
 * Survives Activity recreation; Android may kill the app/background children. No process-death
 * recovery or command replay. A foreground service is a separate app integration decision. */
class LocalTerminalSessions private constructor(context: Context) : TerminalSessions {
    private val home = context.filesDir.absolutePath
    private val tmp = context.cacheDir.absolutePath
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val sessions = ConcurrentHashMap<SessionId, LocalTerminalSession>()
    private val engines = ConcurrentHashMap<SessionId, TerminalEngine>()
    private val opening = Mutex()

    override suspend fun availability(location: Location): TerminalAvailability {
        if (location !is Location.Local) return TerminalAvailability.Unavailable(
            ShellUnavailableReason.NO_FILESYSTEM_SHELL, "This local engine cannot provide a mapped shell for this location")
        // A real allocation/chdir/controlling-terminal/exec probe under app identity. Not File.canRead.
        return try {
            withContext(NonCancellable) {
                val probe = LocalPtyTransport.open(location.navigationPath.value, home, tmp, TerminalSize(80, 24, 0, 0))
                try { TerminalAvailability.Available(ShellBinding.Local(location)) } finally { probe.close() }
            }
        } catch (e: CancellationException) { throw e
        } catch (_: Exception) {
            TerminalAvailability.Unavailable(ShellUnavailableReason.PTY_REJECTED, "Local PTY, shell execution or directory access failed")
        } catch (_: LinkageError) {
            TerminalAvailability.Unavailable(ShellUnavailableReason.INTEGRATION_UNAVAILABLE, "Native PTY library is unavailable for this ABI")
        }
    }

    override suspend fun open(binding: ShellBinding, size: TerminalSize, terminalType: String): Outcome<TerminalSession> {
        if (binding !is ShellBinding.Local) return failure(FailureCode.UNSUPPORTED, "SSH transport is not implemented in the local engine")
        if (terminalType != TermuxEmulatorAdapter.TERM) return failure(FailureCode.UNSUPPORTED, "Unsupported terminal type")
        var openedId: SessionId? = null
        try {
            val result = opening.withLock {
                // Register ownership even if the requesting Activity is cancelled during native startup.
                withContext(NonCancellable) {
                    var transport: LocalPtyTransport? = null
                    var registered: LocalTerminalSession? = null
                    try {
                        transport = LocalPtyTransport.open(binding.directory.navigationPath.value, home, tmp, size)
                        val session = LocalTerminalSession(transport, scope)
                        registered = session
                        sessions[session.id] = session
                        openedId = session.id
                        withContext(Dispatchers.Main.immediate) {
                            engines[session.id] = TerminalEngine(session, size, scope)
                        }
                        Outcome.Success(session).also { transport = null; registered = null }
                    } catch (_: IllegalArgumentException) {
                        failure(FailureCode.INVALID_INPUT, "Invalid terminal dimensions")
                    } catch (_: Exception) {
                        failure(FailureCode.IO, "Could not start the local shell in the requested directory")
                    } catch (_: LinkageError) {
                        failure(FailureCode.UNSUPPORTED, "Native PTY library is unavailable for this ABI")
                    } finally {
                        val unowned = transport
                        if (unowned != null) {
                            registered?.let { session ->
                                sessions.remove(session.id)
                                withContext(Dispatchers.Main.immediate) { engines.remove(session.id)?.dispose() }
                                session.close()
                            } ?: unowned.close()
                        }
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            return result
        } catch (cancelled: CancellationException) {
            // withContext may discard a successful result on prompt cancellation.
            // The caller never received the ID: do not leave an invisible owned PTY.
            openedId?.let { release(it) }
            throw cancelled
        }
    }
    override suspend fun reattach(id: SessionId): Outcome<TerminalSession> = sessions[id]?.let { Outcome.Success(it) }
        ?: failure(FailureCode.NOT_FOUND, "Session did not survive in this application process; no commands were replayed")

    /** Retained screen + input endpoint for FileXplorerTerminalView. Call on the main thread. */
    fun engine(id: SessionId): TerminalEngine? = engines[id]

    /** Explicit tab/session close. Never invoke from Activity.onDestroy during recreation. */
    suspend fun release(id: SessionId): Outcome<Unit> = withContext(NonCancellable) {
        withContext(Dispatchers.Main.immediate) { engines.remove(id)?.dispose() }
        sessions.remove(id)?.close() ?: Outcome.Success(Unit)
    }

    companion object {
        @Volatile private var instance: LocalTerminalSessions? = null
        fun get(context: Context): LocalTerminalSessions = instance ?: synchronized(this) {
            instance ?: LocalTerminalSessions(context.applicationContext).also { instance = it }
        }
    }
}

internal class LocalTerminalSession(private val transport: PtyTransport, scope: CoroutineScope) : TerminalSession {
    override val id = SessionId(UUID.randomUUID().toString())
    private val output = Channel<ByteArray>(16) // bounded 64 KiB; always drained by retained engine
    private val events = MutableStateFlow<ShellEvent>(ShellEvent.StateChanged(ShellSessionState.Live(id, ShellBoundary.BUSY)))
    private val observing = AtomicBoolean()
    private val closed = AtomicBoolean()
    private val writer = Mutex()
    private val reader = scope.launch(Dispatchers.IO) {
        try {
            val buffer = ByteArray(4096)
            while (isActive) {
                val n = transport.read(buffer)
                if (n < 0) break
                output.send(buffer.copyOf(n))
            }
        } catch (e: CancellationException) { throw e
        } catch (_: Exception) {
            events.value = ShellEvent.StateChanged(ShellSessionState.Failed(Failure(FailureCode.IO, "PTY output disconnected")))
        } finally { output.close() }
    }
    private val waiter = scope.launch(Dispatchers.IO) {
        val code = transport.awaitExit()
        events.value = ShellEvent.StateChanged(ShellSessionState.Exited(id, code))
    }

    override suspend fun writeInput(encodedBytes: ByteArray): Outcome<Unit> = writer.withLock {
        if (closed.get()) return@withLock failure(FailureCode.DISCONNECTED, "Terminal closed")
        try { transport.write(encodedBytes); Outcome.Success(Unit) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failure(FailureCode.IO, "PTY input failed") }
    }
    override suspend fun resize(size: TerminalSize): Outcome<Unit> = try {
        transport.resize(size); Outcome.Success(Unit)
    } catch (e: CancellationException) { throw e
    } catch (_: IllegalArgumentException) { failure(FailureCode.INVALID_INPUT, "Invalid terminal dimensions")
    } catch (_: Exception) { failure(FailureCode.IO, "PTY resize failed") }

    /** Exactly one raw stream consumer. The retained engine owns it; Views attach to the engine. */
    override suspend fun observeOutput(emit: suspend (ByteArray) -> Unit): Outcome<Unit> {
        if (!observing.compareAndSet(false, true)) return failure(FailureCode.CONFLICT, "Raw PTY stream already has an emulator consumer")
        try { for (bytes in output) emit(bytes); return Outcome.Success(Unit) }
        finally { observing.set(false) }
    }
    override suspend fun observeEvents(emit: suspend (ShellEvent) -> Unit): Outcome<Unit> {
        events.collect { emit(it) }
    }
    // Intentionally no guessed prompt, OSC7, /proc cwd acknowledgement or stdin injection.
    override suspend fun requestDirectory(requestId: NavigationRequestId, location: Location): Outcome<Unit> =
        failure(FailureCode.UNSUPPORTED, "System mksh has no authenticated empty-line control boundary; safe cwd synchronization is incomplete")
    override suspend fun requestSafeBoundary(requestId: NavigationRequestId): Outcome<Unit> =
        failure(FailureCode.UNSUPPORTED, "System mksh cannot acknowledge a safe empty-line boundary out of band")

    override suspend fun close(): Outcome<Unit> = withContext(NonCancellable) {
        if (closed.compareAndSet(false, true)) {
            reader.cancelAndJoin()
            transport.close() // HUP foreground + shell groups; bounded grace then KILL; waitpid reaps
            waiter.join()
            output.close()
        }
        Outcome.Success(Unit)
    }
}
