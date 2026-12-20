// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import android.content.Context
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FsException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.READ
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.logging.Logger

enum class JobStatus { QUEUED, RUNNING, PAUSED, WAITING, COMPLETED, COMPLETED_WITH_ISSUES, FAILED, CANCELLED;
    val finished get() = this == COMPLETED || this == COMPLETED_WITH_ISSUES || this == FAILED || this == CANCELLED
}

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
    val recovered: Boolean = false,
)

/** What a running job may do. All long loops must call [checkpoint] regularly. */
interface JobContext {
    val id: String
    val appContext: Context
    /** Suspends while paused; throws CancellationException when cancelled. */
    suspend fun checkpoint()
    fun progress(bytesDone: Long, bytesTotal: Long?, itemsDone: Int, itemsTotal: Int?, current: String?)
    fun result(item: ItemResult)
    /** Append [result] and commit the current [state] together. In-memory contexts already own state. */
    fun commit(result: ItemResult) = this.result(result)
    /** Previous results (after recovery) so completed items are not repeated. */
    val previousResults: List<ItemResult>
    /** Asks the user (or applies an earlier "apply to all" choice). */
    suspend fun resolveConflict(existing: Entry, incomingName: String, incoming: Entry?): ConflictDecision
    /** Durable per-job state; call [saveState] after each completed item/phase. */
    val state: JSONObject
    fun saveState()
    /** True when this run resumes a job interrupted by process death. */
    val recovered: Boolean
}

/** A kind of job. [run] must be restartable from [JobContext.state]. */
interface JobKind {
    val kind: String
    suspend fun run(spec: JSONObject, ctx: JobContext)
}

/** The journal directory and its contents are first touched on the queue thread. */
object JobManager {
    private val kinds = ConcurrentHashMap<String, JobKind>()
    private lateinit var queue: JobQueue
    val jobs get() = queue.jobs
    val loaded: StateFlow<Boolean> get() = queue.loaded

    fun register(kind: JobKind) { kinds[kind.kind] = kind }

    @Synchronized
    fun start(context: Context) {
        if (::queue.isInitialized) return
        val app = context.applicationContext
        queue = JobQueue({ JobJournal(File(app.filesDir, "jobs")) }, kinds, JobService.controller(app), { app })
        queue.start()
    }

