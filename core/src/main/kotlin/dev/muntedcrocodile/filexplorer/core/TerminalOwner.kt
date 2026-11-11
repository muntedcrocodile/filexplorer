package dev.muntedcrocodile.filexplorer.core

/** Public facts confer no authority. Tokens are resolved by the ACTUAL injected issuer. */
enum class OwnerRole { ACTIVE, RETAINED, ATTACHED }
data class ShellOwner(val session: SessionId, val context: Long, val generation: Long, val role: OwnerRole) {
    init { require(context in 1..999999999 && generation in 1..999999999) }
}
data class NativePosition(val owner: ShellOwner, val sequence: Long, val epoch: Long) {
    init { require(sequence in 1..999999999 && epoch in 1..999999999) }
}
sealed interface AddressEvidence {
    data class Known(val logical: AbsolutePath, val physical: AbsolutePath, val binding: ShellBinding) : AddressEvidence
    data class Unknown(val reason: String) : AddressEvidence
}
data class CwdObservation(val at: NativePosition, val address: AddressEvidence, val operationId: Long? = null)
enum class OwnerOperation { RETAIN, ATTACH, DETACH, REJOIN }
enum class OwnershipEffect { COMMITTED, CANCELLED, REJECTED }
data class OwnerRequest(val navigation: NavigationRequestId, val nativeId: Long, val operation: OwnerOperation,
    val expected: NativePosition, val destinationContext: Long, val address: AddressEvidence.Known)
data class OwnerReceipt(val request: OwnerRequest, val at: NativePosition, val outcome: OwnershipEffect,
    val from: ShellOwner, val to: ShellOwner?, val effectEpoch: Long?, val precedingSequence: Long?,
    val addressAtEffect: AddressEvidence.Known?, val reason: String)
data class DirectoryRequestFacts(val navigation: NavigationRequestId, val nativeId: Long,
    val observed: NativePosition, val source: AddressEvidence.Known, val target: AbsolutePath)
enum class DirectoryEffect { APPLIED, FAILED, CANCELLED, REJECTED }
data class DirectoryReceiptFacts(val request: DirectoryRequestFacts, val reportedAt: NativePosition,
    val admission: NativePosition?, val beforeEffectEpoch: Long?, val afterEffect: NativePosition?,
    val effect: DirectoryEffect, val nativeResult: Int?, val addressAtEffect: AddressEvidence, val reason: String)

// Implementing a marker or copying facts never grants membership in an issuer's ledger.
interface SessionLease
interface InputWriter
interface InputIntent
interface InputTicket
interface OwnerOperationToken
interface OwnerReceiptToken
interface DirectoryOperationToken
interface DirectoryReceiptToken
interface ObservationToken
interface NavigationCommitToken
interface JournalTransferToken
interface InitialAttachmentToken
data class InitialAttachmentFacts(val tab: TabId, val lease: SessionLease,
    val observation: CwdObservation, val shell: ShellSessionState.Live)
interface InitialAttachmentAuthority {
    suspend fun initialAttachment(tab: TabId, lease: SessionLease, expected: Location): Outcome<InitialAttachmentToken>
    fun resolveInitial(token: InitialAttachmentToken, tab: TabId, expected: Location): Outcome<InitialAttachmentFacts>
}
enum class InputOrigin { KEY, HARDWARE_KEY, IME, PASTE, EXTRA_KEY, TERMINAL_RESPONSE }
sealed interface InputWriteOutcome {
    data object Written : InputWriteOutcome
    data class Unknown(val reason: String) : InputWriteOutcome
    data class Refused(val failure: Failure) : InputWriteOutcome
}
sealed interface DirectoryStatus {
    data object Sent : DirectoryStatus
    data class Queued(val admission: NativePosition) : DirectoryStatus
    data class Unknown(val reason: String) : DirectoryStatus
    data class Refused(val reason: String) : DirectoryStatus
    data class Final(val facts: DirectoryReceiptFacts, val receipt: DirectoryReceiptToken) : DirectoryStatus
}
sealed interface OwnershipStatus {
    data object Sent : OwnershipStatus
    data object Queued : OwnershipStatus
    data class Unknown(val reason: String) : OwnershipStatus
    data class Refused(val reason: String) : OwnershipStatus
    data class Final(val facts: OwnerReceipt, val receipt: OwnerReceiptToken) : OwnershipStatus
}
data class DirectoryReported(val cursor: Long, val operation: DirectoryOperationToken, val status: DirectoryStatus)
sealed interface OwnerEvent {
    val cursor: Long
    data class Observed(override val cursor: Long, val observation: CwdObservation, val token: ObservationToken) : OwnerEvent
    data class Directory(override val cursor: Long, val operation: DirectoryOperationToken, val status: DirectoryStatus) : OwnerEvent
    data class Ownership(override val cursor: Long, val operation: OwnerOperationToken, val status: OwnershipStatus) : OwnerEvent
    data class ConsumeReported(override val cursor: Long, val nativeId: Long) : OwnerEvent
    data class ControlLost(override val cursor: Long, val session: SessionId, val reason: String) : OwnerEvent
    data class ParentExited(override val cursor: Long, val session: SessionId, val exitCode: Int?) : OwnerEvent
    data class InputUnknown(override val cursor: Long, val session: SessionId, val reason: String) : OwnerEvent
}
interface OwnerAuthority {
    fun resolve(token: OwnerReceiptToken, request: OwnerRequest): Outcome<OwnerReceipt>
    fun resolve(token: ObservationToken): Outcome<CwdObservation>
}
interface DirectoryAuthority {
    suspend fun enqueue(lease: SessionLease, request: DirectoryRequestFacts): Outcome<DirectoryOperationToken>
    fun resolve(operation: DirectoryOperationToken): Outcome<DirectoryStatus>
    fun resolve(receipt: DirectoryReceiptToken, request: DirectoryRequestFacts): Outcome<DirectoryReceiptFacts>
    suspend fun cancel(operation: DirectoryOperationToken): Outcome<Unit>
    suspend fun consume(receipt: DirectoryReceiptToken): Outcome<Unit>
    suspend fun observe(lease: SessionLease, afterCursor: Long, emit: suspend (DirectoryReported) -> Unit): Outcome<Unit>
}
data class NavigationCommitFacts(val tab: TabId, val request: NavigationRequestId, val source: ShellOwner,
    val target: Location, val terminal: TerminalAvailability, val shell: ShellSessionState,
    val lastObserved: CwdObservation?, val sourceIntentGeneration: Long)
