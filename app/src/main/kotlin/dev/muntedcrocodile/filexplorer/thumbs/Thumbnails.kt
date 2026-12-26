// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import android.content.Context
import dev.muntedcrocodile.filexplorer.fs.Entry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Process-wide thumbnail pipeline used by grid tiles and list rows. Call [init] at app start and
 * [register] each source in priority order. Thumbnails live only in app-private cache storage
 * (`cacheDir/thumbs`); nothing is logged with names or paths.
 */
object Thumbnails {
    /** Directory under `cacheDir` that holds the disk cache. */
    const val DIR = "thumbs"

    @Volatile private var pipeline: ThumbnailPipeline? = null
    private val pending = CopyOnWriteArrayList<ThumbnailSource>()
    private val idle = MutableStateFlow(0).asStateFlow()

    /** Idempotent. Sizes the memory cache from the heap and opens the disk cache. */
    @Synchronized fun init(context: Context) {
        if (pipeline != null) return
        val root = File(context.applicationContext.cacheDir, DIR)
        val codec = AndroidThumbCodec
        val created = ThumbnailPipeline(
            memory = MemoryThumbCache(MemoryThumbCache.budget(Runtime.getRuntime().maxMemory()), codec::byteCount),
            disk = DiskThumbCache(root, DiskThumbCache.CAP_BYTES, codec),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        )
        pending.forEach(created::register)
        pending.clear()
        pipeline = created
    }

    /** Adds [source] after earlier ones; the first source whose plan is not NotMine wins. */
    @Synchronized fun register(source: ThumbnailSource) {
        pipeline?.register(source) ?: pending.add(source)
    }

    /** Requests a thumbnail for [entry] at [px]; release the request when it leaves the screen. */
    fun request(entry: Entry, px: Int): ThumbRequest = pipeline?.request(entry, px) ?: Unavailable

    /** Current state without starting a load (null when a load would be needed). No I/O. */
    fun peek(entry: Entry, px: Int): ThumbState? {
        val current = pipeline ?: return ThumbState.Icon(ThumbnailPipeline.NO_PREVIEW)
        return current.peek(entry, px)
    }

    /** Requested keys still loading (status line). */
    val loading: StateFlow<Int> get() = pipeline?.loading ?: idle

    /** Requested keys that failed (status line). */
    val failed: StateFlow<Int> get() = pipeline?.failed ?: idle

    /** Refresh: forget session failures and reload failed thumbnails on screen. */
    fun retryFailed() { pipeline?.retryFailed() }

    /** Clear cache in Settings: memory, disk and remembered failures. Blocking disk I/O. */
    fun clearAll() { pipeline?.clearAll() }

    /** Wipes one connection's thumbnails (identity change or delete). Blocking disk I/O. */
    fun clearScope(scope: String) { pipeline?.clearScope(scope) }

    /** Disk bytes used by thumbnails, for the View screen's Clear cache line. Blocking disk I/O. */
    fun usedBytes(): Long = pipeline?.usedBytes() ?: 0

    private object Unavailable : ThumbRequest {
        override val state: StateFlow<ThumbState> = MutableStateFlow<ThumbState>(ThumbState.Icon(ThumbnailPipeline.NO_PREVIEW)).asStateFlow()
        override fun release() = Unit
    }
}
