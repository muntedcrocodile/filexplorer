package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.storage.ObservedPathStreamWriter
import dev.muntedcrocodile.filexplorer.core.JobId
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.IdentityHashMap

/** Actual live resources, not a queue/receipt. A failed join remains owned and is never retried
 * into a successful acknowledgement. Opening a stream is forbidden from mutating before register. */
internal class ObservedStreamOwnership(private val failed: () -> Unit) {
    internal class Lease(val writer: ObservedPathStreamWriter, val job: JobId) {
        val mutex = Mutex(); var joined = false; var failure: Throwable? = null
    }
    private val lock = Any()
    private val owned = IdentityHashMap<ObservedPathStreamWriter, Lease>()
    private var stopping = false
    val quiescent: Boolean get() = synchronized(lock) { owned.isEmpty() }
    fun register(writer: ObservedPathStreamWriter, job: JobId): Lease {
        val (lease, abort) = synchronized(lock) {
            check(!owned.containsKey(writer))
            // Serial engine normally owns one; registration still precedes any effect.
            check(owned.size < 16)
            val value = Lease(writer, job); owned[writer] = value; value to stopping
        }
        if (abort) runCatching { writer.abort() }
        return lease
    }
    fun abortJob(job: JobId) {
        val values = synchronized(lock) { owned.values.filter { it.job == job } }
        values.forEach { runCatching { it.writer.abort() } }
    }
    fun abortAll() {
        val values = synchronized(lock) { stopping = true; owned.values.toList() }
        values.forEach { runCatching { it.writer.abort() } }
    }
    suspend fun close(lease: Lease) = withContext(NonCancellable + Dispatchers.IO) { lease.mutex.withLock {
        if (lease.joined) return@withLock
        lease.failure?.let { throw it }
        runCatching { lease.writer.abort() } // signal is never a closure acknowledgement
        try {
            lease.writer.closeAndJoin()
            synchronized(lock) { check(owned[lease.writer] === lease); owned.remove(lease.writer); lease.joined = true }
        } catch (failure: Throwable) { lease.failure = failure; failed(); throw failure }
    } }
    suspend fun closeOutstanding() {
        val values = synchronized(lock) { owned.values.toList() }
        for (lease in values) close(lease)
        check(quiescent)
    }
}
