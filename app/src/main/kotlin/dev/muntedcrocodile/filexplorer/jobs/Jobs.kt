// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.jobs

import android.content.Context
import android.util.Log
import dev.muntedcrocodile.filexplorer.fs.Entry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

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

/**
 * Durable job queue. Each job is a JSON record under filesDir/jobs; running jobs are
 * resumed after process death, paused jobs stay paused, finished jobs keep their results.
 */
object JobManager {
    private const val TAG = "FXJobs"
    private val kinds = ConcurrentHashMap<String, JobKind>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = ConcurrentHashMap<String, Job>()
    private val records = ConcurrentHashMap<String, JSONObject>()
    private val controls = ConcurrentHashMap<String, MutableStateFlow<Boolean>>() // paused flag
    private val conflictDefaults = ConcurrentHashMap<String, ConflictDecision>()
    private val parallel = Semaphore(2)
    private val _jobs = MutableStateFlow<List<JobSnapshot>>(emptyList())
    val jobs: StateFlow<List<JobSnapshot>> = _jobs.asStateFlow()
    private lateinit var dir: File
    private lateinit var app: Context
    @Volatile private var started = false

    fun register(kind: JobKind) { kinds[kind.kind] = kind }

    @Synchronized
    fun start(context: Context) {
        if (started) return
        started = true
        app = context.applicationContext
        dir = File(app.filesDir, "jobs").apply { mkdirs() }
        val loaded = dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty().mapNotNull { f ->
            runCatching { JSONObject(f.readText()) }.onFailure { Log.w(TAG, "Unreadable job record ${f.name}") }.getOrNull()
        }
        for (rec in loaded) {
            val id = rec.getString("id")
            records[id] = rec
            val status = JobStatus.valueOf(rec.getString("status"))
            if (status == JobStatus.RUNNING || status == JobStatus.WAITING || status == JobStatus.QUEUED) {
                rec.put("recovered", true)
                launch(id, recovered = true)
            } else if (status == JobStatus.PAUSED) {
                controls[id] = MutableStateFlow(true)
            }
        }
        publish()
    }

    fun submit(kind: String, title: String, spec: JSONObject): String {
        require(kinds.containsKey(kind)) { "Unknown job kind $kind" }
        val id = UUID.randomUUID().toString()
        val rec = JSONObject().put("id", id).put("kind", kind).put("title", title).put("spec", spec)
            .put("status", JobStatus.QUEUED.name).put("state", JSONObject()).put("results", JSONArray())
            .put("created", System.currentTimeMillis())
        records[id] = rec
        persist(id)
        launch(id, recovered = false)
        publish()
        return id
    }

    fun pause(id: String) {
        val rec = records[id] ?: return
        if (JobStatus.valueOf(rec.getString("status")).finished) return
        controls.getOrPut(id) { MutableStateFlow(false) }.value = true
        setStatus(id, JobStatus.PAUSED)
    }

    fun resume(id: String) {
        val rec = records[id] ?: return
        val status = JobStatus.valueOf(rec.getString("status"))
        if (status.finished) return
        controls.getOrPut(id) { MutableStateFlow(false) }.value = false
        if (running[id]?.isActive == true) setStatus(id, JobStatus.RUNNING) else launch(id, recovered = true)
    }

    fun cancel(id: String) {
        val rec = records[id] ?: return
        if (JobStatus.valueOf(rec.getString("status")).finished) return
        val job = running[id]
        if (job != null && job.isActive) {
            controls[id]?.value = false
            job.cancel(CancellationException("Cancelled by user"))
        } else {
            finish(id, JobStatus.CANCELLED, "Cancelled")
        }
    }

    /** Removes finished job records. */
    fun clearFinished() {
        for ((id, rec) in records) {
            if (JobStatus.valueOf(rec.getString("status")).finished) {
                records.remove(id)
                File(dir, "$id.json").delete()
            }
        }
        publish()
    }

    fun remove(id: String) {
        val rec = records[id] ?: return
        if (!JobStatus.valueOf(rec.getString("status")).finished) return
        records.remove(id)
        File(dir, "$id.json").delete()
        publish()
    }

    private val questions = ConcurrentHashMap<String, ConflictQuestion>()

    private fun launch(id: String, recovered: Boolean) {
        val rec = records[id] ?: return
        val kind = kinds[rec.getString("kind")]
        if (kind == null) { finish(id, JobStatus.FAILED, "This job type is not available in this version"); return }
        val paused = controls.getOrPut(id) { MutableStateFlow(false) }
        JobService.ensureRunning(app)
        running[id] = scope.launch {
            parallel.withPermit {
                setStatus(id, if (paused.value) JobStatus.PAUSED else JobStatus.RUNNING)
                val ctx = ContextImpl(id, rec, paused, recovered)
                try {
                    ctx.checkpoint()
                    kind.run(rec.getJSONObject("spec"), ctx)
                    val results = ctx.previousResults
                    val issues = results.any { it.outcome == ItemOutcome.FAILED }
                    finish(id, if (issues) JobStatus.COMPLETED_WITH_ISSUES else JobStatus.COMPLETED, null)
                } catch (e: CancellationException) {
                    finish(id, JobStatus.CANCELLED, "Cancelled; completed items were kept")
                } catch (e: Throwable) {
                    Log.w(TAG, "Job $id failed: ${e.javaClass.simpleName}")
                    finish(id, JobStatus.FAILED, (e as? dev.muntedcrocodile.filexplorer.fs.FsException)?.userMessage ?: e.message ?: e.javaClass.simpleName)
                } finally {
                    running.remove(id)
                    questions.remove(id)
                    conflictDefaults.remove(id)
                    publish()
                    if (running.isEmpty()) JobService.stopIfIdle(app)
                }
            }
        }
    }

