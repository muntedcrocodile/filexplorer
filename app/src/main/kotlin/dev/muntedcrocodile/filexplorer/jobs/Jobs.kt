// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import android.content.Context
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.remote.LocalNetwork
import dev.muntedcrocodile.filexplorer.remote.Remote
import dev.muntedcrocodile.filexplorer.remote.RemoteCancellation
import dev.muntedcrocodile.filexplorer.remote.Ssh
import dev.muntedcrocodile.filexplorer.remote.withRemoteCancellation
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInput
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.logging.Logger
import java.util.zip.CRC32

enum class JobStatus { QUEUED, RUNNING, PAUSED, WAITING, COMPLETED, COMPLETED_WITH_ISSUES, FAILED, CANCELLED;
    val finished get() = this == COMPLETED || this == COMPLETED_WITH_ISSUES || this == FAILED || this == CANCELLED
}

enum class CancelStatus { CANCELLING, CANCELLED, NOT_CANCELLED }

enum class ItemOutcome { DONE, SKIPPED, FAILED }

data class ItemResult(val name: String, val outcome: ItemOutcome, val message: String? = null) {
    fun toJson(): JSONObject = JSONObject().put("name", name).put("outcome", outcome.name).put("message", message)
    companion object {
        fun fromJson(o: JSONObject) = ItemResult(o.getString("name"), ItemOutcome.valueOf(o.getString("outcome")), o.optString("message").takeIf { it.isNotEmpty() && it != "null" })
    }
}

enum class ConflictChoice { REPLACE, SKIP, KEEP_BOTH, CANCEL }
data class ConflictDecision(val choice: ConflictChoice, val applyToAll: Boolean = false)

/** A question shown to the user while a job waits. */
data class ConflictQuestion(val existing: Entry, val incomingName: String, val incoming: Entry?, val answer: CompletableDeferred<ConflictDecision>)

data class JobSnapshot(
    val id: String,
    val kind: String,
    val title: String,
    val status: JobStatus,
    val bytesDone: Long = 0,
    val bytesTotal: Long? = null,
    val itemsDone: Int = 0,
    val itemsTotal: Int? = null,
    val current: String? = null,
    val results: List<ItemResult> = emptyList(),
    val error: String? = null,
    val created: Long = System.currentTimeMillis(),
    val finished: Long? = null,
    val question: ConflictQuestion? = null,
    /** The user's answer for all further conflicts of this job. Without one, the job asks. */
    val conflictChoice: ConflictChoice? = null,
    // The question that [conflictChoice] answered.
    val conflictSeen: ConflictSeen? = null,
    val recovered: Boolean = false,
    /** Recovery just paused a previously active job. Only used to initialise notifications. */
    val pausedOnLoad: Boolean = false,
    /** Derived once from the immutable spec. Not part of the journal format. */
    val remoteBindings: List<Location.Remote> = emptyList(),
    /**
     * The folders a paused job can't confirm. Resume must show them all first, because [current] can be cut
     * off, name only their number or say something else. Derived from the job's state, not a part of the
     * snapshot in the journal.
     */
    val foldersToCheck: List<String> = emptyList(),
    /** How many [results] failed or were skipped, so that a screen need not count them. Not part of the journal format. */
    val failedItems: Int = results.count { it.outcome == ItemOutcome.FAILED },
    val skippedItems: Int = results.count { it.outcome == ItemOutcome.SKIPPED },
    /** Cancelled durably, but the worker has not ended. Journalled as CANCELLED (ADR-0025). */
    val cancelling: Boolean = false,
    /** With [cancelling]: stopped because it could not be saved, not by the user. Ends as FAILED. */
    val failing: Boolean = false,
    /** With [cancelling]: the worker took too long, so other jobs have its slot. Not part of the journal format. */
    val outOfTime: Boolean = false,
) {
    /** At work for the user, unlike a worker that is stuck after Cancel. */
    val running get() = status == JobStatus.RUNNING && !outOfTime
}

private const val CANCELLED_MESSAGE = "Cancelled. Completed items were kept."
private const val STILL_CANCELLING = "Waiting for storage to answer. Other jobs can start."
private const val UNSAVED_MESSAGE = "Could not save the job checkpoint."

internal const val UNAVAILABLE_REMOTE = "Remote location unavailable. Check the connection and create a new plan."

/** Puts the unavailable-remote note in front of [current] without losing a restart confirmation. */
internal fun withRemoteNote(current: String?): String =
    if (current?.startsWith(UNAVAILABLE_REMOTE) == true) current else listOfNotNull(UNAVAILABLE_REMOTE, current).joinToString(" ")

/** [current] without the unavailable-remote note, for a job whose bindings match again. */
fun withoutRemoteNote(current: String?): String? = current?.removePrefix(UNAVAILABLE_REMOTE)?.trim()?.ifEmpty { null }

// Include nested archive containers and frozen delete plans. Keep one root per
// endpoint/account regardless of how many files the job names.
internal fun remoteBindings(spec: JSONObject): List<Location.Remote> {
    val bindings = linkedMapOf<Pair<String, String?>, Location.Remote>()
    fun collect(value: Any?) {
        when (value) {
            is JSONObject -> if (value.optString("k") == "remote") {
                val id = value.optString("conn")
                val fingerprint = value.optString("fingerprint", "").ifEmpty { null }
                bindings.getOrPut(id to fingerprint) {
                    Location.Remote(id, "/", value.optString("label", id), fingerprint)
                }
            } else value.keys().forEach { collect(value.opt(it)) }
            is JSONArray -> for (index in 0 until value.length()) collect(value.opt(index))
        }
    }
    collect(spec)
    return bindings.values.toList()
}

/** What a running job may do. All long loops must call [checkpoint] regularly. */
interface JobContext {
    val id: String
    val appContext: Context
    /** Suspends while paused; throws CancellationException when cancelled. */
    suspend fun checkpoint()
    // [itemsDone] counts finished items, never the current one. Count an item here before its result or state is
    // saved: every save and every question carries the latest progress, so the journal and the screen agree with it.
    fun progress(bytesDone: Long, bytesTotal: Long?, itemsDone: Int, itemsTotal: Int?, current: String?)
    fun result(item: ItemResult)
    /** Append [result] and commit the current [state] together. In-memory contexts already own state. */
    fun commit(result: ItemResult) = this.result(result)
    /** As [commit], comparing only the changed subtrees specified by [paths]. */
    fun commit(result: ItemResult, vararg paths: List<String>) = commit(result)
    /** Previous results (after recovery) so completed items are not repeated. */
    val previousResults: List<ItemResult>
    /** Asks the user (or applies an earlier "apply to all" choice). */
    suspend fun resolveConflict(existing: Entry, incomingName: String, incoming: Entry?): ConflictDecision
    /** Durable per-job state; call [saveState] after each completed item/phase. */
    val state: JSONObject
    fun saveState()
    /** Each path names literal keys (decimal indices inside arrays). No paths selects all state. */
    fun saveState(vararg paths: List<String>) = saveState()
    /** Lets [millis] pass. Ends early only by throwing CancellationException. */
    suspend fun waitFor(millis: Long) = delay(millis)
    /**
     * As [waitFor], for a wait on something outside the device, such as a server that can't be reached.
     * Other jobs may run meanwhile and the device may sleep. The caller must hold no connection.
     */
    suspend fun rest(millis: Long) = waitFor(millis)
    /** The clocks that [waitFor] is used with. */
    fun nanoTime(): Long = System.nanoTime()
    fun currentTimeMillis(): Long = System.currentTimeMillis()
    /** True when this run resumes a job interrupted by process death. */
    val recovered: Boolean
}

/** Cause of an INVALID filesystem error when a worker cannot trust a saved checkpoint. The pause shows [prompt]. */
internal open class InvalidCheckpoint(
    val prompt: String = "Recovery uncertain. Check completed work before choosing Resume.",
) : Exception()

/**
 * An uncertain checkpoint that an explicit Resume may confirm. The pause shows [prompt],
 * which must say what Resume will do. [names] has the name of each of the [requested] items,
 * and Resume counts only for a user who was shown that list ([JobSnapshot.foldersToCheck]).
 * With the pause the queue records [RESUME_CONFIRMATION] as
 * {"requested": [...], "given": [...], "names": [...]}, keeping the worker's earlier [given] items. Only the user's Resume moves requested items to given.
 * The worker consumes the record when it proceeds and pauses again on any later uncertainty.
 */
internal class ConfirmableCheckpoint(
    prompt: String,
    val requested: List<String>,
    val given: List<String> = emptyList(),
    val names: List<String> = emptyList(),
) : InvalidCheckpoint(prompt) {
    init { require(names.size == requested.size) { "Each requested item needs a name" } }
}

internal const val RESUME_CONFIRMATION = "resumeConfirmation"

