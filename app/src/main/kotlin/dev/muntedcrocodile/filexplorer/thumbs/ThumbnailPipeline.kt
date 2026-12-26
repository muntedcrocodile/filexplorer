// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import android.graphics.Bitmap
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Optional marker for sources that bound their own loads (the remote fetch limiter). The core
 * then calls [ThumbnailSource.load] directly instead of queueing it behind the local limiter.
 */
interface SelfLimitingThumbnailSource : ThumbnailSource

/** Optional hook for sources that hold loads back after a failure (an unreachable host). */
interface RefreshableThumbnailSource : ThumbnailSource {
    /** The user pressed Refresh: failed loads are about to be retried. Must not block. */
    fun onRefresh()
}

/**
 * Thrown by [ThumbnailSource.load] when nothing could be attempted for now (no usable session
 * without asking the user). Shown as [ThumbState.Icon], not a failure, but asked again on Refresh.
 */
class NoThumbnailYet : Exception("No preview for now")

/** A live request for one entry at one size. Release it when the tile or row leaves composition. */
interface ThumbRequest {
    val state: StateFlow<ThumbState>

    /** Idempotent. The shared load is cancelled when its last requester releases. */
    fun release()
}

/**
 * The thumbnail core: resolves an entry to a source and key, serves memory and disk cache hits,
 * shares one load per key among concurrent requesters (reference counted, cancelled when the last
 * one releases), schedules source loads newest-first on a bounded limiter, and remembers failures
 * for the session until [retryFailed].
 *
 * A cancelled load never populates a cache and never becomes [ThumbState.Failed].
 */
