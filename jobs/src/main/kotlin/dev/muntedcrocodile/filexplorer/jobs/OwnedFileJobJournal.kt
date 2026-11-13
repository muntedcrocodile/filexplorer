package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

enum class OwnedFileJournalPhase { OPENING, READY, CLOSING, CLOSED, CLOSE_FAILED, FAILED }
data class OwnedFileJournalFacts(val id: String, val phase: OwnedFileJournalPhase, val retainedResources: Int, val failure: Failure?)

/** Captured before any journal metadata/lock/read/write IO; no path or FD authority. */
class OwnedFileJobJournalOpening internal constructor(private val actual: OwnedFileJobJournal) {
    fun snapshot(): OwnedFileJournalFacts = actual.snapshot()
    /** Synchronous IO-thread entry; an unknown actual close stays held. */
    fun close(): Outcome<Unit> = actual.closeOwned()
    suspend fun closeAndJoin(): Outcome<Unit> = withContext(NonCancellable) { withContext(Dispatchers.IO) { close() } }
}

/** Private journal over concrete gate-owned channels ONLY. No SQLite/plain-FD fallback.
 * The original JobJournal byte format is supplied by the engine, including its checksum.
 * This is store/resource continuity, not a complete graph seal or input disposition proof. */
class OwnedFileJobJournal private constructor(private val member: PrivateIoMember) : JobJournal {
    private class Held(val close: () -> Outcome<Unit>, val primary: Boolean = false) {
        var attempted = false
        var settled = false
    }
    private val state = Any()
    private val operations = ReentrantLock()
    private val id = UUID.randomUUID().toString()
    private var phase = OwnedFileJournalPhase.OPENING
    private var failure: Failure? = null
    private var poisoned = false
    private var operationFailure: Failure? = null
    private val held = ArrayList<Held>()
    private var initialEmpty = false
    private var actualBinding: PrivateIoStoreBinding? = null
    val opening = OwnedFileJobJournalOpening(this)
    val binding: PrivateIoStoreBinding get() = synchronized(state) { checkNotNull(actualBinding) }
    fun managedInputs(context: LocalStrictEvidenceContext,
        retainSession: (ManagedContentCatalogSession) -> Unit = {},
        onSessionReady: (ManagedContentCatalogSession) -> Unit = {}): ManagedInputFactory = synchronized(state) {
        check(phase == OwnedFileJournalPhase.READY && !poisoned)
        ManagedInputFactory(this, member, context, retainSession, onSessionReady)
    }
    /** Original Root factory hook only; existing managedInputs trailing-lambda ABI stays unchanged. */
    fun managedInputsWithRetirement(context:LocalStrictEvidenceContext,
        retainSession:(ManagedContentCatalogSession)->Unit={},onSessionReady:(ManagedContentCatalogSession)->Unit={},
        onInputRetired:(ManagedInputRetirement)->Unit):ManagedInputFactory=synchronized(state){
        check(phase==OwnedFileJournalPhase.READY&&!poisoned)
        ManagedInputFactory(this,member,context,retainSession,onSessionReady,onInputRetired)
    }
    internal fun acceptsManagedInputFactory(factory: ManagedInputFactory): Boolean = synchronized(state) {
        phase == OwnedFileJournalPhase.READY && !poisoned && factory.belongsTo(this)
    }

    fun jobEffects(retainSession:(JobEffectSession)->Unit={},onSessionReady:(JobEffectSession)->Unit={}):JobEffectFactory = synchronized(state){
        check(phase==OwnedFileJournalPhase.READY&&!poisoned)
        JobEffectFactory(this,member,retainSession,onSessionReady)
    }
    internal fun acceptsJobEffectFactory(factory:JobEffectFactory):Boolean = synchronized(state){
        phase==OwnedFileJournalPhase.READY&&!poisoned&&factory.belongsTo(this)
    }