/** A kind of job. [run] must be restartable from [JobContext.state]. */
interface JobKind {
    val kind: String
    /** False for a job that only reads. */
    val changesFiles: Boolean get() = true
    suspend fun run(spec: JSONObject, ctx: JobContext)
    /** A completed copy can still leave a move unfinished. Read only the saved state. */
    fun hasIncompleteItems(state: JSONObject): Boolean = false
    /** What a job says after a restart, or when Android stops it, if it can't go on any more, or null. Read only what is saved on the device. */
    fun deadEnd(id: String, spec: JSONObject, state: JSONObject): String? = null
    /** Release job-scoped resources after the final worker exits, including cancellation before launch. */
    fun onTerminal(spec: JSONObject) = Unit
    /** As [onTerminal], for resources held under the job's own [id]. */
    fun onEnded(id: String) = Unit
    /** As [onTerminal], with the end result and what the job last saved. Runs on the queue's thread. */
    fun onEnded(job: JobSnapshot, state: JSONObject) = Unit
}

/** Runs [refresh] however a run of [job] ends: a failed or cancelled one may have changed files too. */
internal class RefreshingJob(private val job: JobKind, private val refresh: () -> Unit) : JobKind by job {
    override suspend fun run(spec: JSONObject, ctx: JobContext) = try {
        job.run(spec, ctx)
    } finally {
        refresh()
    }
}

/** The journal directory and its contents are first touched on the queue thread. */
object JobManager {
    private val kinds = ConcurrentHashMap<String, JobKind>()
    private lateinit var queue: JobQueue
    val jobs get() = queue.jobs
    val loaded: StateFlow<Boolean> get() = queue.loaded

    fun register(kind: JobKind) {
        kinds[kind.kind] = if (kind.changesFiles) RefreshingJob(kind) { Workspace.refreshShowing(null) } else kind
    }

    @Synchronized
    fun start(context: Context) {
        if (::queue.isInitialized) return
        val app = context.applicationContext
        queue = JobQueue({ JobJournal(File(app.filesDir, "jobs")) }, kinds, JobService.controller(app), { app },
            wakeLock = PartialWakeLock(app))
        queue.start()
    }

    suspend fun submit(kind: String, title: String, spec: JSONObject, id: String = UUID.randomUUID().toString()) =
        queue.submit(kind, title, spec, id)
    fun pause(id: String) = queue.pause(id)
    fun resume(id: String, shown: List<String> = emptyList()) = queue.resume(id, shown)

    /**
     * The user tapped Resume, after seeing [JobSnapshot.foldersToCheck] of [job] if it has any.
     * Asks for access to the local network first if [job] waits for it.
     */
    fun resumeTapped(job: JobSnapshot) {
        val servers = job.remoteBindings.mapNotNull { Remote.store.get(it.connectionId) }
        if (servers.isEmpty() || !LocalNetwork.missing()) return resume(job.id, job.foldersToCheck)
        taps.launch { if (LocalNetwork.mayResume(job.current, servers)) resume(job.id, job.foldersToCheck) }
    }
    private val taps = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    fun cancel(id: String) = queue.cancel(id)
    fun clearFinished() = queue.clearFinished()
    fun remove(id: String) = queue.remove(id)
    fun hasActiveJobs() = jobs.value.any { !it.status.finished }
}

internal interface JobForeground {
    fun start(session: ForegroundSession)
    fun stop(session: ForegroundSession)
}

internal class ForegroundSession(
    val promoted: () -> Unit,
    private val onUnavailable: (String) -> Unit,
) {
    @Volatile var revoked = false
        private set

    // Revoke on the service thread, before stopSelf. Never wait here for journal IO.
    @Synchronized
    fun unavailable(reason: String) {
        if (revoked) return
        revoked = true
        onUnavailable(reason)
    }

    // Observe revocation only after the owner has been sent the interruption command.
    @Synchronized
    fun checkActive() {
        if (revoked) throw CancellationException("Foreground service stopped")
    }
}

/**
 * One serial IO owner orders recovery, UI commands and every journal mutation.
 * Workers can block on a required commit. The owner never waits on a worker.
 * A queued job has no worker to cancel until both promotion and a slot are available.
 */
