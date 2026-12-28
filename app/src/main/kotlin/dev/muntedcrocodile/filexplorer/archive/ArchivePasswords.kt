// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.jobs.JobContext
import dev.muntedcrocodile.filexplorer.jobs.JobManager
import java.util.Timer
import java.util.TimerTask
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/**
 * Archive passwords, kept in memory only (never written to disk or job records).
 * Browsing uses the password stored for a container; jobs receive a one-off reference
 * so a job record can name its password without containing it.
 */
object ArchivePasswords {
    private val scope = ThreadLocal<String?>()
    private val tabs = PasswordCache<Pair<String, Location>>()
    // The job queue releases job references only in JobKind.onTerminal. A queued or paused job may
    // wait longer than any fixed lifetime, so job references never expire on a timer.
    private val jobs = PasswordCache<String>(lifetimeMs = null)
    // Passwords of the archives a job reads from, see [ArchiveAccess]. Released with the job too.
    private val given = PasswordCache<Pair<String, Location>>(lifetimeMs = null)
    internal val owner get() = scope.get()

    /** Wrap each tab's listing, staging, navigation and viewer calls here. The scope
     * follows dispatcher switches. Unscoped calls cannot borrow tab passwords.
     */
    suspend fun <T> withTab(tabId: String, block: suspend () -> T): T =
        withContext(scope.asContextElement("tab:$tabId") + Stopping.with(currentCoroutineContext()[Job])) { block() }

    /** [fs] with each call made in the tab's scope, for viewers that read on their own
     * threads. Opened streams keep the password and source lease they started with.
     */
    fun scoped(fs: FileSystem, tabId: String): FileSystem = object : FileSystem by fs {
        private fun <T> inTab(block: () -> T): T {
            val previous = scope.get()
            scope.set("tab:$tabId")
            try { return block() } finally { scope.set(previous) }
        }
        override fun list(dir: Location) = inTab { fs.list(dir) }
        override fun stat(location: Location) = inTab { fs.stat(location) }
        override fun capabilities(location: Location) = inTab { fs.capabilities(location) }
        override fun openInput(location: Location, offset: Long) = inTab { fs.openInput(location, offset) }
    }

    internal suspend fun <T> withJob(id: String, block: suspend () -> T): T =
        withContext(scope.asContextElement("job:$id") + Stopping.with(currentCoroutineContext()[Job])) { block() }

    fun set(container: Location, password: CharArray, tabId: String? = null) {
        val key = tabId?.let { "tab:$it" } ?: owner ?: return
        tabs.put(key to container, password, key)
        ArchiveFileSystem.invalidate(container)
    }

    internal fun get(container: Location) = owner?.let { (it to container).let { key -> tabs.borrow(key) ?: given.borrow(key) } }

    /** Gives [job] the passwords the calling tab has for [containers]. */
    internal fun give(containers: List<Location>, job: String) = containers.forEach { container ->
        get(container).usePassword { password -> password?.let { keep(container, it, job) } }
    }

    /** Keeps a password that [job] was given or asked for until [release]. */
    internal fun keep(container: Location, password: CharArray, job: String) {
        val key = "job:$job"
        given.put(key to container, password, key)
    }

    internal fun release(job: String) {
        tabs.release("job:$job")
        given.release("job:$job")
    }

    fun forget(container: Location) { owner?.let { tabs.remove(it to container) } }
    fun closeTab(tabId: String) = tabs.release("tab:$tabId")

    internal class Prompt(val id: String, val container: Location, val wrong: Boolean) {
        val ready = CompletableDeferred<Unit>()
        @Synchronized fun submit(password: CharArray) {
            val key = "job:$id"
            password.usePassword {
                if (!ready.isActive) return
                tabs.put(key to container, it!!, key)
            }
            jobControl.resume(id)
            ready.complete(Unit)
        }
        @Synchronized fun cancel() = ready.cancel()
    }

    internal val prompts = MutableStateFlow<List<Prompt>>(emptyList())

    internal class JobControl(val pause: (String) -> Unit, val resume: (String) -> Unit)

    /** Host tests run jobs without the app's queue. */
    @Volatile internal var jobControl = JobControl({ JobManager.pause(it) }, { JobManager.resume(it) })

