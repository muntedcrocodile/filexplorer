package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import java.util.Collections
import java.util.UUID

/** Facts-only access to ORIGINAL backend instances. No read/close/retry/delete capability. */
data class ApplicationIoInspection(val generation: String?, val entries: List<OwnedIoCustodyFact>,
    val truncated: Boolean, val retained: Boolean)

class ApplicationIoCustody {
    internal class Lease(val generation: String = UUID.randomUUID().toString())
    private class Slot(val lease: Lease) {
        var captureStarted = false
        var captured = false
        var originalBackends: List<StorageBackend>? = null
        var backends: List<Pair<String, OwnedIoInspection>> = emptyList()
    }
    private val lock = Any()
    private var slot: Slot? = null
    internal fun reserve(): Outcome<Lease> = synchronized(lock) {
        if (slot != null) unavailable(FailureCode.CONFLICT, "Original backend IO custody is retained")
        else Lease().also { slot = Slot(it) }.let { Outcome.Success(it) }
    }
    /** Called synchronously before the registry/facade can expose any new owned port. */
    internal fun capture(lease: Lease, backends: List<StorageBackend>) {
        synchronized(lock) {
            val current = checkNotNull(slot); check(current.lease === lease && !current.captureStarted)
            current.captureStarted = true; current.originalBackends = backends
        }
        val actual = ArrayList<Pair<String, OwnedIoInspection>>()
        val iterator = backends.iterator(); var visited = 0
        while (iterator.hasNext()) {
            require(++visited <= 16) { "Backend owner bound exceeded" }
            val backend = iterator.next()
            if (backend is OwnedIoInspection) actual += backend.id to backend
        }
        synchronized(lock) {
            val current = checkNotNull(slot); check(current.lease === lease && !current.captured)
            current.backends = Collections.unmodifiableList(actual); current.captured = true
        }
    }
    fun holdsOwner(): Boolean = synchronized(lock) { slot != null }
    fun inspect(limit: Int = 128): Outcome<ApplicationIoInspection> {
        if (limit !in 1..1000) return unavailable(FailureCode.INVALID_INPUT, "Owned IO inspection limit must be 1–1000")
        val current = synchronized(lock) { slot } ?: return Outcome.Success(ApplicationIoInspection(null, emptyList(), false, false))
        val backends = synchronized(lock) { current.backends }
        if (synchronized(lock) { current.captureStarted && !current.captured })
            return unavailable(FailureCode.IO, "Original backend capture is incomplete; actual instances remain retained")
        val entries = ArrayList<OwnedIoCustodyFact>(); var truncated = false
        for ((backendId, actual) in backends) {
            val remaining = limit - entries.size
            val snapshot = when (val result = actual.inspectOwnedIo(maxOf(1, remaining))) {
                is Outcome.Failed -> return unavailable(result.failure.code, "Original backend IO facts are unavailable; ownership remains retained")
                is Outcome.Success -> result.value
            }
            val iterator = snapshot.entries.iterator()
            while (iterator.hasNext()) {
                if (entries.size == limit) { truncated = true; break }
                val fact = iterator.next()
                if (fact.backendId != backendId) return unavailable(FailureCode.CHANGED, "Owned IO issuer attribution changed")
                entries += fact
            }
            truncated = truncated || snapshot.truncated
        }
        return synchronized(lock) {
            if (slot !== current) unavailable(FailureCode.CHANGED, "Original backend IO generation changed during inspection")
            else Outcome.Success(ApplicationIoInspection(current.lease.generation, Collections.unmodifiableList(entries), truncated, true))
        }
    }
    /** Consumers/jobs/remotes must already be joined. This inspects only; it never cleans up
     * an orphan, retries a failed close, or acknowledges away an actual live resource. */
    internal fun releaseIfEmpty(lease: Lease): Outcome<Unit> {
        val current = synchronized(lock) { slot }
        if (current == null || current.lease !== lease) return unavailable(FailureCode.CHANGED, "Original backend IO lease is stale")
        val inspection = when (val result = inspect(1)) { is Outcome.Failed -> return result; is Outcome.Success -> result.value }
        if (inspection.entries.isNotEmpty() || inspection.truncated)
            return unavailable(FailureCode.AMBIGUOUS_OUTCOME, "Actual backend IO remains owned; runtime shutdown requires attention")
        return synchronized(lock) {
            if (slot !== current) unavailable(FailureCode.CHANGED, "Original backend IO generation changed")
            else { slot = null; Outcome.Success(Unit) }
        }
    }
    private fun unavailable(code: FailureCode, message: String) = Outcome.Failed(Failure(code, message))
}