class ThumbnailPipeline(
    private val memory: MemoryThumbCache,
    private val disk: DiskThumbCache?,
    /** Runs loads; its dispatcher should allow blocking I/O. */
    private val scope: CoroutineScope,
    loadParallelism: Int = LOAD_PARALLELISM,
    diskParallelism: Int = DISK_PARALLELISM,
) {
    private val sources = CopyOnWriteArrayList<ThumbnailSource>()
    private val loadLimiter = LifoLimiter(loadParallelism)
    private val diskLimiter = LifoLimiter(diskParallelism)
    /** Each waiting write keeps its bitmap in memory, outside the memory cache's limit. */
    private val pendingWrites = Semaphore(MAX_PENDING_WRITES)

    private val lock = Any()
    private val slots = HashMap<ThumbKey, Slot>()
    private val failedKeys = boundedMap<String>(REMEMBERED_OUTCOMES)
    private val iconKeys = boundedMap<String>(REMEMBERED_OUTCOMES)
    /** Icons from [NoThumbnailYet]: kept like [iconKeys] so scrolling never re-asks, but Refresh does. */
    private val notYetKeys = boundedMap<String>(REMEMBERED_OUTCOMES)
    private var clearEpoch = 0L
    private val scopeEpochs = HashMap<String, Long>()

    private val loadingCount = MutableStateFlow(0)
    private val failedCount = MutableStateFlow(0)

    /** Currently requested keys whose load is queued or running. */
    val loading: StateFlow<Int> = loadingCount.asStateFlow()

    /** Currently requested keys that failed (shown with "!" until Refresh). */
    val failed: StateFlow<Int> = failedCount.asStateFlow()

    /** Adds a source after those already registered; the first source whose plan is not NotMine wins. */
    fun register(source: ThumbnailSource) { sources.add(source) }

    fun request(entry: Entry, px: Int): ThumbRequest {
        require(px > 0) { "px must be positive" }
        val resolved = resolve(entry, px)
        if (resolved !is Resolved.Load) return FixedRequest((resolved as Resolved.Fixed).state)
        synchronized(lock) {
            val slot = slots.getOrPut(resolved.key) { newSlot(resolved.key, entry, resolved.source) }
            slot.refs++
            updateCounts()
            return SlotRequest(slot)
        }
    }

    /**
     * What a request would show right now without starting anything: the fixed icon, a cached or
     * remembered outcome, or null when a load would be needed. No I/O.
     */
    fun peek(entry: Entry, px: Int): ThumbState? = when (val resolved = resolve(entry, px)) {
        is Resolved.Fixed -> resolved.state
        is Resolved.Load -> synchronized(lock) {
            slots[resolved.key]?.state?.value ?: remembered(resolved.key) ?: memory.peek(resolved.key)?.let { ThumbState.Ready(it) }
        }
    }

    /** The cache key a request for [entry] at [px] uses, or null when no source would load it. */
    fun keyOf(entry: Entry, px: Int): ThumbKey? = (resolve(entry, px) as? Resolved.Load)?.key

    /** Forgets session failures and [NoThumbnailYet] icons, and reloads those still on screen (Refresh). */
    fun retryFailed() {
        sources.forEach { (it as? RefreshableThumbnailSource)?.onRefresh() }
        synchronized(lock) {
            val again = slots.values.filter { it.state.value is ThumbState.Failed || it.key in notYetKeys }
            failedKeys.clear()
            notYetKeys.clear()
            again.forEach(::startLoad)
            updateCounts()
        }
    }

    /** Wipes memory, disk and remembered outcomes; requested keys reload. Blocking disk I/O. */
    fun clearAll() {
        synchronized(lock) {
            clearEpoch++
            memory.clear()
            failedKeys.clear()
            iconKeys.clear()
            notYetKeys.clear()
        }
        disk?.clearAll()
        synchronized(lock) {
            // A load that read a pre-wipe disk file while the wipe ran must not stay cached.
            clearEpoch++
            memory.clear()
            slots.values.forEach(::startLoad)
            updateCounts()
        }
    }

    /** Wipes one scope (a remote connection id, or [ThumbKey.SCOPE_LOCAL]/[ThumbKey.SCOPE_DOCUMENT]). Blocking disk I/O. */
    fun clearScope(scope: String) {
        synchronized(lock) {
            scopeEpochs[scope] = (scopeEpochs[scope] ?: 0) + 1
            memory.removeScope(scope)
            failedKeys.keys.removeAll { it.scope == scope }
            iconKeys.keys.removeAll { it.scope == scope }
            notYetKeys.keys.removeAll { it.scope == scope }
        }
        disk?.clearScope(scope)
        synchronized(lock) {
            // A load that read a pre-wipe disk file while the wipe ran must not stay cached.
            scopeEpochs[scope] = (scopeEpochs[scope] ?: 0) + 1
            memory.removeScope(scope)
            slots.values.filter { it.key.scope == scope }.forEach(::startLoad)
            updateCounts()
        }
    }

    /** Disk bytes used by thumbnails. Blocking disk I/O. */
    fun usedBytes(): Long = disk?.usedBytes() ?: 0

    private sealed interface Resolved {
        data class Fixed(val state: ThumbState) : Resolved
        data class Load(val key: ThumbKey, val source: ThumbnailSource) : Resolved
    }

    private fun resolve(entry: Entry, px: Int): Resolved {
        nonRegularReason(entry.type)?.let { return Resolved.Fixed(ThumbState.Icon(it)) }
        for (source in sources) {
            when (val plan = source.plan(entry)) {
                SourcePlan.NotMine -> continue
                is SourcePlan.Skip -> return Resolved.Fixed(ThumbState.Icon(plan.reason))
                SourcePlan.Try -> return Resolved.Load(keyFor(source, entry, px), source)
            }
        }
        return Resolved.Fixed(ThumbState.Icon(NO_PREVIEW))
    }

    private inner class Slot(val key: ThumbKey, val entry: Entry, val source: ThumbnailSource) {
        var refs = 0
        var released = false
        /** Bumped on every (re)start so a superseded load cannot publish. */
        var generation = 0
        var job: Job? = null
        val state = MutableStateFlow<ThumbState>(ThumbState.Loading)
    }

    private fun newSlot(key: ThumbKey, entry: Entry, source: ThumbnailSource): Slot {
        val slot = Slot(key, entry, source)
        val known = remembered(key) ?: memory.get(key)?.let { ThumbState.Ready(it) }
        if (known != null) slot.state.value = known else startLoad(slot)
        return slot
    }

    private fun remembered(key: ThumbKey): ThumbState? =
        failedKeys[key]?.let { ThumbState.Failed(it) } ?: (iconKeys[key] ?: notYetKeys[key])?.let { ThumbState.Icon(it) }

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
                val bitmap = if (slot.source is SelfLimitingThumbnailSource) slot.source.load(slot.entry, slot.key.px)
                else loadLimiter.withPermit { slot.source.load(slot.entry, slot.key.px) }
                if (bitmap == null) ThumbState.Icon(NO_PREVIEW) else ThumbState.Ready(bitmap)
            }
        } catch (e: CancellationException) {
            // Our own cancellation propagates; a source's internal timeout is a failure.
            currentCoroutineContext().ensureActive()
            ThumbState.Failed(TIMED_OUT)
        } catch (_: NoThumbnailYet) {
            notYet = true
            ThumbState.Icon(NO_PREVIEW)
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
                is ThumbState.Icon -> (if (notYet) notYetKeys else iconKeys)[slot.key] = outcome.reason
                is ThumbState.Failed -> failedKeys[slot.key] = outcome.reason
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

    private class FixedRequest(value: ThumbState) : ThumbRequest {
        override val state: StateFlow<ThumbState> = MutableStateFlow(value).asStateFlow()
        override fun release() = Unit
    }

    companion object {
        /** Local and document-provider loads at once. */
        const val LOAD_PARALLELISM = 3
        const val DISK_PARALLELISM = 2
        /** Thumbnails being written to disk or waiting for it, at most. */
        const val MAX_PENDING_WRITES = 32
        /** Session memory of failed and "no preview" keys. */
        const val REMEMBERED_OUTCOMES = 4096

        const val NO_PREVIEW = "No preview"
        const val FOLDER = "Folder"
        const val LINK = "Link"
        const val SPECIAL_FILE = "Special file"
        const val LOAD_FAILED = "Preview failed"
        const val TIMED_OUT = "Preview timed out"
        const val OUT_OF_MEMORY = "Not enough memory for a preview"

        /** Why a non-regular entry never asks a source; null for regular files. */
        fun nonRegularReason(type: EntryType): String? = when (type) {
            EntryType.FILE -> null
            EntryType.DIRECTORY -> FOLDER
            EntryType.SYMLINK -> LINK
            EntryType.FIFO, EntryType.SOCKET, EntryType.CHAR_DEVICE, EntryType.BLOCK_DEVICE, EntryType.OTHER -> SPECIAL_FILE
        }

        /**
         * Whether a thumbnail may outlive the session on disk. Without a modification time or a
         * version, a file replaced in place (same or unknown size) would keep its old thumbnail
         * across restarts, so such keys stay in memory only.
         */
        fun persistable(key: ThumbKey): Boolean = key.modified != null || key.version != null

        /** The source's scope and identity (and version, when it supplies one) plus the entry's size, mtime and [px]. */
        fun keyFor(source: ThumbnailSource, entry: Entry, px: Int): ThumbKey =
            source.keyOf(entry, px).copy(size = entry.size, modified = entry.modified, px = px)

        private fun <V> boundedMap(max: Int) = object : LinkedHashMap<ThumbKey, V>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ThumbKey, V>?) = size > max
        }
    }
}
