// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.fs.Capabilities
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.FileSystem
import dev.muntedcrocodile.filexplorer.fs.FsError
import dev.muntedcrocodile.filexplorer.fs.FsException
import dev.muntedcrocodile.filexplorer.fs.Listing
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.fs.joinPath
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** A node of the browsable member tree. Directories without their own entry are derived ([member] null). */
internal class Node(val path: String, var member: RawMember?, var isDir: Boolean) {
    val children = LinkedHashMap<String, Node>()
}

/** Parsed member tree of one archive. */
internal class ArchiveIndex(
    val format: ArchiveFormat,
    val nodes: Map<String, Node>,
    /** Members whose names are unsafe (absolute or "..") with the reason; never shown or extracted. */
    val unsafe: List<Pair<String, String>>,
    val truncated: Boolean,
    val anyEncrypted: Boolean,
    val headersEncrypted: Boolean,
    val members: List<RawMember>,
    val totalSize: Long,
    val containerModified: Long?,
    /** About how much memory this index takes. */
    val weight: Long = 0,
) {
    val root: Node get() = nodes.getValue("")
    val memberCount: Int get() = members.size

    companion object {
        fun build(format: ArchiveFormat, list: MemberList, headersEncrypted: Boolean, containerModified: Long?,
                  budget: ArchiveBudget): ArchiveIndex {
            val names = ArchiveNames(budget)
            val nodes = HashMap<String, Node>()
            nodes[""] = Node("", null, true)
            val unsafe = ArrayList<Pair<String, String>>()
            fun dir(path: String): Node {
                nodes[path]?.let { if (!it.isDir) { it.isDir = true; it.member = null }; return it }
                budget.node(path, directory = true)
                val parent = dir(ArchivePaths.parentOf(path) ?: "")
                return Node(path, null, true).also { nodes[path] = it; parent.children[ArchivePaths.nameOf(path)] = it }
            }
            var total = 0L
            for (m in list.members) {
                budget.path(m.rawName)
                when (val p = ArchivePaths.normalize(m.rawName)) {
                    is MemberPath.Unsafe -> { budget.metadata(64); unsafe.add(m.rawName to p.reason) }
                    MemberPath.Root -> Unit
                    is MemberPath.Safe -> {
                        names.check(p.path, m.encodedName)
                        if (m.type == EntryType.DIRECTORY) {
                            dir(p.path).member = m
                        } else {
                            val parent = dir(ArchivePaths.parentOf(p.path) ?: "")
                            val existing = nodes[p.path]
                            if (existing != null && existing.isDir && existing.children.isNotEmpty()) continue // keep the directory
                            if (existing == null) budget.node(p.path, directory = false)
                            val node = existing ?: Node(p.path, m, false).also { parent.children[ArchivePaths.nameOf(p.path)] = it; nodes[p.path] = it }
                            node.isDir = false
                            node.member = m // a later member with the same name wins, as when extracting
                        }
                        if (m.type == EntryType.FILE && !m.hardLink) total += m.size ?: 0
                    }
                }
            }
            return ArchiveIndex(
                format, nodes, unsafe, list.truncated, list.members.any { it.encrypted } || headersEncrypted,
                headersEncrypted, list.members, total, containerModified, budget.metadata,
            )
        }
    }
}

/** Summary used by dialogs. */
data class ArchiveInfo(
    val format: ArchiveFormat,
    val memberCount: Int,
    /** Sum of the sizes the archive declares for its files. */
    val totalSize: Long,
    val encrypted: Boolean,
    val unsafeMembers: Int,
)

/**
 * Read-only browsing of archive members as [Location.Archive] locations. Local containers are read
 * in place; others must first be copied by [ArchiveStaging] with the user's agreement.
 */
object ArchiveFileSystem : FileSystem {
    const val READ_ONLY = "Archives are read-only; extract or create a new archive"

    /** Members indexed for browsing; larger archives are listed partially. */
    var browseLimit = 500_000