    companion object {
        private const val MAX_BYTES = 64 * 1024 * 1024
        fun open(member: PrivateIoMember, retainOpening: (OwnedFileJobJournalOpening) -> Unit): OwnedFileJobJournal {
            val actual = OwnedFileJobJournal(member)
            try {
                retainOpening(actual.opening)
                actual.initialize()
                return actual
            } catch (primary: Throwable) {
                if (actual.closeOwned() is Outcome.Failed)
                    primary.addSuppressed(RetainedOwnedFileJournalOpening(actual.opening))
                throw primary
            }
        }
    }
    private fun retain(close: () -> Outcome<Unit>, primary: Boolean = false): Held = synchronized(state) {
        check(phase in setOf(OwnedFileJournalPhase.OPENING, OwnedFileJournalPhase.READY))
        check(held.size < 16) { "Journal resource capacity" }
        Held(close, primary).also { held += it }
    }
    private fun settled(record: Held) = synchronized(state) { record.settled = true; held.remove(record); Unit }
    private fun closeOne(record: Held): Boolean {
        synchronized(state) {
            if (record.settled) return true
            if (record.attempted) return false
            record.attempted = true
        }
        val result = try { record.close() } catch (_: Throwable) { Outcome.Failed(Failure(FailureCode.IO, "Private journal resource close unconfirmed")) }
        if (result is Outcome.Success) { settled(record); return true }
        synchronized(state) { if (failure == null) failure = Failure(FailureCode.IO, "Private journal resource close unconfirmed") }
        return false
    }
    private fun probe(name: String): PrivateIoProbe {
        var record: Held? = null
        val result = member.probe(name) { original -> record = retain(original::close) }
        // Concrete probe returns ONLY after its actual once-close acknowledgement.
        settled(checkNotNull(record))
        return result
    }
    private fun initialize() = operations.withLock {
        synchronized(state) { check(phase == OwnedFileJournalPhase.OPENING) }
        val oldOwner = probe("owner.lock")
        val owner = member.claimFile("owner.lock", PrivateIoFilePurpose.OWNER_LOCK) { actual -> retain(actual::close, primary = true) }
        actualBinding = member.bindStore(owner, this)
        val snapshot = probe("jobs.bin")
        if (oldOwner is PrivateIoProbe.Present && snapshot is PrivateIoProbe.Missing)
            throw IOException("Existing committed journal is missing; no empty reset")
        if (oldOwner is PrivateIoProbe.Missing && snapshot is PrivateIoProbe.Present)
            throw IOException("Private journal without original owner; no adoption")
        initialEmpty = snapshot is PrivateIoProbe.Missing
        forceDirectory()
        synchronized(state) { check(phase == OwnedFileJournalPhase.OPENING); phase = OwnedFileJournalPhase.READY }
    }
    private fun usable() = synchronized(state) { check(phase == OwnedFileJournalPhase.READY && !poisoned) { "Private journal unavailable" } }
    private inline fun <T> operation(block: () -> T): T = operations.withLock {
        usable()
        try { block() } catch (primary: Throwable) {
            synchronized(state) {
                poisoned = true
                operationFailure = Failure(FailureCode.IO, "Private journal operation failed; no replay")
                phase = OwnedFileJournalPhase.FAILED
            }
            throw primary
        }
    }
    private fun forceDirectory() {
        var record: Held? = null
        member.forceDirectory { actual -> record = retain(actual::close) }
        settled(checkNotNull(record)) // API returns only after actual sync and close.
    }
    override fun load(): ByteArray? = operation {
        when (val existing = probe("jobs.bin")) {
            is PrivateIoProbe.Missing -> if (initialEmpty) return@operation null else throw IOException("Committed journal disappeared")
            is PrivateIoProbe.Present -> if (existing.type != PrivateIoNodeType.REGULAR) throw IOException("Journal is not a regular private file")
        }
        var record: Held? = null
        var primary: Throwable? = null
        try {
            val file = member.claimFile("jobs.bin", PrivateIoFilePurpose.SNAPSHOT_READ) { actual -> record = retain(actual::close) }
            require(file.size() in 0..MAX_BYTES.toLong())
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(32768)
            var position = 0L
            while (true) {
                val length = minOf(buffer.size.toLong(), MAX_BYTES.toLong() - position + 1).toInt()
                val count = file.read(position, buffer, 0, length)
                if (count == -1) break
                if (count !in 1..length || position + count > MAX_BYTES) throw IOException("Invalid or excessive private journal read")
                output.write(buffer, 0, count); position += count
            }
            output.toByteArray()
        } catch (error: Throwable) { primary = error; throw error }
        finally {
            if (record != null && !closeOne(record!!)) {
                val error = RetainedOwnedFileJournalOpening(opening)
                if (primary == null) throw error else primary.addSuppressed(error)
            }
        }
    }
    override fun save(bytes: ByteArray) = operation {
        require(bytes.size <= MAX_BYTES)
        val owned = bytes.copyOf()
        var record: Held? = null
        var primary: Throwable? = null
        try {
            val file = member.claimFile("jobs.pending-${UUID.randomUUID()}", PrivateIoFilePurpose.TEMP_NEW) { actual -> record = retain(actual::close) }
            var offset = 0
            while (offset < owned.size) {
                val length = minOf(32768, owned.size - offset)
                val count = file.write(offset.toLong(), owned, offset, length)
                if (count !in 1..length) throw IOException("Invalid private journal write count")
                offset += count
            }
            file.force()
            var target: Held? = null
            member.replace(file, "jobs.bin") { actual -> target = retain(actual::close) }
            settled(checkNotNull(target))
            if (!closeOne(checkNotNull(record))) throw RetainedOwnedFileJournalOpening(opening)
            forceDirectory()
            initialEmpty = false
        } catch (error: Throwable) { primary = error; throw error }
        finally {
            owned.fill(0)
            if (record != null && !record!!.attempted && !closeOne(record!!)) {
                val error = RetainedOwnedFileJournalOpening(opening)
                if (primary == null) throw error else primary.addSuppressed(error)
            }
        }
    }
    fun snapshot(): OwnedFileJournalFacts = synchronized(state) { OwnedFileJournalFacts(id, phase, held.size, failure ?: operationFailure) }
    internal fun closeOwned(): Outcome<Unit> = operations.withLock {
        val plan = synchronized(state) {
            if (phase == OwnedFileJournalPhase.CLOSED) return Outcome.Success(Unit)
            if (phase == OwnedFileJournalPhase.CLOSE_FAILED) return Outcome.Failed(checkNotNull(failure))
            phase = OwnedFileJournalPhase.CLOSING
            held.toList().asReversed()
        }
        for (entry in plan.filter { !it.primary }) closeOne(entry)
        if (synchronized(state) { held.any { !it.primary } || failure != null }) return closeFailed()
        for (entry in plan.filter { it.primary }) if (!closeOne(entry)) return closeFailed()
        synchronized(state) { phase = OwnedFileJournalPhase.CLOSED }
        Outcome.Success(Unit)
    }
    private fun closeFailed(): Outcome<Unit> = synchronized(state) {
        if (failure == null) failure = Failure(FailureCode.IO, "Private journal closure unconfirmed")
        phase = OwnedFileJournalPhase.CLOSE_FAILED; Outcome.Failed(failure!!)
    }
    override fun close() { if (closeOwned() is Outcome.Failed) throw RetainedOwnedFileJournalOpening(opening) }
}

class RetainedOwnedFileJournalOpening(val opening: OwnedFileJobJournalOpening) : IOException("Actual private journal opening remains retained")
