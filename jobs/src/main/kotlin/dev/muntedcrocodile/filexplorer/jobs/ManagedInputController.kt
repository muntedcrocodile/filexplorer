package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import java.io.IOException
import java.util.IdentityHashMap
import java.util.UUID
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class ManagedInputFailure(val failure: Failure) : IOException(failure.message)

private class ManagedPreparationContext(val owner: ManagedInputController) :
    ThreadContextElement<ManagedPreparationContext?>, AbstractCoroutineContextElement(Key), NegativeRetirementContext {
    companion object Key : CoroutineContext.Key<ManagedPreparationContext> {
        private val active = ThreadLocal<ManagedPreparationContext?>()
        fun onThread() = active.get()
    }
    override fun updateThreadContext(context: CoroutineContext) = active.get().also { active.set(this) }
    override fun restoreThreadContext(context: CoroutineContext, oldState: ManagedPreparationContext?) { active.set(oldState) }
}

/** Original engine's private live catalog. A durable row/ref never reconstructs one of
 * these preparations, producer tickets, claim tickets or native session memberships. */
internal class ManagedInputController(private val factory: ManagedInputFactory,
    private val journal: JobJournal, private val rows: MutableMap<ManagedInputRef, ManagedInputRecord>,
    private val scope: CoroutineScope, private val change: suspend (() -> Unit) -> Unit) {
    private val monitor = Any()
    private val preparations = IdentityHashMap<Preparation, Unit>()
    private var session: ManagedContentCatalogSession? = null
    private var stopped = false

    fun open() {
        factory.requireJournal(journal)
        check(session == null)
        factory.open(this) { actual -> session = actual }
    }
    fun inspection(): List<ManagedInputStatus> = synchronized(monitor) { preparations.keys.map { it.snapshot() } }
    suspend fun retirementRefusal(): Failure? {
        val original = currentCoroutineContext()[ManagedPreparationContext] ?: ManagedPreparationContext.onThread()
        return if (original?.owner === this) failed("Managed preparation cannot retire its own catalog/task") else null
    }
    private fun failed(message: String) = Failure(FailureCode.IO, message)
    private inner class Preparation : ManagedInputPreparation, PreparedManagedInput {
        override val ref = ManagedInputRef(UUID.randomUUID().toString())
        val rawName = "managed-${ref.value}"
        val productionTicket = Any()
        var task: Deferred<PreparedManagedInput>? = null
        var producer: ManagedInputProducer? = null
        var committedSeal: ManagedInputSeal? = null
        var phase = ManagedPreparationPhase.RESERVED
        var failure: Failure? = null
        var abortRequested = false
        var taskAllocationUnknown = false
        override val seal: ManagedInputSeal get() = synchronized(monitor) { checkNotNull(committedSeal) }
        override fun snapshot() = synchronized(monitor) {
            ManagedInputStatus(ref, phase, committedSeal?.sha256, committedSeal?.sizeBytes, failure)
        }
        override fun abort() {
            val actual = synchronized(monitor) {
                // After admission, only the actual job control path can stop its input.
                if (phase in setOf(ManagedPreparationPhase.SEALED, ManagedPreparationPhase.CLAIMED, ManagedPreparationPhase.FROZEN)) return
                abortRequested = true; task
            }
            actual?.cancel()
        }
    }
    suspend fun prepare(bytes: ByteArray, retain: (ManagedInputPreparation) -> Unit): PreparedManagedInput {
        if (bytes.size > 32 * 1024 * 1024) throw ManagedInputFailure(Failure(FailureCode.UNSUPPORTED, "Private input exceeds preparation bound"))
        val owned = bytes.copyOf() // BEFORE any callback/dispatch; caller mutation cannot retarget input.
        val input = try { synchronized(monitor) {
            check(!stopped && session != null)
            if (preparations.size >= 64) throw ManagedInputFailure(Failure(FailureCode.UNSUPPORTED, "Managed input custody capacity reached"))
            Preparation().also { preparations[it] = Unit }
        } } catch (primary: Throwable) { owned.fill(0); throw primary }
        try { retain(input) } catch (primary: Throwable) {
            // Literal no-task/no-journal/no-native state. No effect has been dispatched.
            synchronized(monitor) { check(input.task == null && input.producer == null); preparations.remove(input) }
            owned.fill(0); throw primary
        }
        val negative = currentCoroutineContext().negativeRetirementContext()
        val task = try { scope.async(context = negative + ManagedPreparationContext(this), start = CoroutineStart.LAZY) {
            try {
                currentCoroutineContext().ensureActive()
                change {
                    check(!rows.containsKey(input.ref) && rows.size < 64)
                    rows[input.ref] = ManagedInputRecord(input.ref, input.rawName, owned.size.toLong(), ManagedInputPhase.PRODUCING)
                } // Actual durable PRODUCING commit BEFORE native registration/CREATE.
                synchronized(monitor) { input.phase = ManagedPreparationPhase.PRODUCING }
                val producer = checkNotNull(session).beginProducing(this@ManagedInputController,
                    input.productionTicket, input.rawName, owned.size.toLong()) { actual ->
                    synchronized(monitor) { check(input.producer == null); input.producer = actual }
                }
                var offset = 0
                while (offset < owned.size) {
                    currentCoroutineContext().ensureActive()
                    val n = producer.write(owned, offset, minOf(32768, owned.size - offset))
                    check(n in 1..minOf(32768, owned.size - offset)); offset += n
                }
                currentCoroutineContext().ensureActive()
                val actual = producer.seal()
                val exposed = ManagedInputSeal(input.ref, actual.source, actual.sha256, actual.sizeBytes)
                change {
                    val original = rows.getValue(input.ref)
                    check(original.phase == ManagedInputPhase.PRODUCING)
                    rows[input.ref] = original.copy(phase = ManagedInputPhase.SEALED, source = exposed.source,
                        sha256 = exposed.sha256, sizeBytes = exposed.sizeBytes)
                } // No source Location escapes BEFORE this acknowledged SEALED commit.
                synchronized(monitor) { input.committedSeal = exposed; input.phase = ManagedPreparationPhase.SEALED }
                input
            } catch (primary: Throwable) {
                synchronized(monitor) { input.phase = ManagedPreparationPhase.UNKNOWN; input.failure = failed("Original managed preparation retained") }
                withContext(NonCancellable) {
                    try { change { rows[input.ref]?.let { rows[input.ref] = it.copy(phase = ManagedInputPhase.UNKNOWN) } } }
                    catch (_: Throwable) { primary.addSuppressed(ContentCloseException(failed("Managed preparation journal acknowledgement held"))) }
                }
                throw primary
            } finally { owned.fill(0) }
        } } catch (primary: Throwable) {
            owned.fill(0)
            synchronized(monitor) { input.taskAllocationUnknown = true; input.phase = ManagedPreparationPhase.UNKNOWN; input.failure = failed("Managed task allocation unconfirmed") }
            throw primary
        }
        val abort = synchronized(monitor) { input.task = task; stopped || input.abortRequested }
        // A cancelled LAZY task never enters its body/finally. Completion still wipes its copy.
        task.invokeOnCompletion { owned.fill(0) }
        if (abort) task.cancel() else task.start()
        return try { task.await() } catch (primary: Throwable) {
            task.cancel()
            withContext(NonCancellable) {
                task.join() // Actual producer completion, not abort scheduling or its own task.
                val actual = synchronized(monitor) { input.producer }
                // Discarded SEALED delivery keeps its immutable input; never freeze/delete
                // an original successfully prepared value merely because delivery was lost.
                if (actual != null && synchronized(monitor) { input.committedSeal == null }) try {
                    val result = actual.freezeAndJoin()
                    if (result is Outcome.Failed) primary.addSuppressed(ContentCloseException(result.failure))
                } catch (_: Throwable) { primary.addSuppressed(ContentCloseException(failed("Actual managed producer closure held"))) }
            }
            throw primary
        }
    }
    /** Validate process-local SAME object before any metadata, plan or credential IO. */
    fun selected(admission: ManagedInputAdmission): Pair<ManagedInputRef, ManagedInputSeal> = synchronized(monitor) {
        val actual = admission as? ManagedInputController.Preparation
            ?: throw ManagedInputFailure(Failure(FailureCode.INVALID_INPUT, "Foreign managed input admission"))
        if (stopped || !preparations.containsKey(actual) || actual.phase != ManagedPreparationPhase.SEALED || actual.abortRequested)
            throw ManagedInputFailure(Failure(FailureCode.CHANGED, "Original managed preparation unavailable or already used"))
        actual.ref to checkNotNull(actual.committedSeal)
    }
    suspend fun closeAndJoin(): Outcome<Unit> {
        retirementRefusal()?.let { return Outcome.Failed(it) } // BEFORE any admission stop/signal/join/NC.
        val actual = synchronized(monitor) { stopped = true; preparations.keys.toList() }
        actual.forEach { it.abort() }
        for (input in actual) synchronized(monitor) { input.task }?.join()
        var failure: Failure? = null
        for (input in actual) {
            var inputFailure = synchronized(monitor) { if (input.taskAllocationUnknown) input.failure else null }
            val producer = synchronized(monitor) { input.producer }
            if (producer != null) {
                val result = producer.freezeAndJoin()
                if (result is Outcome.Failed) inputFailure = inputFailure ?: result.failure
            }
            failure = failure ?: inputFailure
            synchronized(monitor) { input.phase = if (inputFailure == null) ManagedPreparationPhase.FROZEN else ManagedPreparationPhase.UNKNOWN
                if (input.failure == null) input.failure = inputFailure }
        }
        return failure?.let { Outcome.Failed(it) } ?: Outcome.Success(Unit)
    }
}