    internal suspend fun await(ctx: JobContext, container: Location, wrong: Boolean): CharArray {
        val prompt = Prompt(ctx.id, container, wrong)
        jobControl.pause(ctx.id)
        prompts.update { it + prompt }
        try {
            prompt.ready.await()
            ctx.checkpoint()
            return get(container) ?: throw ArchiveErrors.needPassword(container, false)
        } finally {
            prompt.cancel()
            prompts.update { it - prompt }
            forget(container)
        }
    }

    /** Keeps [password] for a job and returns the reference to put in the job spec. */
    fun remember(password: CharArray): String {
        val ref = UUID.randomUUID().toString()
        jobs.put(ref, password)
        return ref
    }

    /** Each run borrows a copy. Only [JobKind.onTerminal] releases the reference, so a job
     * admitted late or resumed after a foreground timeout still finds its password.
     */
    internal fun byRef(ref: String) = jobs.borrow(ref)
    fun forgetRef(ref: String) = jobs.remove(ref)
    fun clearAll() { tabs.clear(); jobs.clear(); given.clear() }
}

/** One credential per container or queued job. Tab entries have a hard five-minute
 * expiry; a null [lifetimeMs] keeps entries until removed. A running reader/job owns a
 * private copy until its finally block.
 */
internal class PasswordCache<K>(private val lifetimeMs: Long? = 300_000) {
    private class Secret(val chars: CharArray, val owner: String?, val expiry: TimerTask?, val start: Long)
    private val values = HashMap<K, Secret>()

    @Synchronized fun put(key: K, password: CharArray, owner: String? = null) {
        remove(key)
        val expiry = lifetimeMs?.let { lifetime ->
            object : TimerTask() {
                override fun run() = synchronized(this@PasswordCache) {
                    if (values[key]?.expiry === this) remove(key)
                }
            }.also { timer.schedule(it, lifetime) }
        }
        values[key] = Secret(password.copyOf(), owner, expiry, clock())
    }

    @Synchronized fun borrow(key: K): CharArray? {
        val value = values[key] ?: return null
        if (lifetimeMs == null || clock() - value.start < lifetimeMs) return value.chars.copyOf()
        remove(key)
        return null
    }

    @Synchronized fun remove(key: K) {
        val value = values.remove(key) ?: return
        value.expiry?.cancel()
        value.chars.fill('\u0000')
    }

    @Synchronized fun release(owner: String) = values.filterValues { it.owner == owner }.keys.forEach(::remove)
    @Synchronized fun clear() = values.keys.toList().forEach(::remove)

    companion object {
        private val timer = Timer("Archive credential expiry", true)
        /** Milliseconds on a monotonic clock. Tests advance it instead of sleeping. */
        @Volatile internal var clock: () -> Long = { System.nanoTime() / 1_000_000 }
    }
}

internal inline fun <T> CharArray?.usePassword(block: (CharArray?) -> T): T =
    try { block(this) } finally { this?.fill('\u0000') }

/** Why an archive needs a password; attached as the cause of an [FsError.AUTH] exception. */
class PasswordNeeded(val container: Location, val wrongPassword: Boolean) :
    Exception(if (wrongPassword) "Wrong password" else "Password required")

/** Attached as the cause of the exception thrown when a container must be copied locally first. */
class StagingNeeded(val request: ArchiveStaging.Request) : Exception("Local copy required")

/** Helpers the explorer uses to turn archive errors into the right dialog. */
object ArchiveErrors {
    /** The container whose password is missing or wrong, or null when [e] is a different error. */
    fun passwordNeeded(e: Throwable): PasswordNeeded? = generateSequence(e) { it.cause }.filterIsInstance<PasswordNeeded>().firstOrNull()

    /** The copy the user must agree to before this archive can be opened, or null. */
    fun stagingNeeded(e: Throwable): ArchiveStaging.Request? = generateSequence(e) { it.cause }.filterIsInstance<StagingNeeded>().firstOrNull()?.request

    internal fun needPassword(container: Location, wrong: Boolean): FsException = FsException(
        FsError.AUTH,
        if (wrong) "Wrong password for ${container.name}" else "${container.name} is password protected",
        PasswordNeeded(container, wrong),
    )
}