interface NavigationAuthority {
    /** Resolve against current held references, pending request and local input-intent generation. */
    fun resolve(token: NavigationCommitToken, tab: TabId, request: NavigationRequestId): Outcome<NavigationCommitFacts>
}
sealed interface ReleaseDisposition {
    data object ReleasedReference : ReleaseDisposition
    data class Held(val reason: String) : ReleaseDisposition
    data object ClosedReaped : ReleaseDisposition
}
/** Historical metadata only. No PID, channel or token is reconstructed from these facts. */
data class TerminalRecoveryRecord(val identity: String, val kind: String, val session: String,
    val stage: String, val knownNativeOutcome: String?, val consumed: Boolean)
sealed interface TerminalRecoveryState {
    data class Ready(val records: List<TerminalRecoveryRecord>) : TerminalRecoveryState
    data class Blocked(val reason: String) : TerminalRecoveryState
}
/** Application/service owner; no Activity, replay, command string or implicit termination API. */
interface TerminalOwner : TerminalSessions, OwnerAuthority, DirectoryAuthority, NavigationAuthority, InitialAttachmentAuthority {
    suspend fun inspectRecovery(): TerminalRecoveryState
    suspend fun openLease(binding: ShellBinding, size: TerminalSize): Outcome<SessionLease>
    fun session(lease: SessionLease): Outcome<TerminalSession>
    /** Only an actually surviving registry capability, never reconstruction from a stored PID. */
    fun retainSurviving(id: SessionId): Outcome<SessionLease>
    /** Authenticated current observation only; never a safe-phase reservation. */
    suspend fun refresh(lease: SessionLease): Outcome<CwdObservation>
    fun registerWriter(lease: SessionLease, origin: InputOrigin): Outcome<InputWriter>
    fun beginInput(writer: InputWriter): Outcome<InputIntent>
    /** Only unencoded/refused intent; never discards an admitted byte ticket. */
    fun abandonInput(intent: InputIntent): Outcome<Unit>
    fun enqueueInput(intent: InputIntent, encodedBytes: ByteArray): Outcome<InputTicket>
    suspend fun flush(ticket: InputTicket): InputWriteOutcome
    suspend fun releaseWriter(writer: InputWriter): Outcome<Unit>
    suspend fun release(lease: SessionLease): Outcome<ReleaseDisposition>
    suspend fun enqueueOwnership(lease: SessionLease, request: OwnerRequest): Outcome<OwnerOperationToken>
    fun resolve(operation: OwnerOperationToken): Outcome<OwnershipStatus>
    suspend fun cancel(operation: OwnerOperationToken): Outcome<Unit>
    suspend fun consume(receipt: OwnerReceiptToken): Outcome<Unit>
    suspend fun retire(operation: DirectoryOperationToken): Outcome<DirectoryStatus>
    suspend fun retire(operation: OwnerOperationToken): Outcome<OwnershipStatus>
    /** Explicitly release a delivered observation token after the reducer has consumed it. */
    fun retireObservation(token: ObservationToken): Outcome<Unit>
    suspend fun observeOwner(lease: SessionLease, afterCursor: Long, emit: suspend (OwnerEvent) -> Unit): Outcome<Unit>
}
/** Bound to the retained session. Intent registration precedes emulator encoding/queueing. */
interface RegisteredTerminalInput {
    fun beginInput(origin: InputOrigin): Outcome<InputIntent>
    fun abandonInput(intent: InputIntent): Outcome<Unit>
    fun encodeInput(intent: InputIntent, encodedBytes: ByteArray): Outcome<InputTicket>
    suspend fun flushInput(ticket: InputTicket): InputWriteOutcome
}