internal class JobQueue(
    journalFactory: () -> JobJournal,
    private val kinds: Map<String, JobKind>,
    private val foreground: JobForeground,
    private val app: () -> Context,
    private val owner: ExecutorService = Executors.newSingleThreadExecutor(),
    /** How long a cancelled worker may clean up before its connections are closed, then to report. */
    private val unwindLimit: suspend () -> Unit = { delay(30_000) },
    private val abortMillis: Long = 5_000,
    private val wakeLock: JobWakeLock = JobWakeLock.None,
    /**
     * How long a running worker may give no sign of life and still keep the device awake. Loops over
     * a file's bytes report through checkpoints or [SignOfLife]. A single call can't, and closing an
     * SFTP upload may take 10 minutes while the server stores it.
     */
    private val stallMillis: Long = 900_000,
    private val matches: (Location.Remote) -> Boolean = { Remote.store.matches(it) },
) {
    private val journal by lazy(journalFactory)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Jobs that wait in [ContextImpl.hold]. Each keeps one of the app's threads. Further ones start over from their checkpoint. */
    private val held = AtomicInteger()
    internal var maxHolds = 16
    // The UI can register intent while the owner is blocked in an unrelated fsync.
    // Only registration and final admission share a lock, never journal IO.
    private val cancelling = ConcurrentHashMap<String, MutableStateFlow<CancelStatus>>()
    private val tasks = linkedMapOf<String, Task>()
    private val snapshots = MutableStateFlow<List<JobSnapshot>>(emptyList())
    val jobs: StateFlow<List<JobSnapshot>> = snapshots.asStateFlow()
    private val ready = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = ready.asStateFlow()
    private var session: ForegroundSession? = null
    private var promoted = false
    /** Extends the wake lock and looks for silent workers. Not null exactly while the lock is held. */
    private var awake: Job? = null

    private class Task(val record: JobRecord, val restored: Boolean = false) {
        val bindings = remoteBindings(record.spec)
        val snapshot get() = record.snapshot
        val runnable = MutableStateFlow(false)
        private var namesRecord: JSONArray? = null
        private var names = emptyList<String>()
        @Volatile var admission: ForegroundSession? = null
        var resumeFromCheckpoint = restored
        var worker: Job? = null
        /** Created with [worker]. Volatile because the worker reads it at a checkpoint. */
        @Volatile var remote: RemoteCancellation? = null
        var deadline: Job? = null
        var cancelResult: MutableStateFlow<CancelStatus>? = null
        /** The worker checked storage itself and reported what remains. */
        var leftoversReported = false
        /** What a resumed job that failed may have left. Saved only with its final record, as part of the error. */
        var leftNames: String? = null
        /** Its record can't be written. Changes stay in memory until the final record is tried. */
        var unsaved = false
        /**
         * The queue could not save the job, and the worker may not know yet. A worker saves before
         * it changes a file, so its next save must stop it even though that one succeeds in memory.
         */
        var refuseSave = false
        var slot = false
        /** In [JobContext.rest], without a slot. */
        var resting = false
        var interrupted = false
        var removed = false
        /** When the worker last reported through [JobQueue.signOfLife]. */
        @Volatile var lastSign = 0L
        /** Silent for too long to keep the device awake. Set by the owner, cleared by the next sign. */
        @Volatile var stalled = false

        /** See [JobSnapshot.foldersToCheck]. Publishing asks often, so the list is made once per record. */
        fun foldersToCheck(): List<String> {
            if (snapshot.status != JobStatus.PAUSED) return emptyList()
            val saved = record.state.optJSONObject(RESUME_CONFIRMATION)?.optJSONArray("names")
            if (saved !== namesRecord) {
                namesRecord = saved
                names = saved?.let { array -> List(array.length()) { array.getString(it) } }.orEmpty()
            }
            return names
        }

        fun signOfLife() {
            lastSign = System.nanoTime()
            stalled = false
        }
    }

    private fun command(action: () -> Unit) = owner.execute {
        action()
        schedule()
        publish()
    }

    private fun publish() {
        snapshots.value = tasks.values.filterNot { it.removed }.map {
            val folders = it.foldersToCheck()
            val snapshot = if (it.bindings.isEmpty() && folders.isEmpty()) it.snapshot
                else it.snapshot.copy(remoteBindings = it.bindings, foldersToCheck = folders)
            // Extract can name an interrupted upload in addition to the member it failed to write.
            // Keep every warning, but use the member count that produced the extraction summary.
            if (snapshot.kind == "archive.extract" &&
                (snapshot.status == JobStatus.COMPLETED_WITH_ISSUES || snapshot.status == JobStatus.COMPLETED))
                snapshot.copy(failedItems = it.record.state.optInt("failed", snapshot.failedItems),
                    skippedItems = it.record.state.optInt("skipped", snapshot.skippedItems))
            else snapshot
        }.sortedByDescending { it.created }
        // Answer a cancellation only once the final status is visible.
        for (task in tasks.values) {
            val result = task.cancelResult ?: continue
            if (!task.snapshot.status.finished) continue
            task.cancelResult = null
            result.value = if (task.snapshot.status == JobStatus.CANCELLED) CancelStatus.CANCELLED else CancelStatus.NOT_CANCELLED
            cancelling.remove(task.snapshot.id, result)
        }
    }

    fun start() = owner.execute {
        val records = try {
            journal.load()
        } catch (e: Exception) {
            listOf(journal.failure("Cannot read the job journal"))
        }
        for (record in records.sortedBy { it.snapshot.created }) {
            val s = record.snapshot
            val task = Task(record, restored = true)
            tasks[s.id] = task
            if (s.cancelling) settleAfterCrash(task)
            if (s.status.finished) continue
            // Do not rewrite the verified prefix until an explicit Resume or Cancel.
            val restart = when {
                record.recoveryUncertain -> "Recovery uncertain. Check completed work before choosing Resume."
                s.kind == "ops.delete" -> "Choose Resume to confirm deletion after restart."
                else -> null
            }
            val confirmation = if (task.bindings.all(matches)) restart else withRemoteNote(restart)
            val paused = confirmation != null || s.status == JobStatus.PAUSED
            record.snapshot = s.copy(status = if (paused) JobStatus.PAUSED else JobStatus.QUEUED,
                recovered = false, pausedOnLoad = paused && s.status != JobStatus.PAUSED,
                current = confirmation ?: (if (paused) kinds[s.kind]?.deadEnd(s.id, record.spec, record.state) else null) ?: s.current)
        }
        schedule()
        publish()
        ready.value = true
    }

    /** [id] is new. The caller chooses it when it has to give the job something first. */
    suspend fun submit(kind: String, title: String, spec: JSONObject, id: String = UUID.randomUUID().toString()): String {
        require(kind in kinds) { "Unknown job kind $kind" }
        val snapshot = JobSnapshot(id, kind, title, JobStatus.QUEUED)
        val accepted = CompletableDeferred<String>()
        command {
            try {
                val task = Task(JobRecord(snapshot, spec))
                tasks[id] = task
                if (commit(task, snapshot)) accepted.complete(id)
                else accepted.completeExceptionally(IOException(task.snapshot.error))
            } catch (e: Throwable) {
                // Never leave the caller suspended without an answer.
                accepted.completeExceptionally(e)
                throw e
            }
        }
        // The caller can suspend on Main. Only the journal owner writes and syncs the file.
        return accepted.await()
    }

    fun pause(id: String) = command {
        val task = tasks[id] ?: return@command
        if (task.snapshot.status.finished || task.snapshot.cancelling || task.snapshot.status == JobStatus.PAUSED) return@command
        task.runnable.value = false
        commit(task, task.snapshot.copy(status = JobStatus.PAUSED))
    }

    /**
     * [shown] is the list of folders the user saw. Another list, or none, confirms nothing, so the job pauses
     * again. So does a request without names, as 1.1.1 saved it. The new pause then has the list.
     */
    fun resume(id: String, shown: List<String> = emptyList()) = command {
        val task = tasks[id] ?: return@command
        if (task.snapshot.status != JobStatus.PAUSED) return@command
        if (!task.bindings.all(matches)) {
            // No resume acknowledgement and no rewrite of an uncertain recovery prefix.
            task.record.snapshot = task.snapshot.copy(current = withRemoteNote(task.snapshot.current))
            return@command
        }
        // Only this command can turn a recorded request into the worker's one-shot confirmation.
        val pending = task.record.state.optJSONObject(RESUME_CONFIRMATION)
        val requested = pending?.optJSONArray("requested")
        if (task.worker == null && requested != null && shown.isNotEmpty() && task.foldersToCheck() == shown) {
            val given = JSONArray(pending.optJSONArray("given")?.toString() ?: "[]")
            for (i in 0 until requested.length()) given.put(requested.get(i))
            task.record.confirmation(JSONObject().put("given", given))
        }
        val status = when {
            task.snapshot.question != null -> JobStatus.WAITING
            task.slot && !task.interrupted -> JobStatus.RUNNING
            else -> JobStatus.QUEUED
        }
        if (commit(task, task.snapshot.copy(status = status, current = null)) && status == JobStatus.RUNNING) {
            task.signOfLife()
            task.runnable.value = true
        }
    }

    /**
     * CANCELLED acknowledges a durable terminal frame. A running worker first gets a durable
     * intent, then a bounded time to put files back and report what remains (ADR-0025). After
     * that time it loses its slot, but the job stays CANCELLING until the worker has ended.
     */
    fun cancel(id: String): StateFlow<CancelStatus> {
        val result = MutableStateFlow(CancelStatus.CANCELLING)
        synchronized(cancelling) {
            cancelling.putIfAbsent(id, result)?.let { return it.asStateFlow() }
        }
        command {
            val task = tasks[id]
            if (task == null) {
                result.value = CancelStatus.NOT_CANCELLED
                cancelling.remove(id, result)
                return@command
            }
            task.cancelResult = result // answered by publish once the job has finished
            if (task.snapshot.status.finished) return@command
            if (task.snapshot.cancelling) return@command // already stopping, because it could not be saved
            val worker = task.worker
            if (worker == null) return@command finishCancelled(task)
            stop(task, worker)
            if (commit(task, cancelIntent(task))) task.signOfLife()
        }
        return result.asStateFlow()
    }

    /** Ends the job's work, then gives the worker a bounded time to put files back and report. */
    private fun stop(task: Task, worker: Job) {
        // Close connections the job is waiting on, except one that is replacing a file.
        task.remote?.unwind()
        worker.cancel()
        task.interrupted = false
        if (task.deadline != null) return
        task.deadline = scope.launch {
            unwindLimit()
            task.remote?.abort()
            delay(abortMillis)
            command {
                if (task.worker !== worker || !task.snapshot.cancelling) return@command
                // The worker may never return. Other jobs must not wait for its slot.
                task.slot = false
                // It may also return and still change files, so a cancelled job is not over yet.
                if (task.snapshot.failing) finishCancelled(task)
                else task.record.snapshot = task.snapshot.copy(current = STILL_CANCELLING, outOfTime = true)
            }
        }
    }

    // The journal records this as CANCELLED, so a crash from here on can never resume the job.
    private fun cancelIntent(task: Task) = task.snapshot.copy(status = JobStatus.RUNNING, cancelling = true,
        finished = System.currentTimeMillis(), current = null, question = null, error = CANCELLED_MESSAGE)

    /**
     * Ends a job that was cancelled or could not be saved. Never looks at storage. Without the
     * worker's own report, every journalled name may remain.
     */
    private fun finishCancelled(task: Task) {
        task.leftNames = null // results name them instead
        if (!task.leftoversReported) {
            val leftovers = Leftovers.find(task.record.spec, task.record.state, task.snapshot.results, Leftovers.UNKNOWN)
            for (item in leftovers) {
                if (!task.snapshot.cancelling) task.record.snapshot = cancelIntent(task)
                task.record.stage(item = item)
                commit(task, task.snapshot)
                if (task.snapshot.status.finished) return // it could not be saved, and that has named the rest
            }
        }
        finish(task, if (task.snapshot.failing) JobStatus.FAILED else JobStatus.CANCELLED, stoppedMessage(task))
    }

    private fun stoppedMessage(task: Task, unsaved: Boolean = task.snapshot.failing): String {
        val message = if (unsaved) UNSAVED_MESSAGE else CANCELLED_MESSAGE
        return if (task.snapshot.results.none { it.outcome == ItemOutcome.FAILED }) message else "$message Check the failed items."
    }

    /**
     * The process died while the worker cleaned up, or could not save the job at all. Do no
     * work, only name what may remain.
     */
    private fun settleAfterCrash(task: Task) {
        for (item in Leftovers.find(task.record.spec, task.record.state, task.snapshot.results, Leftovers.UNKNOWN)) {
            task.record.stage(item = item)
        }
        task.record.snapshot = task.snapshot.copy(status = if (task.snapshot.failing) JobStatus.FAILED else JobStatus.CANCELLED,
            cancelling = false, failing = false, current = null, error = stoppedMessage(task))
        try {
            journal.write(task.record)
        } catch (e: Exception) {
            // The record on disk still can't resume. The next start tries again.
            Logger.getLogger("FXJobs").warning("Could not settle stopped job ${task.snapshot.id}: ${e.javaClass.simpleName}")
        }
    }

    fun clearFinished() = command { tasks.keys.toList().forEach(::removeFinished) }
    fun remove(id: String) = command { removeFinished(id) }

    private fun removeFinished(id: String) {
        val task = tasks[id] ?: return
        if (!task.snapshot.status.finished) return
        try {
            journal.remove(id)
            // A cancelled worker may still be unwinding a blocking operation.
            // Keep counting its slot until its completion callback.
            if (task.worker == null) tasks.remove(id) else task.removed = true
        } catch (e: Exception) {
            task.record.snapshot = task.snapshot.copy(error = "Could not remove this job from the journal")
        }
    }

    private fun commit(task: Task, next: JobSnapshot): Boolean {
        task.record.snapshot = next
        if (task.unsaved && !next.status.finished) return true // in memory, until the final record
        val saved = try {
            journal.write(task.record)
            true
        } catch (e: Exception) {
            saveFailed(task, next)
            false
        }
        // Cancellation and failed writes can finish a job while its worker still uses resources.
        if (task.worker == null) {
            if (task.snapshot.status.finished) release(task) else if (!saved) finishCancelled(task)
        }
        return saved
    }

    /**
     * The job must not go on without its record. Like a cancelled one, it first puts files back
     * and names what remains (ADR-0025). It ends as FAILED, and then the save is tried once more.
     */
    private fun saveFailed(task: Task, next: JobSnapshot) {
        val stopping = !next.status.finished
        // Only the error tells these names, so it must keep them.
        fun withNames(message: String) = if (stopping) message else listOfNotNull(message, task.leftNames).joinToString(" ")
        task.record.snapshot = next.copy(status = if (stopping) JobStatus.RUNNING else JobStatus.FAILED,
            cancelling = stopping, failing = stopping, finished = System.currentTimeMillis(),
            question = null, current = null, error = withNames(stoppedMessage(task, unsaved = true)))
        if (stopping) task.worker?.let {
            stop(task, it)
            task.refuseSave = true
        }
        try {
            if (!task.unsaved) return journal.write(task.record)
        } catch (_: Exception) {
            task.unsaved = true
        }
        val warning = when {
            task.record.directorySyncPending -> "Could not sync the replacement journal. Recovery is uncertain."
            task.record.recoveryUncertain -> "Could not replace the damaged journal. Recovery still requires confirmation."
            runCatching { journal.retire(next.id) }.isFailure -> "Journal unavailable. An older checkpoint may remain on disk."
            else -> null
        }
        if (warning != null) task.record.snapshot = task.snapshot.copy(error = withNames(warning))
        task.record.startOver()
    }

    private fun release(task: Task) {
        try {
            val kind = kinds[task.snapshot.kind] ?: return
            try {
                try { kind.onEnded(task.snapshot.id) } finally { kind.onTerminal(task.record.spec) }
            } finally {
                kind.onEnded(task.snapshot, task.record.state)
            }
        } catch (e: Exception) {
            Logger.getLogger("FXJobs").warning("Job cleanup failed for ${task.snapshot.id}: ${e.javaClass.simpleName}")
        }
    }

    private fun finish(task: Task, status: JobStatus, message: String?) {
        commit(task, task.snapshot.copy(status = status, cancelling = false, failing = false, outOfTime = false,
            finished = System.currentTimeMillis(), current = null, question = null, error = message))
    }

    /** Runs after every change to a slot, a status or the session. */
    private fun schedule() {
        admit()
        keepAwake()
    }

    /**
     * The one place that acquires and releases the wake lock. It compares what the slots need with
     * [awake], so a second release or acquire does nothing and a missed one is made up by the next
     * command. Paused, waiting and interrupted jobs are not RUNNING. A cancelled job is, until its
     * worker has cleaned up or its deadline has passed. If the service stops first, the lock goes too.
     */
    private fun keepAwake() {
        val working = promoted && tasks.values.any { it.slot && !it.stalled && it.snapshot.status == JobStatus.RUNNING }
        if (working == (awake != null)) return
        if (working) {
            wakeLock.acquire(stallMillis)
            awake = scope.launch {
                while (true) {
                    delay(stallMillis / 10)
                    command(::extendWakeLock)
                }
            }
        } else {
            awake?.cancel()
            awake = null
            wakeLock.release()
        }
    }

    /** Called on the worker's thread, for each buffer it handles. Never waits or throws. */
    private fun signOfLife(task: Task) {
        task.lastSign = System.nanoTime()
        if (task.stalled) {
            task.stalled = false
            command {} // takes the wake lock again
        }
    }

    /** Android ends the lock by itself if the owner is stuck and this stops running. */
    private fun extendWakeLock() {
        val now = System.nanoTime()
        for (task in tasks.values) {
            if (task.slot && now - task.lastSign >= stallMillis * 1_000_000) task.stalled = true
        }
        keepAwake()
        if (awake != null) wakeLock.acquire(stallMillis)
    }

    private fun admit() {
        if (session?.revoked == true) return
        var slots = tasks.values.count { it.slot }
        val queued = tasks.values.filter {
            it.snapshot.status == JobStatus.QUEUED && !it.interrupted && !it.resting && !cancelling.containsKey(it.snapshot.id)
        }
        // A resting job goes on by itself, and Android may refuse to start the service again by then.
        val resting = tasks.values.any { it.resting && it.snapshot.status in setOf(JobStatus.RUNNING, JobStatus.QUEUED) }
        if (queued.isEmpty() && slots == 0) return if (resting) Unit else stopForeground()
        if (session == null && queued.isNotEmpty()) {
            lateinit var request: ForegroundSession
            request = ForegroundSession(
                promoted = { command { if (session === request) promoted = true } },
                onUnavailable = { reason ->
                    command { if (session === request) interrupt(reason) }
                },
            )
            session = request
            foreground.start(request)
        }
        val request = session ?: return
        if (!promoted || request.revoked) return
        for (task in queued) {
            if (request.revoked) return
            if (slots >= 2) break
            if (!task.bindings.all(matches)) {
                commit(task, task.snapshot.copy(status = JobStatus.PAUSED, current = withRemoteNote(task.snapshot.current)))
                continue
            }
            val kind = kinds[task.snapshot.kind]
            if (kind == null) {
                finish(task, JobStatus.FAILED, "This job type is not available in this version")
                continue
            }
            val id = task.snapshot.id
            if (cancelling.containsKey(id)) continue
            if (!commit(task, task.snapshot.copy(status = JobStatus.RUNNING, recovered = task.restored))) continue
            // Both cancellation and timeout can arrive while the owner is syncing admission.
            val admitted = synchronized(cancelling) {
                if (request.revoked || cancelling.containsKey(id)) false else {
                    task.admission = request
                    task.slot = true
                    task.signOfLife()
                    slots++
                    task.runnable.value = true
                    true
                }
            }
            if (!admitted) {
                if (request.revoked) return
                continue
            }
            keepAwake() // before the worker starts, and before the next admission is synced
            if (task.worker == null) launch(task, kind)
        }
        if (slots == 0 && !resting) stopForeground()
    }

    private fun stopForeground() {
        session?.let(foreground::stop)
        session = null
        promoted = false
    }

    private fun interrupt(reason: String) {
        session = null
        promoted = false
        for (task in tasks.values) {
            val s = task.snapshot
            // A cancelled worker keeps cleaning up within its own deadline.
            if (s.status.finished || s.cancelling || (!task.slot && s.status != JobStatus.QUEUED && s.status != JobStatus.RUNNING)) continue
            task.runnable.value = false
            task.interrupted = task.worker != null
            if (task.interrupted) task.resumeFromCheckpoint = true
            task.worker?.cancel()
            val deadEnd = kinds[s.kind]?.deadEnd(s.id, task.record.spec, task.record.state)
            commit(task, s.copy(status = JobStatus.PAUSED, current = deadEnd ?: reason, recovered = false))
        }
    }

    private fun launch(task: Task, kind: JobKind) {
        val ctx = ContextImpl(task)
        val remote = RemoteCancellation(job = true)
        task.remote = remote
        remote.hold = ctx::hold
        task.leftoversReported = false
        task.leftNames = null
        val worker = scope.async(SignOfLife.reportingTo { signOfLife(task) }, CoroutineStart.LAZY) {
            ctx.checkpoint()
            withRemoteCancellation(remote) {
                val outcome = runCatching { kind.run(JSONObject(task.record.spec.toString()), ctx) }
                if (outcome.isFailure) ctx.keepProgress()
                // Cancelled by the user, or because the job could not be saved.
                val stopped = cancelling.containsKey(ctx.id) || !currentCoroutineContext().isActive
                val failure = outcome.exceptionOrNull()
                if (stopped || failure is CancellationException) ctx.reportLeftovers()
                // A resumed job can fail before it looks at what the earlier run left. An invalid
                // checkpoint only pauses it.
                else if (failure != null && ctx.recovered && failure.cause !is InvalidCheckpoint)
                    ctx.nameLeftovers(failure.shown())
                outcome.getOrThrow()
            }
            ctx.flushProgress()
        }
        task.worker = worker
        worker.invokeOnCompletion { cause ->
            command {
                task.worker = null
                task.slot = false
                task.resting = false
                task.deadline?.cancel()
                if (task.removed) tasks.remove(task.snapshot.id)
                if (task.snapshot.status.finished) {
                    release(task)
                } else if (task.snapshot.cancelling) {
                    finishCancelled(task)
                } else if (task.interrupted) {
                    task.interrupted = false
                } else if (cause is FsException && cause.cause is InvalidCheckpoint) {
                    val checkpoint = cause.cause as InvalidCheckpoint
                    task.runnable.value = false
                    task.resumeFromCheckpoint = true
                    val confirmable = checkpoint as? ConfirmableCheckpoint
                    task.record.confirmation(confirmable?.let {
                        JSONObject().put("requested", JSONArray(it.requested)).put("given", JSONArray(it.given))
                            .put("names", JSONArray(it.names))
                    })
                    commit(task, task.snapshot.copy(status = JobStatus.PAUSED, recovered = false,
                        current = checkpoint.prompt))
                } else if (cause is CancellationException) {
                    finishCancelled(task)
                } else if (cause != null) {
                    val error = cause.shown()
                    finish(task, JobStatus.FAILED, task.leftNames?.let { "${error.trimEnd('.')}. $it" } ?: error)
                } else {
                    val issues = task.snapshot.results.any { it.outcome == ItemOutcome.FAILED } ||
                        kind.hasIncompleteItems(task.record.state)
                    finish(task, if (issues) JobStatus.COMPLETED_WITH_ISSUES else JobStatus.COMPLETED, null)
                }
            }
        }
        worker.start()
    }

    private fun Throwable.shown() = Ssh.lostText(this) ?: (this as? FsException)?.userMessage ?: message ?: javaClass.simpleName

    private inner class ContextImpl(private val task: Task) : JobContext {
        override val id = task.snapshot.id
        override val recovered = task.resumeFromCheckpoint
        override val appContext get() = app()
        override val state = JSONObject(task.record.state.toString())
        /** At first what an earlier run of this job saved. */
        private var defaultDecision = task.snapshot.conflictChoice?.let { ConflictDecision(it, applyToAll = true) }
        private var seenBefore = task.snapshot.conflictSeen
        private var lastPersist = 0L
        private var lastPublish = 0L

        /** Synchronous JobContext methods must return only after the owner commits. */
        private fun <T> onOwner(action: () -> T): T = try {
            signOfLife(task)
            owner.submit<T> {
                if (task.snapshot.status.finished || task.interrupted) throw CancellationException()
                // A completed operation may have enqueued its checkpoint before timeout.
                // Let the owner's FIFO order decide whether interruption precedes this write.
                action()
            }.get()
        } catch (e: ExecutionException) {
            throw requireNotNull(e.cause)
        }

        /** For steps that wait or continue the job. Saving state and results stays possible while cancelling. */
        private fun <T> onActive(action: () -> T): T = onOwner {
            if (task.snapshot.cancelling) throw CancellationException("Cancellation requested")
            action()
        }

        /** Runs last in the worker, while cleanup may still use fresh connections. */
        fun reportLeftovers() = lookForLeftovers {
            // Refused after an interruption, which resumes instead. The worker has stopped, so
            // nothing needs to stop it any more.
            val results = onOwner { task.refuseSave = false; task.snapshot.results }
            Leftovers.find(task.record.spec, state, results, Leftovers.STORAGE).forEach(::result)
            onOwner { task.leftoversReported = true }
        }

        /**
         * For a job that fails with [error]. It can be resumed until its final record is saved, and a
         * result without an outcome would make its checkpoint invalid. So this saves nothing.
         */
        fun nameLeftovers(error: String) = lookForLeftovers {
            val told = onOwner { task.snapshot.results } + ItemResult("", ItemOutcome.FAILED, error)
            val found = Leftovers.find(task.record.spec, state, told, Leftovers.STORAGE)
            val names = found.joinToString(" ") { "${it.name}: ${it.message.orEmpty().removePrefix(Leftovers.STOPPED)}" }
            onOwner { task.leftNames = names.ifEmpty { null } }
        }

        private inline fun lookForLeftovers(look: () -> Unit) {
            try {
                look()
            } catch (_: CancellationException) {
                // Interrupted, or already finished without this worker.
            } catch (e: Exception) {
                // The owner names everything the journalled state mentions instead.
                Logger.getLogger("FXJobs").warning("Could not check a cancelled job's files: ${e.javaClass.simpleName}")
            }
        }

        /** Throws once after a failed save, whoever made it. Then cleanup can save again, in memory. */
        private fun save(next: JobSnapshot) {
            if (this@JobQueue.commit(task, next) && !task.refuseSave) return
            task.refuseSave = false
            publish()
            throw CancellationException("Job checkpoint failed")
        }

        override suspend fun checkpoint() {
            kotlinx.coroutines.yield()
            signOfLife(task)
            if (!task.runnable.value) {
                onOwner {
                    if (!task.runnable.value) {
                        if (pendingProgress != null) save(withProgress(task.snapshot))
                        task.slot = false
                        task.admission = null
                        schedule()
                        publish()
                    }
                }
                task.runnable.first { it }
            }
            task.admission?.checkActive()
            if (cancelling.containsKey(id)) {
                // The owner may be busy. Start unwinding now, so that it cannot later abort the cleanup.
                task.remote?.unwind()
                throw CancellationException("Cancellation requested")
            }
        }

        /**
         * Pauses the job with [prompt] and keeps the calling thread until Resume, so that the worker
         * goes on exactly where it was. False if too many jobs wait like this already.
         */
        fun hold(prompt: String): Boolean {
            if (held.incrementAndGet() > maxHolds) {
                held.decrementAndGet()
                return false
            }
            try {
                flushProgress()
                onActive {
                    task.runnable.value = false
                    task.slot = false
                    task.admission = null
                    save(task.snapshot.copy(status = JobStatus.PAUSED, current = prompt))
                    schedule()
                    publish()
                }
                // As a child of the worker, so that Cancel ends the wait.
                runBlocking(task.worker ?: EmptyCoroutineContext) { checkpoint() }
                return true
            } finally {
                held.decrementAndGet()
            }
        }

        override suspend fun rest(millis: Long) {
            checkpoint()
            flushProgress()
            onActive {
                task.resting = true
                task.slot = false
                task.admission = null
                schedule()
            }
            delay(millis)
            onActive {
                task.resting = false
                // Paused meanwhile, or paused and resumed: the next checkpoint waits for the slot.
                task.runnable.value = false
                if (task.snapshot.status == JobStatus.RUNNING) save(task.snapshot.copy(status = JobStatus.QUEUED))
                schedule()
                publish()
            }
            checkpoint()
        }

        private var pendingProgress: ((JobSnapshot) -> JobSnapshot)? = null

        override fun progress(bytesDone: Long, bytesTotal: Long?, itemsDone: Int, itemsTotal: Int?, current: String?) {
            pendingProgress = { it.copy(bytesDone = bytesDone, bytesTotal = bytesTotal,
                itemsDone = itemsDone, itemsTotal = itemsTotal, current = current) }
            if (System.currentTimeMillis() - lastPublish >= 200) flushProgress()
        }

        fun flushProgress() {
            val update = pendingProgress ?: return
            pendingProgress = null
            val now = System.currentTimeMillis()
            lastPublish = now
            onOwner {
                val next = update(task.snapshot)
                if (now - lastPersist >= 1000) {
                    lastPersist = now
                    save(next)
                } else task.record.snapshot = next
                publish()
            }
        }

        // For a run that ends early. Saves nothing, the end of the job does.
        fun keepProgress() = try {
            onOwner { task.record.snapshot = withProgress(task.snapshot) }
        } catch (_: CancellationException) {
            // Interrupted, or already finished without this worker.
        }

        override fun result(item: ItemResult) = appendResult(item, null)

        override fun commit(result: ItemResult) = appendResult(result, emptyArray())

        override fun commit(result: ItemResult, vararg paths: List<String>) = appendResult(result, paths)

        /** [snapshot] with the progress reported last. A cancelled job keeps its own text. */
        private fun withProgress(snapshot: JobSnapshot): JobSnapshot {
            val next = pendingProgress?.invoke(snapshot) ?: return snapshot
            pendingProgress = null
            return if (snapshot.cancelling) next.copy(current = snapshot.current) else next
        }

        private fun appendResult(item: ItemResult, paths: Array<out List<String>>?) = onOwner {
            if (paths == null) task.record.stage(item = item)
            else task.record.stage(state, paths, item)
            save(withProgress(task.snapshot))
            val now = System.currentTimeMillis()
            if (now - lastPublish >= 200) {
                lastPublish = now
                publish()
            }
        }

        override val previousResults get() = onOwner { task.snapshot.results }

        override suspend fun resolveConflict(existing: Entry, incomingName: String, incoming: Entry?): ConflictDecision {
            checkpoint()
            val seen by lazy { ConflictSeen.of(existing, incomingName, incoming) }
            // The answer from before a restart was for the version that the question showed.
            val changed = seenBefore?.let { it.item == seen.item && it.version != seen.version } == true
            if (seenBefore?.let { it == seen } == true) seenBefore = null
            if (!changed) defaultDecision?.let { return it }
            val answer = CompletableDeferred<ConflictDecision>()
            onActive {
                task.runnable.value = false
                task.slot = false
                task.admission = null
                val paused = task.snapshot.status == JobStatus.PAUSED
                save(withProgress(task.snapshot).copy(status = if (paused) JobStatus.PAUSED else JobStatus.WAITING,
                    question = ConflictQuestion(existing, incomingName, incoming, answer)))
                schedule()
                publish()
            }
            val decision = answer.await()
            if (decision.choice == ConflictChoice.CANCEL) throw CancellationException("Cancelled at conflict")
            onActive {
                val paused = task.snapshot.status == JobStatus.PAUSED
                // One write closes the question and keeps an answer for the rest of this job.
                save(task.snapshot.copy(status = if (paused) JobStatus.PAUSED else JobStatus.QUEUED, question = null,
                    conflictChoice = if (decision.applyToAll) decision.choice else task.snapshot.conflictChoice,
                    conflictSeen = if (decision.applyToAll) seen else task.snapshot.conflictSeen))
                schedule()
                publish()
            }
            checkpoint()
            if (decision.applyToAll) defaultDecision = decision
            seenBefore = null
            return decision
        }

        override fun saveState() { saveState(*emptyArray()) }

        override fun saveState(vararg paths: List<String>) = onOwner {
            task.record.stage(state, paths)
            save(withProgress(task.snapshot))
        }
    }
}

