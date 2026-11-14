// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Location
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Archive passwords, kept in memory only (never written to disk or job records).
 * Browsing uses the password stored for a container; jobs receive a one-off reference
 * so a job record can name its password without containing it.
 */
object ArchivePasswords {
    private val byContainer = ConcurrentHashMap<Location, CharArray>()
    private val byRef = ConcurrentHashMap<String, CharArray>()

    fun set(container: Location, password: CharArray) { byContainer.put(container, password.copyOf())?.fill('\u0000') }
    fun get(container: Location): CharArray? = byContainer[container]
    fun forget(container: Location) { byContainer.remove(container)?.fill('\u0000') }

    /** Keeps [password] for a job and returns the reference to put in the job spec. */
    fun remember(password: CharArray): String {
        val ref = UUID.randomUUID().toString()
        byRef[ref] = password.copyOf()
        return ref
    }

    fun byRef(ref: String): CharArray? = byRef[ref]
    fun forgetRef(ref: String) { byRef.remove(ref)?.fill('\u0000') }

    fun clearAll() {
        byContainer.values.forEach { it.fill('\u0000') }
        byContainer.clear()
        byRef.values.forEach { it.fill('\u0000') }
        byRef.clear()
    }
}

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
