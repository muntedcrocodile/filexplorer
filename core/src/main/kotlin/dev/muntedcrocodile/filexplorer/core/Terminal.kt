package dev.muntedcrocodile.filexplorer.core

/** Unique per process/session incarnation; reattach retains it, replacement gets a new ID. */
@JvmInline value class SessionId(val value: String) { init { require(value.isNotBlank()) } }
/** Binding must be probed/authorized by the platform integration; SFTP alone proves no shell. */
sealed interface ShellBinding {
    data class Local(val directory: Location.Local) : ShellBinding
    data class Ssh(val directory: Location.Remote, val mappedShellPath: AbsolutePath) : ShellBinding {
        init { require(directory.endpoint.protocol == RemoteProtocol.SFTP) }
    }
}
enum class ShellUnavailableReason {
    NO_FILESYSTEM_SHELL, NOT_AUTHORIZED, PTY_REJECTED, SHELL_REJECTED,
    PATH_UNMAPPED, INTEGRATION_UNAVAILABLE, ACCESS_DENIED,
}
sealed interface TerminalAvailability {
    data class Available(val binding: ShellBinding) : TerminalAvailability
    data class Unavailable(val reason: ShellUnavailableReason, val explanation: String) : TerminalAvailability
}
sealed interface ShellSessionState {
    data object Absent : ShellSessionState
    data object Starting : ShellSessionState
    /** Foreground input stays enabled in both states; only explorer navigation waits. */
    data class Live(val id: SessionId, val boundary: ShellBoundary) : ShellSessionState
    data class Disconnected(val id: SessionId, val reattachPossible: Boolean) : ShellSessionState
    data class Exited(val id: SessionId, val exitCode: Int?) : ShellSessionState
    data class Failed(val failure: Failure) : ShellSessionState
}
enum class ShellBoundary { BUSY, SAFE }
sealed interface ShellEvent {
    data class StateChanged(val state: ShellSessionState) : ShellEvent
    /** Emitted only by authenticated parent-shell integration, with a validated path mapping. */
    data class DirectoryConfirmed(
        val sequence: Long, val binding: ShellBinding, val requestId: NavigationRequestId?,
    ) : ShellEvent
    data class SafeBoundaryAcknowledged(
        val sequence: Long, val binding: ShellBinding, val requestId: NavigationRequestId,
    ) : ShellEvent
}

enum class TerminalKey { ESCAPE, TAB, ENTER, BACKSPACE, DELETE, HOME, UP, END, PAGE_UP, LEFT, DOWN, RIGHT, PAGE_DOWN }
data class Modifiers(val control: Boolean = false, val alt: Boolean = false, val shift: Boolean = false)
/** Logical input for a native terminal emulator adapter; never shell-command strings.
 * Composition updates affect the IME overlay only. Only CommitText enters the PTY.
 * Adapter encodes keys/paste using current terminal modes (including bracketed paste).
 */