/** Frozen-size views let old UI snapshots share the append-only history safely. */
private class ResultView(private val history: List<ItemResult>) : AbstractList<ItemResult>() {
    override val size = history.size
    override fun get(index: Int): ItemResult {
        if (index !in indices) throw IndexOutOfBoundsException()
        return history[index]
    }
}

/** Each edit is [path, value] for a set or [path] for a removal. Paths preserve literal keys. */
private object StateChanges {
    // Android pads a sparse JSONArray with Java nulls. Missing slots mean deletion only
    // outside the array, while in-bounds nulls must be represented by a JSON null value.
    private fun JSONArray.item(i: Int): Any? = if (i in 0 until length()) opt(i) ?: JSONObject.NULL else null

    fun diff(before: JSONObject, after: JSONObject, paths: Array<out List<String>>): JSONArray {
        val edits = JSONArray()
        val path = ArrayList<Any>()

        fun compare(old: Any?, new: Any?) {
            if (old === new || (old != null && new != null && old == new)) return
            if (old is JSONObject && new is JSONObject) {
                old.keys().forEach { key ->
                    path.add(key)
                    compare(old.get(key), if (new.has(key)) new.get(key) else null)
                    path.removeAt(path.lastIndex)
                }
                new.keys().forEach { key ->
                    if (!old.has(key)) {
                        path.add(key)
                        compare(null, new.get(key))
                        path.removeAt(path.lastIndex)
                    }
                }
            } else if (old is JSONArray && new is JSONArray) {
                for (i in 0 until new.length()) {
                    path.add(i)
                    compare(old.item(i), new.item(i))
                    path.removeAt(path.lastIndex)
                }
                for (i in old.length() - 1 downTo new.length()) {
                    path.add(i)
                    compare(old.item(i), null)
                    path.removeAt(path.lastIndex)
                }
            } else {
                if (new is String) require(new.length <= JobRecord.MAX_PAYLOAD_BYTES) { "Job state exceeds journal limit" }
                val edit = JSONArray().put(JSONArray(path))
                if (new != null) edit.put(new)
                edits.put(edit)
            }
        }

        // Group only the requested paths. Never enumerate siblings on the way to a scope.
        // An ancestor scope subsumes descendants, and a missing parent is created only once.
        fun scoped(old: Any?, new: Any?, selected: List<List<String>>) {
            val depth = path.size
            if (selected.any { it.size == depth }) {
                compare(old, new)
                return
            }
            if (new == null) {
                // Deleting an ancestor requires naming it. Preserve unselected siblings.
                when (old) {
                    is JSONObject -> scoped(old, JSONObject(), selected)
                    is JSONArray -> scoped(old, JSONArray(), selected)
                }
                return
            }
            val children = selected.groupBy { it[depth] }
            when (new) {
                is JSONObject -> {
                    require(old == null || old is JSONObject) { "Select the ancestor whose type changed" }
                    val prior = old
                    if (prior == null) compare(old, JSONObject())
                    for ((key, scopes) in children) {
                        path.add(key)
                        scoped(prior?.opt(key), new.opt(key), scopes)
                        path.removeAt(path.lastIndex)
                    }
                }
                is JSONArray -> {
                    require(old == null || old is JSONArray) { "Select the ancestor whose type changed" }
                    val prior = old
                    if (prior == null) compare(old, JSONArray())
                    val shrinking = (prior?.length() ?: 0) > new.length()
                    // Apply appends in ascending order and tail removals in descending order.
                    val indices = children.keys.map { key ->
                        key.toInt().also { require(it >= 0 && it.toString() == key) }
                    }.sorted()
                    for (i in if (shrinking) indices.asReversed() else indices) {
                        path.add(i)
                        scoped(prior?.item(i), new.item(i), children.getValue(i.toString()))
                        path.removeAt(path.lastIndex)
                    }
                }
                else -> throw IllegalArgumentException("Select the ancestor whose type changed")
            }
        }

        if (paths.isEmpty()) compare(before, after) else scoped(before, after, paths.asList())
        return edits
    }