    // Indexes are keyed by the generation bound to the pinned source.
    private data class Key(val container: Location, val generation: ArchiveStaging.Generation)
    private const val CACHE_SIZE = 2
    private val cache = object : LinkedHashMap<Key, ArchiveIndex>(16, 0.75f, true) {
        // Two large indexes together may not take more than one is allowed to. The newest always stays.
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, ArchiveIndex>) =
            size > CACHE_SIZE || (size > 1 && values.sumOf { it.weight } > ArchiveBudget.INDEX_BYTES)
    }

    override fun handles(location: Location) = location is Location.Archive

    private fun arc(location: Location) = location as Location.Archive

    internal class Opened(val source: ArchiveStaging.Resolved, val index: ArchiveIndex) : java.io.Closeable by source {
        val identity get() = source.identity
        val generation get() = source.generation
        fun reader(container: Location, password: CharArray?, budget: ArchiveBudget = ArchiveBudget()): ArchiveReader =
            ArchiveReader.open(source.file, index.format, container, password, budget.apply { beforeOpen = source.check })
    }

    /** Resolves the container to a readable file and its (cached) index. */
    internal fun open(container: Location): Opened =
        ArchivePasswords.get(container).usePassword { open(container, it) }

    internal fun open(container: Location, password: CharArray?, budget: ArchiveBudget? = null): Opened {
        val resolved = ArchiveStaging.resolve(container)
        try {
            return index(container, password, budget, resolved)
        } catch (failure: Throwable) {
            resolved.close()
            throw failure
        }
    }

    /** The caller owns the source lease, including across password retries. */
    internal fun index(
        container: Location, password: CharArray?, budget: ArchiveBudget?, resolved: ArchiveStaging.Resolved,
    ): Opened {
        resolved.check()
        val key = Key(container, resolved.generation)
        if (budget == null) synchronized(cache) { cache[key] }?.let { return Opened(resolved, it) }
        val meter = (budget ?: ArchiveBudget()).apply { beforeOpen = resolved.check }
        val format = meter.decode { ArchiveFormat.detect(resolved.file, container.name, meter) }
        var headersEncrypted = false
        val list = members(resolved, format, container, password, meter, budget?.maxEntries ?: browseLimit)
        if (budget == null && format == ArchiveFormat.SEVEN_Z && password != null) {
            // Distinguish "listing needed the password" from "only contents are encrypted".
            // Only browsing needs this distinction. Extraction retries share a decoder budget.
            headersEncrypted = runCatching { ArchiveReader.open(resolved.file, format, container, null, ArchiveBudget().apply { beforeOpen = resolved.check }).close() }.isFailure
        }
        // The listing must come from the bound generation before it is cached or used.
        resolved.check()
        val index = ArchiveIndex.build(format, list, headersEncrypted, resolved.identity.modified, meter)
        synchronized(cache) {
            cache.keys.removeAll { it.container == container }
            if (!index.anyEncrypted && password == null) cache[key] = index
        }
        return Opened(resolved, index)
    }

    /** Apart, so that nothing keeps the reader's tables while the index is built. */
    private fun members(
        resolved: ArchiveStaging.Resolved, format: ArchiveFormat, container: Location, password: CharArray?,
        budget: ArchiveBudget, limit: Int,
    ): MemberList = ArchiveReader.open(resolved.file, format, container, password, budget).use { it.members(limit) }

    /** Drops cached indexes of [container] (e.g. after a new password or a fresh copy). */
    fun invalidate(container: Location) { synchronized(cache) { cache.keys.removeAll { it.container == container } } }

    /** Format, size and encryption summary of the archive [location] belongs to. Blocking. */
    fun info(location: Location): ArchiveInfo {
        val idx = open(containerOf(location)).use { it.index }
        return ArchiveInfo(idx.format, idx.memberCount, idx.totalSize, idx.anyEncrypted, idx.unsafe.size)
    }

    /**
     * Checks [password] against the archive [location] belongs to: it must open the listing (7z with
     * encrypted names) and decrypt the first encrypted file. Returns false when it is wrong. Blocking.
     */
    fun checkPassword(location: Location, password: CharArray): Boolean {
        val container = containerOf(location)
        val opened = try {
            open(container, password)
        } catch (e: FsException) {
            if (ArchiveErrors.passwordNeeded(e) != null) return false
            throw e
        }
        opened.use {
            val idx = opened.index
            val sample = idx.nodes.values.asSequence().mapNotNull { it.member }
                .filter { it.encrypted && it.type == EntryType.FILE && !it.hardLink }
                .minByOrNull { it.size ?: Long.MAX_VALUE } ?: return true
            return try {
                opened.reader(container, password).use { r ->
                    r.open(sample).use { input ->
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        // Read the whole (smallest) member so ZipCrypto/AES/7z integrity checks run.
                        while (total < (16L shl 20)) { val n = input.read(buf); if (n < 0) break; total += n }
                    }
                }
                true
            } catch (e: FsException) {
                if (ArchiveErrors.passwordNeeded(e) != null) false else throw e
            }
        }
    }

    private fun containerOf(location: Location) = if (location is Location.Archive) location.container else location

    private fun node(location: Location): Pair<ArchiveIndex, Node> {
        val a = arc(location)
        val index = open(a.container).use { it.index }
        val node = index.nodes[a.path] ?: throw FsException(FsError.NOT_FOUND, "Not found in archive: ${a.path}")
        return index to node
    }

    override fun list(dir: Location): Listing {
        val a = arc(dir)
        val (idx, node) = node(dir)
        if (!node.isDir) throw FsException(FsError.NOT_DIRECTORY, "Not a directory: ${a.path}")
        val entries = node.children.values.map { entryOf(a.container, it, idx) }
        val notes = buildList {
            if (a.path.isEmpty() && idx.unsafe.isNotEmpty()) add("${idx.unsafe.size} member(s) with unsafe names (absolute or \"..\") are hidden and are never extracted")
            if (idx.truncated) add("Only the first ${idx.memberCount} members are listed")
        }
        return Listing(entries, totalBlocks = null, complete = !idx.truncated, note = notes.joinToString("; ").ifEmpty { null })
    }

    override fun stat(location: Location): Entry {
        val a = arc(location)
        val (index, node) = node(location)
        return entryOf(a.container, node, index)
    }

    /** The member whose bytes openInput would return, including safe in-archive links. */
    internal fun resolvedEntry(location: Location.Archive): Entry {
        val (index, start) = node(location)
        val target = resolveLink(start, index, location.container)
            ?: throw FsException(FsError.NOT_FOUND, "The archive link is unsafe, cyclic or missing")
        return entryOf(location.container, target, index)
    }

    private fun entryOf(container: Location, node: Node, idx: ArchiveIndex): Entry {
        val loc = Location.Archive(container, node.path)
        val name = if (node.path.isEmpty()) container.name else ArchivePaths.nameOf(node.path)
        val m = node.member
        if (node.isDir) {
            return Entry(
                location = loc, name = name, type = EntryType.DIRECTORY,
                modified = if (node.path.isEmpty()) idx.containerModified else m?.modified,
                mode = m?.mode, uid = m?.uid, gid = m?.gid, owner = m?.owner, group = m?.group,
                synthetic = if (m == null && node.path.isNotEmpty()) setOf("derived") else emptySet(),
            )
        }
        m!!
        var size = m.size
        var targetType: EntryType? = null
        val synthetic = HashSet<String>()
        if (m.encrypted) synthetic.add("encrypted")
        if (m.hardLink) {
            synthetic.add("hardlink")
            val target = m.linkTarget?.let { ArchivePaths.safeOrNull(it) }?.let { idx.nodes[it] }
            size = target?.member?.size
        } else if (m.type == EntryType.SYMLINK && m.linkTarget != null) {
            targetType = resolveLink(node, idx)?.let { if (it.isDir) EntryType.DIRECTORY else it.member?.type }
        }
        return Entry(
            location = loc, name = name, type = m.type, size = size, modified = m.modified, mode = m.mode,
            uid = m.uid, gid = m.gid, owner = m.owner, group = m.group, linkTarget = m.linkTarget,
            targetType = targetType, synthetic = synthetic,
        )
    }

    /** Follows symbolic and hard links inside the archive; null when a link leaves it, loops or dangles. */
    private fun resolveLink(start: Node, idx: ArchiveIndex, container: Location? = null): Node? {
        var node = start
        repeat(16) {
            val m = node.member ?: return node
            if (container != null && m.encrypted && m.linkTarget == null && (m.hardLink || m.type == EntryType.SYMLINK)) {
                throw ArchiveErrors.needPassword(container, false)
            }
            val next = when {
                node.isDir -> return node
                m.hardLink -> m.linkTarget?.let { ArchivePaths.safeOrNull(it) }
                m.type == EntryType.SYMLINK -> m.linkTarget?.let { ArchivePaths.resolveInside(node.path, it) }
                else -> return node
            } ?: return null
            node = idx.nodes[next] ?: return null
        }
        return null
    }

    override fun parent(location: Location): Location? {
        val a = arc(location)
        if (a.path.isEmpty()) return null
        return Location.Archive(a.container, ArchivePaths.parentOf(a.path) ?: "")
    }

    override fun child(dir: Location, name: String): Location {
        val a = arc(dir)
        return Location.Archive(a.container, joinPath(a.path, name))
    }

    override fun capabilities(location: Location) = Capabilities(note = READ_ONLY)

    override fun openInput(location: Location, offset: Long): InputStream {
        val a = arc(location)
        val opened = open(a.container)
        return try {
            openMember(a, offset, opened)
        } catch (failure: Throwable) {
            opened.close()
            throw failure
        }
    }

    private fun openMember(a: Location.Archive, offset: Long, opened: Opened): InputStream {
        val start = opened.index.nodes[a.path] ?: throw FsException(FsError.NOT_FOUND, "Not found in archive: " + a.path)
        if (start.isDir) throw FsException(FsError.IS_DIRECTORY, "Is a directory: ${a.path}")
        val node = resolveLink(start, opened.index, a.container)
            ?: throw FsException(FsError.NOT_FOUND, "The link ${start.path} points outside the archive or to a missing member")
        if (node.isDir) throw FsException(FsError.IS_DIRECTORY, "Is a directory: ${node.path}")
        val m = node.member!!
        if (m.type != EntryType.FILE) throw FsException(FsError.UNSUPPORTED, "${node.path} is a special file and has no content")
        val password = ArchivePasswords.get(a.container)
        val reader = try {
            opened.reader(a.container, password)
        } catch (e: Throwable) {
            password?.fill('\u0000')
            throw e
        }
        fun release() {
            try { reader.close() } finally { opened.close(); password?.fill('\u0000') }
        }
        try {
            val stream = GuardedStream(reader.open(m), { it }) {
                try {
                    reader.close()
                    opened.source.check()
                } finally { opened.close(); password?.fill('\u0000') }
            }
            opened.source.check()
            var left = offset
            while (left > 0) {
                val n = stream.skip(left)
                if (n <= 0) { stream.close(); throw FsException(FsError.IO, "Cannot seek to $offset in ${node.path}") }
                left -= n
            }
            return stream
        } catch (e: Throwable) {
            release()
            throw e
        }
    }

    /** Retry a viewer/share operation after ArchiveErrors.passwordNeeded. Takes ownership of
     * the supplied array. Release the tab via ArchivePasswords.closeTab.
     */
    suspend fun <T> retryWithPassword(
        request: PasswordNeeded, password: CharArray, tabId: String, retry: suspend () -> T,
    ): T {
        password.usePassword { ArchivePasswords.set(request.container, it!!, tabId) }
        return ArchivePasswords.withTab(tabId, retry)
    }

    private fun readOnly(): Nothing = throw FsException(FsError.UNSUPPORTED, READ_ONLY)
    override fun openOutput(location: Location): OutputStream = readOnly()
    override fun openAppend(location: Location): OutputStream = readOnly()
    override fun createDirectory(dir: Location, name: String): Location = readOnly()
    override fun createFile(dir: Location, name: String): Location = readOnly()
    override fun delete(location: Location) = readOnly()
    override fun rename(location: Location, newName: String): Location = readOnly()
    override fun setMode(location: Location, mode: Int) = readOnly()
    override fun setOwner(location: Location, uid: Int?, gid: Int?) = readOnly()
    override fun createSymlink(dir: Location, name: String, target: String): Location = readOnly()
    override fun createHardLink(dir: Location, name: String, existing: Location): Location = readOnly()
    override fun replaceContents(location: Location, write: (OutputStream) -> Unit): Boolean = readOnly()

    /** Archive members never have a path a shell or another app could use. */
    override fun localPath(location: Location): String? = null
}
