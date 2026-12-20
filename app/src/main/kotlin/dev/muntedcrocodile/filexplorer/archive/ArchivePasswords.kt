// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import java.util.UUID
import java.util.Timer
import java.util.TimerTask

/**
 * Archive passwords, kept in memory only (never written to disk or job records).
 * Browsing uses the password stored for a container; jobs receive a one-off reference
 * so a job record can name its password without containing it.
 */
object ArchivePasswords {
    private val tabs = PasswordCache<Location>()
    private val jobs = PasswordCache<String>()

    fun set(container: Location, password: CharArray, tabId: String? = null) {
        tabs.put(container, password, tabId)
        ArchiveFileSystem.invalidate(container)
    }

    internal fun get(container: Location) = tabs.borrow(container)
    fun forget(container: Location) = tabs.remove(container)
    fun closeTab(tabId: String) = tabs.release(tabId)

    /** Keeps [password] for a job and returns the reference to put in the job spec. */
    fun remember(password: CharArray): String {
        val ref = UUID.randomUUID().toString()
        jobs.put(ref, password)
        return ref
    }

    internal fun byRef(ref: String) = jobs.borrow(ref)
    fun forgetRef(ref: String) = jobs.remove(ref)
    fun clearAll() { tabs.clear(); jobs.clear() }
}

/** One credential per container or queued job, with a hard five-minute expiry.
 * A running reader/job owns a private copy until its finally block.
 */
internal class PasswordCache<K>(private val lifetimeMs: Long = 300_000) {
    private class Secret(val chars: CharArray, val owner: String?, val expiry: TimerTask, val start: Long)
    private val values = HashMap<K, Secret>()

    @Synchronized fun put(key: K, password: CharArray, owner: String? = null) {
        remove(key)
        val expiry = object : TimerTask() {
            override fun run() = synchronized(this@PasswordCache) {
                if (values[key]?.expiry === this) remove(key)
            }
        }
        values[key] = Secret(password.copyOf(), owner, expiry, System.nanoTime())
        timer.schedule(expiry, lifetimeMs)
    }

    @Synchronized fun borrow(key: K): CharArray? {
        val value = values[key] ?: return null
        if ((System.nanoTime() - value.start) / 1_000_000 < lifetimeMs) return value.chars.copyOf()
        remove(key)
        return null
    }

    @Synchronized fun remove(key: K) {
        val value = values.remove(key) ?: return
        value.expiry.cancel()
        value.chars.fill('\u0000')
    }

    @Synchronized fun release(owner: String) = values.filterValues { it.owner == owner }.keys.forEach(::remove)
    @Synchronized fun clear() = values.keys.toList().forEach(::remove)

    companion object { private val timer = Timer("Archive credential expiry", true) }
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