    // Only empty containers can be followed by descendant edits in a generated delta.
    // Give the state its own container so those edits never fill in the ancestor on the wire.
    private fun assignment(edit: JSONArray): Any = when (val value = edit.get(1)) {
        is JSONObject -> if (value.length() == 0) JSONObject() else value
        is JSONArray -> if (value.length() == 0) JSONArray() else value
        else -> value
    }

    /** Roll back the touched slots in reverse order if any later edit is rejected. */
    fun apply(state: JSONObject, edits: JSONArray) {
        val undo = ArrayList<() -> Unit>(edits.length())
        try {
            for (i in 0 until edits.length()) {
                val edit = edits.getJSONArray(i)
                require(edit.length() in 1..2)
                val path = edit.getJSONArray(0)
                require(path.length() > 0)
                var node: Any = state
                for (j in 0 until path.length() - 1) {
                    val key = path.get(j)
                    node = when (node) {
                        is JSONObject -> node.get(key as String)
                        is JSONArray -> node.get(key as Int)
                        else -> error("Invalid job state path")
                    }
                }
                val key = path.get(path.length() - 1)
                when (val parent = node) {
                    is JSONObject -> {
                        require(key is String)
                        val old = parent.opt(key)
                        if (edit.length() == 2) parent.put(key, assignment(edit))
                        else {
                            require(old != null)
                            parent.remove(key)
                        }
                        undo.add { if (old == null) parent.remove(key) else parent.put(key, old) }
                    }
                    is JSONArray -> {
                        require(key is Int && key in 0..parent.length())
                        val old = parent.item(key)
                        if (edit.length() == 2) parent.put(key, assignment(edit))
                        else {
                            require(key == parent.length() - 1)
                            parent.remove(key)
                        }
                        undo.add { if (old == null) parent.remove(key) else parent.put(key, old) }
                    }
                    else -> error("Invalid job state path")
                }
            }
        } catch (e: Exception) {
            for (i in undo.indices.reversed()) undo[i]()
            throw e
        }
    }
}