    fun hasActiveJobs() = running.values.any { it.isActive }

    private class ContextImpl(
        override val id: String, private val rec: JSONObject,
        private val paused: MutableStateFlow<Boolean>, override val recovered: Boolean,
    ) : JobContext {
        override val appContext: Context get() = app
        override val state: JSONObject get() = rec.getJSONObject("state")
        private var lastPersist = 0L

        override suspend fun checkpoint() {
            kotlinx.coroutines.yield()
            if (paused.value) {
                setStatus(id, JobStatus.PAUSED)
                paused.first { !it }
                setStatus(id, JobStatus.RUNNING)
            }
        }

        override fun progress(bytesDone: Long, bytesTotal: Long?, itemsDone: Int, itemsTotal: Int?, current: String?) {
            synchronized(rec) {
                rec.put("bytesDone", bytesDone).put("bytesTotal", bytesTotal ?: JSONObject.NULL)
                    .put("itemsDone", itemsDone).put("itemsTotal", itemsTotal ?: JSONObject.NULL)
                    .put("current", current ?: JSONObject.NULL)
            }
            val now = System.currentTimeMillis()
            if (now - lastPersist > 1000) { lastPersist = now; persist(id) }
            publishThrottled()
        }

        override fun result(item: ItemResult) {
            synchronized(rec) { rec.getJSONArray("results").put(item.toJson()) }
            persist(id)
            publish()
        }

        override val previousResults: List<ItemResult>
            get() = synchronized(rec) {
                val a = rec.getJSONArray("results")
                (0 until a.length()).map { ItemResult.fromJson(a.getJSONObject(it)) }
            }

        override suspend fun resolveConflict(existing: Entry, incomingName: String, incoming: Entry?): ConflictDecision {
            conflictDefaults[id]?.let { return it }
            val answer = CompletableDeferred<ConflictDecision>()
            questions[id] = ConflictQuestion(existing, incomingName, incoming, answer)
            setStatus(id, JobStatus.WAITING)
            val decision = try { answer.await() } finally { questions.remove(id) }
            setStatus(id, JobStatus.RUNNING)
            if (decision.applyToAll) conflictDefaults[id] = decision
            if (decision.choice == ConflictChoice.CANCEL) throw CancellationException("Cancelled at conflict")
            return decision
        }

        override fun saveState() = persist(id)
    }

    private fun setStatus(id: String, status: JobStatus) {
        val rec = records[id] ?: return
        synchronized(rec) { rec.put("status", status.name) }
        persist(id)
        publish()
    }

    private fun finish(id: String, status: JobStatus, error: String?) {
        val rec = records[id] ?: return
        synchronized(rec) {
            rec.put("status", status.name).put("finished", System.currentTimeMillis()).put("current", JSONObject.NULL)
            if (error != null) rec.put("error", error)
        }
        persist(id)
        publish()
    }

    private fun persist(id: String) {
        val rec = records[id] ?: return
        val text = synchronized(rec) { rec.toString() }
        val tmp = File(dir, "$id.json.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(File(dir, "$id.json"))) Log.w(TAG, "Could not persist job $id")
    }

    @Volatile private var lastPublish = 0L
    private fun publishThrottled() {
        val now = System.currentTimeMillis()
        if (now - lastPublish > 200) publish()
    }

    @Synchronized
    private fun publish() {
        lastPublish = System.currentTimeMillis()
        _jobs.update {
            records.values.map { snapshot(it) }.sortedByDescending { it.created }
        }
    }

    private fun snapshot(rec: JSONObject): JobSnapshot = synchronized(rec) {
        val results = rec.getJSONArray("results")
        val id = rec.getString("id")
        JobSnapshot(
            id = id, kind = rec.getString("kind"), title = rec.getString("title"),
            status = JobStatus.valueOf(rec.getString("status")),
            bytesDone = rec.optLong("bytesDone", 0),
            bytesTotal = if (rec.isNull("bytesTotal") || !rec.has("bytesTotal")) null else rec.getLong("bytesTotal"),
            itemsDone = rec.optInt("itemsDone", 0),
            itemsTotal = if (rec.isNull("itemsTotal") || !rec.has("itemsTotal")) null else rec.getInt("itemsTotal"),
            current = if (rec.isNull("current")) null else rec.optString("current").takeIf { it.isNotEmpty() },
            results = (0 until results.length()).map { ItemResult.fromJson(results.getJSONObject(it)) },
            error = rec.optString("error").takeIf { it.isNotEmpty() },
            created = rec.optLong("created"),
            finished = if (rec.has("finished")) rec.getLong("finished") else null,
            question = questions[id],
            recovered = rec.optBoolean("recovered"),
        )
    }
}
