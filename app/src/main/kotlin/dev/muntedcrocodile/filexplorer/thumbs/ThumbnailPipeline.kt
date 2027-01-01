// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.FsException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thrown by a loader when nothing could be attempted for now (no usable session
 * without asking the user). Shown as [ThumbState.Icon], not a failure, but asked again on Refresh.
 */
class NoThumbnailYet : Exception("No preview for now")

/** A live request for one entry at one size. Release it when the tile or row leaves composition. */
interface ThumbRequest {
    val state: StateFlow<ThumbState>

    /** Idempotent. The shared load is cancelled when its last requester releases. */
    fun release()
}

/** A request that is answered already. */
internal class FixedRequest(value: ThumbState) : ThumbRequest {
    override val state: StateFlow<ThumbState> = MutableStateFlow(value).asStateFlow()
    override fun release() = Unit
}

/**
 * The thumbnail core: serves memory and disk cache hits,
 * shares one load per key among concurrent requesters (reference counted, cancelled when the last
 * one releases), and remembers failures for the session until [retryFailed].
 *
 * A cancelled load never populates a cache and never becomes [ThumbState.Failed].
 */
class ThumbnailPipeline(
    private val memory: MemoryThumbCache,
    private val disk: DiskThumbCache?,
    /** Runs loads; its dispatcher should allow blocking I/O. */
    private val scope: CoroutineScope,
    private val loaders: ThumbLoaders,
    diskParallelism: Int = DISK_PARALLELISM,
) {
    private val diskLimiter = LifoLimiter(diskParallelism)
    /** Each waiting write keeps its bitmap in memory, outside the memory cache's limit. */
    private val pendingWrites = Semaphore(MAX_PENDING_WRITES)

    private val lock = Any()
    private val slots = HashMap<ThumbKey, Slot>()
    /** What loads came to when it was no picture, so that scrolling back does not ask again. */
    private val remembered = object : LinkedHashMap<ThumbKey, Outcome>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ThumbKey, Outcome>?) = size > REMEMBERED_OUTCOMES
    }
    private var clearEpoch = 0L
    private val scopeEpochs = HashMap<String, Long>()

    private val loadingCount = MutableStateFlow(0)
    private val failedCount = MutableStateFlow(0)

    /** Currently requested keys whose load is queued or running. */
    val loading: StateFlow<Int> = loadingCount.asStateFlow()

    /** Currently requested keys that failed (shown with "!" until Refresh). */
    val failed: StateFlow<Int> = failedCount.asStateFlow()

    fun request(entry: Entry, px: Int): ThumbRequest {
        require(px > 0) { "px must be positive" }
        return when (val plan = thumbPlan(entry, px)) {
            is ThumbState.Icon -> FixedRequest(plan)
            is ThumbLoad -> synchronized(lock) {
                val slot = slots.getOrPut(plan.key) { newSlot(plan) }
                slot.refs++
                updateCounts()
                SlotRequest(slot)
            }
        }
    }

    /**
     * What a request would show right now without starting anything: the fixed icon, a cached or
     * remembered outcome, or null when a load would be needed. No I/O.
     */
    fun peek(entry: Entry, px: Int): ThumbState? = when (val plan = thumbPlan(entry, px)) {
        is ThumbState.Icon -> plan
        is ThumbLoad -> synchronized(lock) {
            slots[plan.key]?.state?.value ?: remembered[plan.key]?.state ?: memory.peek(plan.key)?.let { ThumbState.Ready(it) }
        }
    }

    /** Forgets session failures and [NoThumbnailYet] icons, and reloads those still on screen (Refresh). */
    fun retryFailed() {
        loaders.onRefresh()
        synchronized(lock) {
            val again = slots.values.filter { it.state.value is ThumbState.Failed || remembered[it.key]?.refreshable == true }
            remembered.values.removeAll { it.refreshable }
            again.forEach(::startLoad)
            updateCounts()
        }
    }

    /** Wipes memory, disk and remembered outcomes; requested keys reload. Blocking disk I/O. */
    fun clearAll() = clear(null) { disk?.clearAll() }

    /** Wipes one scope (a remote connection id, or [ThumbKey.SCOPE_LOCAL]/[ThumbKey.SCOPE_DOCUMENT]). Throws when files are left. Blocking disk I/O. */
    fun clearScope(scope: String) = clear(scope) { disk?.clearScope(scope) }

    /** Wipes every remote scope: [connections], and on disk also connections that are not known any more. As [clearScope]. */
    fun clearRemote(connections: Set<String>) {
        var failure: IOException? = null
        // One connection whose files are left must not keep the pictures of the others.
        fun attempt(wipe: () -> Unit) = try { wipe() } catch (e: IOException) { failure = failure ?: e }
        connections.forEach { attempt { clearScope(it) } }
        attempt { disk?.clearAllBut(setOf(ThumbKey.SCOPE_LOCAL, ThumbKey.SCOPE_DOCUMENT)) }
        failure?.let { throw it }
    }

    private fun clear(scope: String?, wipeDisk: () -> Unit) {
        fun covers(key: ThumbKey) = scope == null || key.scope == scope
        fun wipeMemory() {
            if (scope == null) clearEpoch++ else scopeEpochs[scope] = (scopeEpochs[scope] ?: 0) + 1
            if (scope == null) memory.clear() else memory.removeScope(scope)
        }
        synchronized(lock) {
            wipeMemory()
            remembered.keys.removeAll(::covers)
        }
        try {
            wipeDisk()
        } finally {
            synchronized(lock) {
                // A load that read a pre-wipe disk file while the wipe ran must not stay cached.
                wipeMemory()
                slots.values.filter { covers(it.key) }.forEach(::startLoad)
                updateCounts()
            }
        }
    }

    /** Disk bytes used by thumbnails. Blocking disk I/O. */
    fun usedBytes(): Long = disk?.usedBytes() ?: 0

    /** [refreshable]: Refresh asks again. */
    private class Outcome(val state: ThumbState, val refreshable: Boolean)

    private inner class Slot(val load: ThumbLoad) {
        val key get() = load.key
        var refs = 0
        var released = false
        /** Bumped on every (re)start so a superseded load cannot publish. */
        var generation = 0
        var job: Job? = null
        val state = MutableStateFlow<ThumbState>(ThumbState.Loading)
    }

    private fun newSlot(load: ThumbLoad): Slot {
        val slot = Slot(load)
        val known = remembered[load.key]?.state ?: memory.get(load.key)?.let { ThumbState.Ready(it) }
        if (known != null) slot.state.value = known else startLoad(slot)
        return slot
    }

    /** Caller holds [lock]. */
    private fun startLoad(slot: Slot) {
        slot.job?.cancel()
        val generation = ++slot.generation
        val epoch = epochOf(slot.key.scope)
        slot.state.value = ThumbState.Loading
        slot.job = scope.launch { load(slot, generation, epoch) }
    }

    private suspend fun load(slot: Slot, generation: Int, epoch: Pair<Long, Long>) {
        var fromDisk = false
        var notYet = false
        val outcome: ThumbState = try {
            val cached = disk?.takeIf { persistable(slot.key) }?.let { cache -> diskLimiter.withPermit { cache.get(slot.key) } }
            currentCoroutineContext().ensureActive()
            if (cached != null) {
                fromDisk = true
                ThumbState.Ready(cached)
            } else {
                loaders.load(slot.load)?.let { ThumbState.Ready(it) } ?: ThumbState.Icon(ThumbPlans.NO_PREVIEW)
            }
        } catch (e: CancellationException) {
            // Our own cancellation propagates; a source's internal timeout is a failure.
            currentCoroutineContext().ensureActive()
            ThumbState.Failed(TIMED_OUT)
        } catch (_: NoThumbnailYet) {
            notYet = true
            ThumbState.Icon(ThumbPlans.NO_PREVIEW)
        } catch (e: Exception) {
            ThumbState.Failed((e as? FsException)?.userMessage ?: LOAD_FAILED)
        } catch (_: OutOfMemoryError) {
            ThumbState.Failed(OUT_OF_MEMORY)
        }
        val cacheable = synchronized(lock) {
            // Released or restarted under the lock: this load is cancelled and must not publish.
            if (slot.released || slot.generation != generation) return
            val current = epochOf(slot.key.scope) == epoch
            if (current) when (outcome) {
                is ThumbState.Ready -> memory.put(slot.key, outcome.bitmap)
                is ThumbState.Icon -> remembered[slot.key] = Outcome(outcome, refreshable = notYet)
                is ThumbState.Failed -> remembered[slot.key] = Outcome(outcome, refreshable = true)
                ThumbState.Loading -> Unit
            }
            slot.job = null
            slot.state.value = outcome
            updateCounts()
            current && !fromDisk && outcome is ThumbState.Ready && persistable(slot.key)
        }
        // Fast scrolling makes thumbnails faster than they can be written. The rest are made again when needed.
        if (cacheable && disk != null && pendingWrites.tryAcquire()) try {
            withContext(NonCancellable) {
                val bitmap = (outcome as ThumbState.Ready).bitmap
                diskLimiter.withPermit { disk.put(slot.key, bitmap) { synchronized(lock) { epochOf(slot.key.scope) == epoch } } }
            }
        } finally {
            pendingWrites.release()
        }
    }

    private fun epochOf(scope: String): Pair<Long, Long> = clearEpoch to (scopeEpochs[scope] ?: 0)

    private fun release(slot: Slot) {
        synchronized(lock) {
            if (--slot.refs > 0) return
            slot.released = true
            slot.job?.cancel()
            slot.job = null
            slots.remove(slot.key)
            updateCounts()
        }
    }

    /** Caller holds [lock]. */
    private fun updateCounts() {
        loadingCount.value = slots.values.count { it.state.value == ThumbState.Loading }
        failedCount.value = slots.values.count { it.state.value is ThumbState.Failed }
    }

    private inner class SlotRequest(private val slot: Slot) : ThumbRequest {
        private val done = AtomicBoolean()
        override val state: StateFlow<ThumbState> = slot.state.asStateFlow()
        override fun release() { if (done.compareAndSet(false, true)) release(slot) }
    }

    companion object {
        const val DISK_PARALLELISM = 2
        /** Thumbnails being written to disk or waiting for it, at most. */
        const val MAX_PENDING_WRITES = 32
        /** Session memory of failed and "no preview" keys. */
        const val REMEMBERED_OUTCOMES = 3 * 4096

        const val LOAD_FAILED = "Preview failed"
        const val TIMED_OUT = "Preview timed out"
        const val OUT_OF_MEMORY = "Not enough memory for a preview"

        /**
         * Whether a thumbnail may outlive the session on disk. Without a modification time or a
         * version, a file replaced in place (same or unknown size) would keep its old thumbnail
         * across restarts, so such keys stay in memory only.
         */
        fun persistable(key: ThumbKey): Boolean = key.modified != null || key.version != null
    }
}