/**
 * Counts the fewest bytes JSON text can take without building it, and stops once past [limit].
 * Every UTF-16 code unit takes at least one byte. Escapes only add to that.
 */
private class LeastBytes(private val limit: Long) {
    var total = 0L
        private set

    fun skip(bytes: Int) { total += bytes }

    fun add(value: Any?) {
        when (value) {
            is String -> total += value.length + 2L
            is JSONObject -> {
                total += 2
                val keys = value.keys()
                while (total <= limit && keys.hasNext()) {
                    val key = keys.next()
                    total += key.length + 3L // its quotes and colon
                    add(value.opt(key))
                    if (keys.hasNext()) total++
                }
            }
            is JSONArray -> {
                total += 2
                var i = 0
                while (total <= limit && i < value.length()) {
                    if (i > 0) total++
                    add(value.opt(i++))
                }
            }
            is Int, is Long -> {
                var rest = (value as Number).toLong()
                if (rest < 0) total++
                do {
                    total++
                    rest /= 10
                } while (rest != 0L)
            }
            else -> total++
        }
    }
}

/** Only the queue owner can modify a record. Workers get their own mutable state. */
internal class JobRecord(
    var snapshot: JobSnapshot,
    val spec: JSONObject = JSONObject(),
    val state: JSONObject = JSONObject(),
) {
    private val history = Collections.synchronizedList(ArrayList(snapshot.results))
    private var pendingResult: ItemResult? = null
    private var changes: JSONArray? = null
    var recoveryUncertain = false
        private set
    var offset = 0L
        private set

    /** Validate the actual wire envelope before changing either state or result history. */
    fun stage(
        updated: JSONObject? = null,
        paths: Array<out List<String>> = emptyArray(),
        item: ItemResult? = null,
    ) {
        val edits = updated?.let { StateChanges.diff(state, it, paths) }?.takeIf { it.length() > 0 }
        val encoded = delta(edits, item).toString()
        // Each UTF-16 code unit uses at most three UTF-8 bytes.
        require(encoded.length <= MAX_PAYLOAD_BYTES &&
            (encoded.length <= MAX_PAYLOAD_BYTES / 3 || encoded.toByteArray().size <= MAX_PAYLOAD_BYTES)
        ) { "Job payload exceeds journal limit" }
        // The last change was never written, and a delta holds only the next one.
        if ((edits != null || item != null) && (changes != null || pendingResult != null)) offset = 0L
        if (edits != null) {
            val detached = JSONObject(encoded).getJSONArray("changes")
            StateChanges.apply(state, detached)
            changes = detached
        }
        if (item != null) {
            addToHistory(item)
            pendingResult = item
        }
    }

    /** Stage the one-shot Resume confirmation record for the next write. Null removes it. */
    fun confirmation(value: JSONObject?) {
        if (value == null && !state.has(RESUME_CONFIRMATION)) return
        val next = JSONObject(state.toString())
        if (value == null) next.remove(RESUME_CONFIRMATION) else next.put(RESUME_CONFIRMATION, value)
        stage(next, arrayOf(listOf(RESUME_CONFIRMATION)))
    }

    private fun addToHistory(item: ItemResult) {
        history.add(item)
        snapshot = snapshot.copy(results = ResultView(history),
            failedItems = snapshot.failedItems + if (item.outcome == ItemOutcome.FAILED) 1 else 0,
            skippedItems = snapshot.skippedItems + if (item.outcome == ItemOutcome.SKIPPED) 1 else 0)
    }

    private fun delta(edits: JSONArray?, item: ItemResult?) = metadata()
        .put("offset", offset).put("changes", edits).put("result", item?.toJson())

    private fun metadata() = with(snapshot) {
        // Earlier versions ignore "cancelling" and load a finished job, which never resumes.
        JSONObject().put("status", (if (!cancelling) status else if (failing) JobStatus.FAILED else JobStatus.CANCELLED).name)
            .put("cancelling", if (cancelling) true else null).put("finished", finished).put("recovered", recovered)
            .put("bytesDone", bytesDone).put("bytesTotal", bytesTotal)
            .put("itemsDone", itemsDone).put("itemsTotal", itemsTotal)
            .put("current", current).put("error", error)
            // 1.0.1 and earlier ignore it and ask again.
            .put("conflictChoice", conflictChoice?.name).put("conflictSeen", conflictSeen?.toString())
    }

    fun encode(): JSONObject = with(snapshot) {
        metadata().put("version", 1).put("id", id).put("kind", kind).put("title", title)
            .put("spec", spec).put("state", state).put("created", created)
            .put("results", JSONArray().apply { results.forEach { put(it.toJson()) } })
    }

    /** A floor for the size of [encode], at most one entry past the payload limit. */
    fun leastSnapshotBytes(): Long = LeastBytes(MAX_PAYLOAD_BYTES.toLong()).apply {
        add(spec)
        add(state)
        for (item in snapshot.results) {
            if (total > MAX_PAYLOAD_BYTES) break
            skip(RESULT_BYTES)
            add(item.name)
            add(item.outcome.name)
            item.message?.let { add(it) }
        }
    }.total

    fun entry(full: Boolean = offset == 0L): ByteArray {
        // Building text that cannot fit would take several times its size in memory.
        if (full) require(leastSnapshotBytes() <= MAX_PAYLOAD_BYTES) { "Job payload exceeds journal limit" }
        val body = if (full) encode() else delta(changes, pendingResult)
        val encoded = body.toString()
        require(encoded.length <= MAX_PAYLOAD_BYTES) { "Job payload exceeds journal limit" }
        val frame = frame(encoded.toByteArray())
        return if (full) HEADER.toByteArray() + frame else frame
    }

    /** The next write is a full snapshot, which also replaces a record that was set aside. */
    fun startOver() {
        offset = 0L
        startedOver = true
    }

    var startedOver = false

    private var baseBytes = 0L
    private var retryAt = 0L
    var directorySyncPending = false
        private set

    fun replacementSynced() {
        directorySyncPending = false
        recoveryUncertain = false
    }

    fun replaced(bytes: Int) {
        advance(bytes, full = true)
        directorySyncPending = true
    }

    fun deferCompaction(minLogBytes: Long) {
        retryAt = offset + maxOf(minLogBytes, baseBytes)
    }

    // Keep replay bounded without rewriting a large, growing snapshot every fixed N items.
    fun needsSnapshot(minLogBytes: Long) =
        offset == 0L || (offset >= retryAt && offset - baseBytes >= maxOf(minLogBytes, baseBytes))

    fun advance(bytes: Int, full: Boolean = false) {
        if (full) {
            retryAt = 0L
            baseBytes = bytes.toLong()
            offset = baseBytes
        } else offset += bytes
        pendingResult = null
        changes = null
    }

    companion object {
        const val MAX_PAYLOAD_BYTES = 32 * 1024 * 1024
        private const val HEADER = "[\"FXJ\",3]\n"
        private const val OLD_HEADER = "[\"FXJ\",2]\n"
        private const val PREFIX = 18
        private const val RESULT_BYTES = 20 // {"name":,"outcome":}

        private fun hex(value: Long) = value.toString(16).padStart(8, '0')

        private fun frame(body: ByteArray): ByteArray {
            require(body.size in 1..MAX_PAYLOAD_BYTES) { "Job payload exceeds journal limit" }
            val crc = CRC32().apply { update(body) }.value
            val prefix = "${hex(body.size.toLong())} ${hex(crc)} ".toByteArray()
            return prefix + body + '\n'.code.toByte()
        }

        private fun readFrame(input: DataInput, remaining: Long): ByteArray {
            require(remaining > PREFIX + 1)
            val prefix = ByteArray(PREFIX).also { input.readFully(it) }
            require(prefix[8] == 32.toByte() && prefix[17] == 32.toByte())
            val length = prefix.decodeToString(0, 8)
            val size = length.toInt(16)
            require(size in 1..MAX_PAYLOAD_BYTES) { "Invalid job payload length" }
            require(hex(size.toLong()) == length && size <= remaining - PREFIX - 1)
            val body = ByteArray(size).also { input.readFully(it) }
            require(input.readUnsignedByte() == 10)
            require(prefix.decodeToString(9, 17) == hex(CRC32().apply { update(body) }.value))
            return body
        }

        // A bad length can swallow the next prefix, and a bad separator can join frames.
        // Rescan from inside the failed frame, independently of either field.
        private fun hasLaterFrame(file: File, start: Long, end: Long): Boolean {
            file.inputStream().use { raw ->
                raw.channel.position(start)
                val scan = raw.buffered()
                RandomAccessFile(file, "r").use { probe ->
                    var hexDigits = 0
                    var pos = start
                    while (pos < end) {
                        val b = scan.read()
                        if (b < 0) throw IOException("Job journal changed during recovery")
                        if (b == 32 && hexDigits >= 8) {
                            val candidate = pos - 8
                            probe.seek(candidate)
                            try {
                                val entry = parse(readFrame(probe, end - candidate))
                                if (number(entry, "offset") == candidate) return true
                            } catch (io: IOException) {
                                throw io
                            } catch (_: Exception) {
                                // This run of hexadecimal digits was not a valid frame.
                            }
                        }
                        hexDigits = if (b in 48..57 || b in 97..102) hexDigits + 1 else 0
                        pos++
                    }
                }
            }
            return false
        }

        /** Only the legacy version 2 format uses line boundaries to locate payloads. */
        private fun line(input: InputStream): ByteArray? {
            val buffer = ByteArrayOutputStream()
            while (true) {
                when (val b = input.read()) {
                    -1 -> return null
                    10 -> return buffer.toByteArray()
                    else -> {
                        require(buffer.size() < MAX_PAYLOAD_BYTES)
                        buffer.write(b)
                    }
                }
            }
        }

        private fun header(input: InputStream, value: String): Boolean {
            input.mark(value.length)
            if (value.all { input.read() == it.code }) return true
            input.reset()
            return false
        }

        fun decode(file: File): JobRecord = file.inputStream().use { raw ->
            val size = raw.channel.size()
            val input = DataInputStream(raw.buffered())
            val framed = header(input, HEADER)
            if (!framed && !header(input, OLD_HEADER)) {
                require(size <= MAX_PAYLOAD_BYTES)
                return base(file, parse(ByteArray(size.toInt()).also { input.readFully(it) }))
            }
            val overhead = if (framed) PREFIX + 1 else 1
            fun payload(offset: Long) = if (framed) readFrame(input, size - offset) else requireNotNull(line(input))
            val initial = payload(HEADER.length.toLong())
            val record = base(file, parse(initial))
            record.advance(HEADER.length + initial.size + overhead, full = true)
            while (record.offset < size) {
                try {
                    val bytes = payload(record.offset)
                    val entry = parse(bytes)
                    require(number(entry, "offset") == record.offset)
                    val next = metadata(entry, record.snapshot)
                    val item = if (entry.has("result")) result(entry.getJSONObject("result")) else null
                    if (entry.has("changes")) StateChanges.apply(record.state, entry.getJSONArray("changes"))
                    record.snapshot = next
                    if (item != null) record.addToHistory(item)
                    record.advance(bytes.size + overhead)
                } catch (io: IOException) {
                    throw io
                } catch (e: Exception) {
                    val interior = if (framed) hasLaterFrame(file, record.offset + 1, size) else line(input) != null
                    if (interior) throw e
                    record.recoveryUncertain = true
                    Logger.getLogger("FXJobs").warning("Ignoring invalid journal tail at byte ${record.offset} in ${file.name}")
                    break
                }
            }
            if (!framed) record.offset = 0L // migrate a v2 log on the first required write
            record
        }

        private fun parse(bytes: ByteArray): JSONObject {
            val text = try {
                bytes.decodeToString(throwOnInvalidSequence = true)
            } catch (e: java.nio.charset.CharacterCodingException) {
                throw IllegalArgumentException("Invalid job record encoding", e)
            }
            val input = org.json.JSONTokener(text)
            val rec = try {
                JSONObject(input)
            } catch (e: StackOverflowError) {
                throw IllegalArgumentException("Job record is too deeply nested", e)
            }
            require(input.nextClean() == '\u0000')
            return rec
        }

        private fun result(item: JSONObject): ItemResult {
            require(item.get("name") is String && item.get("outcome") is String)
            require(item.isNull("message") || item.get("message") is String)
            return ItemResult.fromJson(item)
        }

        private fun number(rec: JSONObject, key: String): Long? {
            if (rec.isNull(key)) return null
            val n = rec.get(key)
            require(n is Long || n is Int)
            return (n as Number).toLong()
        }

        private fun metadata(rec: JSONObject, base: JobSnapshot): JobSnapshot {
            fun count(key: String) = number(rec, key)?.let { Math.toIntExact(it) }
            fun string(key: String) = if (rec.isNull(key)) null else rec.get(key) as String
            val status = JobStatus.valueOf(rec.get("status") as String)
            val cancelling = if (rec.has("cancelling")) rec.get("cancelling") as Boolean else false
            val seen = ConflictSeen.parse(rec.opt("conflictSeen"))
            return base.copy(
                status = status,
                finished = number(rec, "finished"),
                bytesDone = number(rec, "bytesDone") ?: 0L, bytesTotal = number(rec, "bytesTotal"),
                itemsDone = count("itemsDone") ?: 0, itemsTotal = count("itemsTotal"),
                current = string("current"), error = string("error"),
                recovered = if (rec.has("recovered")) rec.get("recovered") as Boolean else false,
                cancelling = cancelling, failing = cancelling && status == JobStatus.FAILED,
                // A value this version can't use counts as none, so the job asks.
                conflictChoice = ConflictChoice.entries.find { it != ConflictChoice.CANCEL && it.name == rec.opt("conflictChoice") }
                    ?.takeIf { seen != null || !rec.has("conflictSeen") },
                conflictSeen = seen,
            )
        }

        private fun base(file: File, rec: JSONObject): JobRecord {
            require(!rec.has("version") || rec.get("version") == 1)
            val id = rec.get("id") as String
            require(UUID.fromString(id).toString() == id && file.nameWithoutExtension == id)
            val results = rec.getJSONArray("results")
            val snapshot = JobSnapshot(
                id, (rec.get("kind") as String).also { require(it.isNotBlank()) },
                rec.get("title") as String, JobStatus.QUEUED,
                created = requireNotNull(number(rec, "created")),
                results = List(results.length()) { i -> result(results.getJSONObject(i)) },
            )
            return JobRecord(metadata(rec, snapshot), rec.getJSONObject("spec"), rec.getJSONObject("state"))
        }
    }
}