sealed interface TerminalInput {
    data class Compose(val text: String, val selectionStart: Int, val selectionEnd: Int) : TerminalInput
    data object CancelComposition : TerminalInput
    data class CommitText(val text: String, val modifiers: Modifiers = Modifiers()) : TerminalInput
    data class Paste(val text: String) : TerminalInput
    data class Key(val key: TerminalKey, val modifiers: Modifiers = Modifiers()) : TerminalInput
}
data class TerminalSize(val columns: Int, val rows: Int, val pixelWidth: Int, val pixelHeight: Int) {
    init { require(columns > 0 && rows > 0 && pixelWidth >= 0 && pixelHeight >= 0) }
}
sealed interface ExtraKey {
    data class Key(val key: TerminalKey) : ExtraKey
    data class Text(val text: String) : ExtraKey
    data object ControlLatch : ExtraKey
    data object AltLatch : ExtraKey
}
/** Exact reference order; native controls must preserve emulator focus and IME visibility. */
val terminalExtraKeyRows: List<List<ExtraKey>> = listOf(
    listOf(ExtraKey.Key(TerminalKey.ESCAPE), ExtraKey.Text("/"), ExtraKey.Text("-"), ExtraKey.Key(TerminalKey.HOME), ExtraKey.Key(TerminalKey.UP), ExtraKey.Key(TerminalKey.END), ExtraKey.Key(TerminalKey.PAGE_UP)),
    listOf(ExtraKey.Key(TerminalKey.TAB), ExtraKey.ControlLatch, ExtraKey.AltLatch, ExtraKey.Key(TerminalKey.LEFT), ExtraKey.Key(TerminalKey.DOWN), ExtraKey.Key(TerminalKey.RIGHT), ExtraKey.Key(TerminalKey.PAGE_DOWN)),
)
data class ModifierLatches(val control: Boolean = false, val alt: Boolean = false) {
    fun toggleControl() = copy(control = !control)
    fun toggleAlt() = copy(alt = !alt)
    /** Composition/paste do not consume the next-key latches. One committed key/text does. */
    fun apply(input: TerminalInput): Pair<ModifierLatches, TerminalInput> {
        fun merge(modifiers: Modifiers) = modifiers.copy(control = control || modifiers.control, alt = alt || modifiers.alt)
        return when (input) {
            is TerminalInput.Key -> ModifierLatches() to input.copy(modifiers = merge(input.modifiers))
            is TerminalInput.CommitText -> ModifierLatches() to input.copy(modifiers = merge(input.modifiers))
            else -> this to input
        }
    }
}

/** Implement using a native emulator component and a real local/remote PTY. Raw output goes
 * to the emulator; echo/password handling belongs to the PTY/program. Never log input bytes.
 * Session ownership outlives the Activity where Android permits; death never replays commands.
 */
interface TerminalSession {
    val id: SessionId
    suspend fun writeInput(encodedBytes: ByteArray): Outcome<Unit>
    suspend fun resize(size: TerminalSize): Outcome<Unit>
    suspend fun observeOutput(emit: suspend (ByteArray) -> Unit): Outcome<Unit>
    suspend fun observeEvents(emit: suspend (ShellEvent) -> Unit): Outcome<Unit>
    /** Queue an integration request, not bytes to stdin. Must not inject cd/newline/Ctrl+C.
     * Report a correlated acknowledgement only after shell-managed safe-boundary validation.
     * Silence, a prompt, OSC 7 or child cwd alone does not authenticate a safe boundary.
     */
    suspend fun requestDirectory(requestId: NavigationRequestId, location: Location): Outcome<Unit>
    /** Cross-context navigation waits here before handing off session ownership. A request
     * queues integration work; acknowledgement arrives through observeEvents, not guessed IO.
     */
    suspend fun requestSafeBoundary(requestId: NavigationRequestId): Outcome<Unit>
    suspend fun close(): Outcome<Unit>
}
interface TerminalSessions {
    suspend fun availability(location: Location): TerminalAvailability
    suspend fun open(binding: ShellBinding, size: TerminalSize, terminalType: String): Outcome<TerminalSession>
    suspend fun reattach(id: SessionId): Outcome<TerminalSession>
}

/** Adapter for an actual native emulator component, hosted by an Android View later.
 * Feed PTY bytes unchanged, and forward emitted bytes to TerminalSession.writeInput in order.
 * handleInput encodes keys using current cursor/keypad/paste modes; Compose changes the IME
 * overlay only. No app-generated echo or password capture. The renderer owns selection,
 * scrollback and alternate screens. Resize updates this model AND the live PTY window size.
 * Confine adapter calls to its documented owner thread; callbacks emit synchronously.
 */
interface TerminalEmulator {
    val terminalType: String // Advertise only the VT behavior this component really supports.
    fun acceptOutput(bytes: ByteArray)
    fun handleInput(input: TerminalInput, emit: (ByteArray) -> Unit)
    fun resize(size: TerminalSize)
}