    fun submit(kind: String, title: String, spec: JSONObject) = queue.submit(kind, title, spec)
    fun pause(id: String) = queue.pause(id)
    fun resume(id: String) = queue.resume(id)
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
    private val onUnavailable: (String, Boolean) -> Unit,
) {
    @Volatile var revoked = false
        private set

    // Revoke on the service thread, before stopSelf. Never wait here for journal IO.
    @Synchronized
    fun unavailable(reason: String, keepQueued: Boolean = false) {
        if (revoked) return
        revoked = true
        onUnavailable(reason, keepQueued)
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
) {
    private val journal by lazy(journalFactory)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tasks = linkedMapOf<String, Task>()
    private val snapshots = MutableStateFlow<List<JobSnapshot>>(emptyList())
    val jobs: StateFlow<List<JobSnapshot>> = snapshots.asStateFlow()
    private val ready = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = ready.asStateFlow()
    private var session: ForegroundSession? = null
    private var promoted = false

    private class Task(val record: JobRecord) {
        val snapshot get() = record.snapshot
        val runnable = MutableStateFlow(false)
        @Volatile var admission: ForegroundSession? = null
        var blocked = false
        var worker: Job? = null
        var slot = false
        var interrupted = false
        var removed = false
    }

    private fun command(action: () -> Unit) = owner.execute {
        action()
        schedule()
        publish()
    }

    private fun publish() {
        snapshots.value = tasks.values.filterNot { it.removed }.map { it.snapshot }.sortedByDescending { it.created }
    }

    fun start() = owner.execute {
        val records = try {
            journal.load()
        } catch (e: Exception) {
            listOf(journal.failure("Cannot read the job journal"))
        }
        for (record in records.sortedBy { it.snapshot.created }) {
            val s = record.snapshot
            val task = Task(record)
            tasks[s.id] = task
            if (s.kind == "ops.delete" && s.status == JobStatus.QUEUED) {
                // A previous cancel may have failed to replace the initial checkpoint.
                // Keep the original record intact until the user resumes or cancels.
                record.snapshot = s.copy(status = JobStatus.PAUSED, recovered = true,
                    current = "Deletion was queued before restart. Choose Resume to confirm deletion.")
            } else if (!s.status.finished) {
                val status = if (s.status == JobStatus.PAUSED) JobStatus.PAUSED else JobStatus.QUEUED
                record.snapshot = s.copy(status = status, recovered = true)
            }
        }
        schedule()
        publish()
        ready.value = true
    }

    fun submit(kind: String, title: String, spec: JSONObject): String {
        require(kind in kinds) { "Unknown job kind $kind" }
        val id = UUID.randomUUID().toString()
        val snapshot = JobSnapshot(id, kind, title, JobStatus.QUEUED)
        command {
            val task = Task(JobRecord(snapshot, spec))
            tasks[id] = task
            commit(task, snapshot)
        }
        return id
    }

    fun pause(id: String) = command {
        val task = tasks[id] ?: return@command
        if (task.snapshot.status.finished || task.snapshot.status == JobStatus.PAUSED) return@command
        task.runnable.value = false
        commit(task, task.snapshot.copy(status = JobStatus.PAUSED))
    }

    fun resume(id: String) = command {
        val task = tasks[id] ?: return@command
        if (task.snapshot.status != JobStatus.PAUSED && !task.blocked) return@command
        if (task.snapshot.status.finished) return@command
        task.blocked = false
        val status = when {
            task.snapshot.question != null -> JobStatus.WAITING
            task.slot && !task.interrupted -> JobStatus.RUNNING
            else -> JobStatus.QUEUED
        }
        if (commit(task, task.snapshot.copy(status = status, current = null)) && status == JobStatus.RUNNING) {
            task.runnable.value = true
        }
    }

    fun cancel(id: String) = command {
        val task = tasks[id] ?: return@command
        if (task.snapshot.status.finished) return@command
        task.worker?.cancel()
        finish(task, JobStatus.CANCELLED, "Cancelled. Completed items were kept.")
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
        return try {
            journal.write(task.record)
            true
        } catch (e: Exception) {
            task.worker?.cancel()
            task.record.snapshot = next.copy(status = JobStatus.FAILED, finished = System.currentTimeMillis(),
                question = null, current = null, error = "Could not save the job checkpoint")
            try {
                journal.write(task.record)
            } catch (terminal: Exception) {
                runCatching { journal.retire(next.id) }.onFailure {
                    task.record.snapshot = task.snapshot.copy(error = "Journal unavailable. An older checkpoint may remain on disk.")
                }
            }
            false
        }
    }

    private fun finish(task: Task, status: JobStatus, message: String?) {
        commit(task, task.snapshot.copy(status = status, finished = System.currentTimeMillis(),
            current = null, question = null, error = message))
    }

    private fun schedule() {
        if (session?.revoked == true) return
        var slots = tasks.values.count { it.slot }
        val queued = tasks.values.filter { it.snapshot.status == JobStatus.QUEUED && !it.interrupted && !it.blocked }
        if (queued.isEmpty() && slots == 0) return stopForeground()
        if (session == null && queued.isNotEmpty()) {
            lateinit var request: ForegroundSession
            request = ForegroundSession(
                promoted = { command { if (session === request) promoted = true } },
                onUnavailable = { reason, keepQueued ->
                    command { if (session === request) interrupt(reason, keepQueued) }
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
            val kind = kinds[task.snapshot.kind]
            if (kind == null) {
                finish(task, JobStatus.FAILED, "This job type is not available in this version")
                continue
            }
            if (!commit(task, task.snapshot.copy(status = JobStatus.RUNNING))) continue
            // A timeout can arrive during fsync, before its owner command gets a turn.
            if (request.revoked) return
            task.admission = request
            task.slot = true
            slots++
            task.runnable.value = true
            if (task.worker == null) launch(task, kind)
        }
        if (slots == 0) stopForeground()
    }

    private fun stopForeground() {
        session?.let(foreground::stop)
        session = null
        promoted = false
    }

    private fun interrupt(reason: String, keepQueued: Boolean) {
        session = null
        promoted = false
        for (task in tasks.values) {
            val s = task.snapshot
            if (s.status.finished || (!task.slot && s.status != JobStatus.QUEUED && s.status != JobStatus.RUNNING)) continue
            if (keepQueued && s.status == JobStatus.QUEUED) {
                task.blocked = true
                commit(task, s.copy(current = reason))
                continue
            }
            task.runnable.value = false
            task.interrupted = task.worker != null
            task.worker?.cancel()
            commit(task, s.copy(status = JobStatus.PAUSED, current = reason, recovered = true))
        }
    }

    private fun launch(task: Task, kind: JobKind) {
        val ctx = ContextImpl(task)
        val worker = scope.async(start = CoroutineStart.LAZY) {
            ctx.checkpoint()
            kind.run(JSONObject(task.record.spec.toString()), ctx)
            ctx.flushProgress()
        }
        task.worker = worker
        worker.invokeOnCompletion { cause ->
            command {
                task.worker = null
                task.slot = false
                if (task.removed) tasks.remove(task.snapshot.id)
                if (task.interrupted || task.snapshot.status.finished) {
                    task.interrupted = false
                } else if (cause is CancellationException) {
                    finish(task, JobStatus.CANCELLED, "Cancelled. Completed items were kept.")
                } else if (cause != null) {
                    finish(task, JobStatus.FAILED, (cause as? FsException)?.userMessage ?: cause.message ?: cause.javaClass.simpleName)
                } else {
                    val issues = task.snapshot.results.any { it.outcome == ItemOutcome.FAILED }
                    finish(task, if (issues) JobStatus.COMPLETED_WITH_ISSUES else JobStatus.COMPLETED, null)
                }
            }
        }
        worker.start()
    }

    private inner class ContextImpl(private val task: Task) : JobContext {
        override val id = task.snapshot.id
        override val recovered = task.snapshot.recovered
        override val appContext get() = app()
        override val state = JSONObject(task.record.state.toString())
        private var defaultDecision: ConflictDecision? = null
        private var lastPersist = 0L
        private var lastPublish = 0L

        /** Synchronous JobContext methods must return only after the owner commits. */
        private fun <T> onOwner(action: () -> T): T = try {
            owner.submit<T> {
                if (task.snapshot.status.finished || task.interrupted) throw CancellationException()
                // A completed operation may have enqueued its checkpoint before timeout.
                // Let the owner's FIFO order decide whether interruption precedes this write.
                action()
            }.get()
        } catch (e: ExecutionException) {
            throw requireNotNull(e.cause)
        }

        private fun save(next: JobSnapshot) {
            if (!this@JobQueue.commit(task, next)) {
                publish()
                throw CancellationException("Job checkpoint failed")
            }
        }

        override suspend fun checkpoint() {
            kotlinx.coroutines.yield()
            if (!task.runnable.value) {
                onOwner {
                    if (!task.runnable.value) {
                        task.slot = false
                        task.admission = null
                        schedule()
                        publish()
                    }
                }
                task.runnable.first { it }
            }
            task.admission?.checkActive()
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

        override fun result(item: ItemResult) = onOwner {
            save(task.snapshot.copy(results = task.snapshot.results + item))
            publish()
        }

        override fun commit(result: ItemResult) = onOwner {
            task.record.state = JSONObject(state.toString())
            save(task.snapshot.copy(results = task.snapshot.results + result))
            publish()
        }

        override val previousResults get() = onOwner { task.snapshot.results }

        override suspend fun resolveConflict(existing: Entry, incomingName: String, incoming: Entry?): ConflictDecision {
            checkpoint()
            defaultDecision?.let { return it }
            val answer = CompletableDeferred<ConflictDecision>()
            onOwner {
                task.runnable.value = false
                task.slot = false
                task.admission = null
                val paused = task.snapshot.status == JobStatus.PAUSED
                save(task.snapshot.copy(status = if (paused) JobStatus.PAUSED else JobStatus.WAITING,
                    question = ConflictQuestion(existing, incomingName, incoming, answer)))
                schedule()
                publish()
            }
            val decision = answer.await()
            if (decision.choice == ConflictChoice.CANCEL) throw CancellationException("Cancelled at conflict")
            onOwner {
                val paused = task.snapshot.status == JobStatus.PAUSED
                save(task.snapshot.copy(status = if (paused) JobStatus.PAUSED else JobStatus.QUEUED, question = null))
                schedule()
                publish()
            }
            checkpoint()
            if (decision.applyToAll) defaultDecision = decision
            return decision
        }

        override fun saveState() = onOwner {
            // Detach nested objects before the worker resumes mutating them.
            task.record.state = JSONObject(state.toString())
            save(task.snapshot)
        }
    }
}

/** Only the queue owner can modify a record. Workers get their own mutable state. */
internal class JobRecord(
    var snapshot: JobSnapshot,
    val spec: JSONObject = JSONObject(),
    var state: JSONObject = JSONObject(),
) {
    fun encode(): JSONObject = with(snapshot) {
        JSONObject().put("version", 1).put("id", id).put("kind", kind).put("title", title)
            .put("spec", spec).put("state", state).put("status", status.name)
            .put("created", created).put("finished", finished).put("recovered", recovered)
            .put("bytesDone", bytesDone).put("bytesTotal", bytesTotal)
            .put("itemsDone", itemsDone).put("itemsTotal", itemsTotal)
            .put("current", current).put("error", error)
            .put("results", JSONArray().apply { results.forEach { put(it.toJson()) } })
    }

    companion object {
        fun decode(file: File, text: String = file.readText()): JobRecord {
            val input = org.json.JSONTokener(text)
            val rec = try {
                JSONObject(input)
            } catch (e: StackOverflowError) {
                throw IOException("Job record is too deeply nested", e)
            }
            require(input.nextClean() == '\u0000')
            // Original records had no version. Reject future formats before replay.
            require(!rec.has("version") || rec.get("version") == 1)
            val id = rec.get("id") as String
            require(UUID.fromString(id).toString() == id && file.name == "$id.json")
            fun number(key: String): Long? {
                if (rec.isNull(key)) return null
                val n = rec.get(key)
                require(n is Long || n is Int)
                return (n as Number).toLong()
            }
            fun count(key: String) = number(key)?.let { Math.toIntExact(it) }
            fun string(key: String) = if (rec.isNull(key)) null else rec.get(key) as String
            val results = rec.getJSONArray("results")
            val snapshot = JobSnapshot(
                id, (rec.get("kind") as String).also { require(it.isNotBlank()) },
                rec.get("title") as String, JobStatus.valueOf(rec.get("status") as String),
                created = requireNotNull(number("created")), finished = number("finished"),
                bytesDone = number("bytesDone") ?: 0L, bytesTotal = number("bytesTotal"),
                itemsDone = count("itemsDone") ?: 0, itemsTotal = count("itemsTotal"),
                current = string("current"), error = string("error"),
                recovered = if (rec.has("recovered")) rec.get("recovered") as Boolean else false,
                results = List(results.length()) { i ->
                    val item = results.getJSONObject(i)
                    require(item.get("name") is String && item.get("outcome") is String)
                    require(item.isNull("message") || item.get("message") is String)
                    ItemResult.fromJson(item)
                },
            )
            return JobRecord(snapshot, rec.getJSONObject("spec"), rec.getJSONObject("state"))
        }
    }
}

/** All access, including removal and recovery, runs on the queue's serial IO thread. */
internal open class JobJournal(private val dir: File) {
    private fun sync(directory: File) = FileChannel.open(directory.toPath(), READ).use { it.force(true) }

    private fun prepare() {
        if (!dir.isDirectory) {
            Files.createDirectory(dir.toPath())
            sync(requireNotNull(dir.parentFile))
        }
    }

    open fun write(record: JobRecord) {
        prepare()
        val id = record.snapshot.id
        val tmp = File.createTempFile("$id-", ".tmp", dir)
        try {
            tmp.outputStream().use {
                it.write(record.encode().toString().toByteArray())
                it.fd.sync()
            }
            Files.move(tmp.toPath(), File(dir, "$id.json").toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            sync(dir)
        } finally {
            tmp.delete()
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

    fun load(): List<JobRecord> {
        prepare()
        val files = dir.listFiles() ?: throw IOException("Cannot read job directory")
        return files.mapNotNull { file ->
            // The quarantine file itself is the durable failure marker, even on a full disk.
            if (file.extension == "bad") return@mapNotNull quarantined(file)
            if (file.extension != "json") return@mapNotNull null
            val contents = try {
                file.readText()
            } catch (e: IOException) {
                Logger.getLogger("FXJobs").warning("Cannot read ${file.name}. Will retry on next launch.")
                return@mapNotNull null
            }
            try {
                JobRecord.decode(file, contents)
            } catch (e: Exception) {
                val id = UUID.randomUUID().toString()
                try {
                    quarantine(file, id)
                    quarantined(File(dir, "$id.bad"))
                } catch (move: Exception) {
                    failure("Cannot read or move job record")
                }
            }
        }
    }

    private fun quarantined(file: File): JobRecord? {
        val id = file.nameWithoutExtension
        if (runCatching { UUID.fromString(id).toString() }.getOrNull() != id) return null
        val time = file.lastModified()
        return JobRecord(JobSnapshot(id, "journal", "Job recovery", JobStatus.FAILED,
            error = "Damaged or unsupported job record moved aside", created = time, finished = time))
    }

    fun failure(message: String) = JobRecord(JobSnapshot(
        UUID.randomUUID().toString(), "journal", "Job recovery", JobStatus.FAILED,
        error = message, finished = System.currentTimeMillis(),
    ))
}