/** All access, including removal and recovery, runs on the queue's serial IO thread. */
internal open class JobJournal(
    private val dir: File,
    private val minLogBytes: Long = 1024L * 1024L,
) {
    protected open fun sync(directory: File) = FileChannel.open(directory.toPath(), READ).use { it.force(true) }

    private var parentSyncPending = true

    private fun prepare() {
        if (!dir.isDirectory) {
            Files.createDirectory(dir.toPath())
            parentSyncPending = true
        }
    }

    open fun write(record: JobRecord) {
        prepare()
        // A prior process may have died between mkdir and syncing the parent.
        if (parentSyncPending) {
            sync(requireNotNull(dir.parentFile))
            parentSyncPending = false
        }
        val file = File(dir, "${record.snapshot.id}.json")
        if (record.recoveryUncertain) {
            // Truncating the torn tail would temporarily expose an auto-runnable prefix.
            // Never fall back to append, even when staging the replacement fails.
            replaceWithSnapshot(record, file)
        } else if (record.needsSnapshot(minLogBytes)) {
            try {
                replaceWithSnapshot(record, file)
            } catch (e: Exception) {
                if (record.offset == 0L) throw e // creation and migration have no appendable base
                // Release staging space before attempting the smaller write. Back off even
                // if that fails so a terminal checkpoint also gets an append attempt.
                record.deferCompaction(minLogBytes)
                Logger.getLogger("FXJobs").warning("Deferring compaction of ${file.name}: ${e.javaClass.simpleName}")
                append(record, file)
            }
        } else append(record, file)

        // This is outside the fallback boundary. The new file is already visible.
        if (record.directorySyncPending) {
            sync(dir)
            record.replacementSynced()
        }
        if (record.startedOver) {
            record.startedOver = false
            // It could be saved after all. If this fails, [load] ignores the older copy.
            runCatching { if (Files.deleteIfExists(File(dir, "${record.snapshot.id}.bad").toPath())) sync(dir) }
        }
    }

    private fun append(record: JobRecord, file: File) {
        val bytes = record.entry(full = false)
        RandomAccessFile(file, "rw").use { log ->
            check(log.length() >= record.offset) { "Truncated job journal" }
            if (log.length() > record.offset) log.setLength(record.offset)
            log.seek(record.offset)
            log.write(bytes)
            log.fd.sync()
        }
        record.advance(bytes.size)
    }

    protected open fun stageSnapshot(tmp: File, bytes: ByteArray) {
        tmp.outputStream().use {
            it.write(bytes)
            it.fd.sync()
        }
    }

    private fun replaceWithSnapshot(record: JobRecord, file: File) {
        val bytes = record.entry(full = true)
        val tmp = File.createTempFile("${record.snapshot.id}-", ".tmp", dir)
        try {
            stageSnapshot(tmp, bytes)
            Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
        record.replaced(bytes.size)
    }

    // File.createTempFile uses a decimal suffix after our canonical UUID and dash.
    private val stagingName = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}-[0-9]+[.]tmp")

    private fun reapSnapshots(files: Array<File>) {
        var removed = false
        for (file in files) {
            if (!stagingName.matches(file.name) || !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
            if (file.delete()) removed = true
            else Logger.getLogger("FXJobs").warning("Could not remove stale snapshot ${file.name}")
        }
        if (removed) {
            try {
                sync(dir)
            } catch (e: IOException) {
                Logger.getLogger("FXJobs").warning("Could not sync journal cleanup. Will retry on next launch.")
            }
        }
    }

    fun remove(id: String) {
        val removed = Files.deleteIfExists(File(dir, "$id.json").toPath())
        if (Files.deleteIfExists(File(dir, "$id.bad").toPath()) || removed) sync(dir)
    }

    private fun quarantine(file: File, id: String) {
        Files.move(file.toPath(), File(dir, "$id.bad").toPath(), ATOMIC_MOVE)
        sync(dir)
    }

    /** If even a terminal write fails, retire any old replayable checkpoint. */
    open fun retire(id: String) {
        val file = File(dir, "$id.json")
        if (file.exists()) quarantine(file, id)
    }

    protected open fun decode(file: File) = JobRecord.decode(file)

    private fun damaged(file: File): JobRecord? {
        val id = UUID.randomUUID().toString()
        return try {
            quarantine(file, id)
            quarantined(File(dir, "$id.bad"))
        } catch (move: Exception) {
            failure("Cannot read or move job record")
        }
    }

    fun load(): List<JobRecord> {
        prepare()
        val files = dir.listFiles() ?: throw IOException("Cannot read job directory")
        reapSnapshots(files)
        return files.mapNotNull { file ->
            // The quarantine file itself is the durable failure marker, even on a full disk.
            if (file.extension == "bad") {
                if (File(dir, "${file.nameWithoutExtension}.json").exists()) return@mapNotNull null
                return@mapNotNull quarantined(file)
            }
            if (file.extension != "json") return@mapNotNull null
            try {
                decode(file)
            } catch (e: IOException) {
                Logger.getLogger("FXJobs").warning("Cannot read ${file.name}. Will retry on next launch.")
                null
            } catch (e: Exception) {
                damaged(file)
            } catch (e: OutOfMemoryError) {
                // Even bounded JSON can expand substantially while decoding.
                damaged(file)
            }
        }
    }

    private fun quarantined(file: File): JobRecord? {
        val id = file.nameWithoutExtension
        if (runCatching { UUID.fromString(id).toString() }.getOrNull() != id) return null
        val time = file.lastModified()
        // Set aside because the job could not be saved. It never runs again, but it names its files.
        val retired = try { JobRecord.decode(file) } catch (_: Exception) { null } catch (_: OutOfMemoryError) { null }
        if (retired != null) return retired.apply {
            snapshot = snapshot.copy(status = JobStatus.FAILED, cancelling = true, failing = true, finished = snapshot.finished ?: time)
            startOver()
        }
        return JobRecord(JobSnapshot(id, "journal", "Job recovery", JobStatus.FAILED,
            error = "Damaged or unsupported job record moved aside", created = time, finished = time))
    }

    fun failure(message: String) = JobRecord(JobSnapshot(
        UUID.randomUUID().toString(), "journal", "Job recovery", JobStatus.FAILED,
        error = message, finished = System.currentTimeMillis(),
    ))
}
