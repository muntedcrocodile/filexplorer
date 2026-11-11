package dev.muntedcrocodile.filexplorer.core

/** Stable backend-issued DIRECTORY object identity. A directory's mutable revision/mtime is
 * deliberately absent: creating children changes it. Never derive this from size/time or ETag. */
data class DirectoryIdentity(val location: Location, val objectToken: String) {
    init { require(objectToken.isNotBlank()) }
}
/** Chosen output root, then an ordered DIRECT-child chain to the actual parent. No global-root
 * inference, path normalization or display parsing. Backend IO must validate direct ancestry and
 * pin the required objects through mutation. Callers/queues must own a copy of descendants. */
data class DirectoryBinding(val anchor: DirectoryIdentity, val descendants: List<DirectoryIdentity> = emptyList()) {
    val parent: DirectoryIdentity get() = descendants.lastOrNull() ?: anchor
    init {
        require(descendants.size <= 256)
        val chain = listOf(anchor) + descendants
        require(chain.map { it.location }.distinct().size == chain.size)
        require(chain.map { it.objectToken }.distinct().size == chain.size)
        require(chain.all { sameContext(anchor.location, it.location) })
    }
    private fun sameContext(a: Location, b: Location): Boolean = when {
        a is Location.Local && b is Location.Local -> true
        a is Location.Remote && b is Location.Remote -> a.endpoint == b.endpoint
        a is Location.Document && b is Location.Document -> a.grantUri == b.grantUri
        a is Location.Archive && b is Location.Archive -> a.container == b.container
        else -> false
    }
}
