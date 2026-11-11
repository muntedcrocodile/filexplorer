package dev.muntedcrocodile.filexplorer.ui

/** UI-frame delivery is deliberately conflated. At most one scheduled callback and one latest
 * snapshot are retained while the native UI is busy; this is not a listing batch channel. */
internal class LatestDelivery<T : Any>(private val schedule: (() -> Unit) -> Unit, private val deliver: (T) -> Unit) {
    private val lock = Any()
    private var latest: T? = null
    private var queued = false
    private var closed = false
    fun offer(value: T) {
        val post = synchronized(lock) {
            if (closed) return
            latest = value
            if (queued) false else { queued = true; true }
        }
        if (post) schedule(::drain)
    }
    private fun drain() {
        val value = synchronized(lock) {
            queued = false
            if (closed) return
            latest.also { latest = null }
        }
        value?.let(deliver)
    }
    fun close() { synchronized(lock) { closed = true; latest = null } }
}
