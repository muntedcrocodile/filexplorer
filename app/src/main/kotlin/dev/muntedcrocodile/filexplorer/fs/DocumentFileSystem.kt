// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.ErrnoException
import android.system.Os
import android.webkit.MimeTypeMap
import dev.muntedcrocodile.filexplorer.jobs.SignOfLife
import dev.muntedcrocodile.filexplorer.ops.externalPath
import dev.muntedcrocodile.filexplorer.remote.RemoteCancellation
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/** The provider's side of one folder listing. Android's own classes do nothing in host tests. */
internal interface ChildQuery {
    fun open(columns: Array<String>): Cursor?
    /** Asks the provider to stop. It may ignore this. Called from the cancelling thread. */
    fun stop()
}

private class ResolverChildQuery(
    private val resolver: ContentResolver, dir: Location.Document, stoppable: Boolean,
) : ChildQuery {
    private val uri = DocumentsContract.buildChildDocumentsUriUsingTree(dir.tree(), dir.documentId)
    private val signal = if (stoppable) CancellationSignal() else null

    override fun open(columns: Array<String>): Cursor? = resolver.query(uri, columns, null, null, null, signal)
    override fun stop() { signal?.cancel() }
}

/** The [limit] most recently used entries. Safe to share between threads. */
internal fun <K, V> recentlyUsed(limit: Int): MutableMap<K, V> =
    Collections.synchronizedMap(object : LinkedHashMap<K, V>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>) = size > limit
    })

/**
 * Storage Access Framework trees the user granted. Locations stay exact document URIs;
 * parents come from the provider (or from listings we performed), never from guessing paths.
 */
class DocumentFileSystem internal constructor(
    private val resolver: ContentResolver,
    /** The flag says whether [ChildQuery.stop] may be called. */
    private val childQuery: (Location.Document, Boolean) -> ChildQuery,
) : FileSystem {
    constructor(resolver: ContentResolver) :
        this(resolver, { dir, stoppable -> ResolverChildQuery(resolver, dir, stoppable) })

    override fun handles(location: Location) = location is Location.Document

    /**
     * child document id -> parent document id, learned from listings, keyed per tree.
     * Never trimmed. Without an entry [parent] asks the provider, which may not know, or may name
     * another parent of a document that has several. The check against copying a folder into itself
     * would then end early, a rename would skip its name check, and a move could take the document out
     * of the wrong folder.
     */
    internal val parents = ConcurrentHashMap<Pair<String, String>, String>()
    /** Only for display, so a forgotten name costs a query or a less readable message. */
    internal val names = recentlyUsed<Pair<String, String>, String>(MAX_NAMES)
    /** Trees whose provider returned a stream that cannot be flushed, such as a pipe. */
    private val unflushed = ConcurrentHashMap.newKeySet<String>()

    private fun doc(location: Location) = location as Location.Document

    internal fun contains(parent: Location.Document, child: Location.Document): Boolean =
        parent.treeUri == child.treeUri && guard(parent) {
            DocumentsContract.isChildDocument(resolver, parent.documentUri(), child.documentUri())
        }

    private val columns = arrayOf(
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
    )

    /**
     * Stops when the caller's [RemoteCancellation] is cancelled. Whatever the provider made of the
     * interruption is then no answer about the folder, so the read ends only as a cancellation.
     * A job that is unwinding after Cancel reads in full, because its cleanup looks for what it left.
     */
    override fun list(dir: Location): Listing {
        val scope = RemoteCancellation.current ?: return listFully(dir)
        if (scope.unwinding) return listFully(dir)
        scope.check()
        val d = doc(dir)
        val query = childQuery(d, true)
        return scope.onCancel(query::stop).use {
            val result = runCatching { read(d, query, scope::check) }
            scope.check()
            result.getOrThrow()
        }
    }

    /**
     * For lookups inside an operation. Stopping one between two changes would leave a stage behind
     * or report a failed item, where the operation otherwise ends at its next checkpoint.
     */
    private fun listFully(dir: Location): Listing {
        val d = doc(dir)
        return read(d, childQuery(d, false)) {}
    }

    private fun read(d: Location.Document, query: ChildQuery, check: () -> Unit): Listing {
        val entries = ArrayList<Entry>()
        val cursor = guard(d) { query.open(columns) } ?: throw FsException(Failure.PROVIDER, label(d))
        return readCursor(d, cursor) {
            var rows = 0
            while (it.moveToNext()) {
                if (rows++ % ROWS_PER_CHECK == 0) check()
                val e = entryFrom(it, d.treeUri) ?: continue
                val key = d.treeUri to (e.location as Location.Document).documentId
                parents[key] = d.documentId
                names[key] = e.name
                entries.add(e)
            }
            val extras = it.extras
            documentListing(entries, unread = entries.size != it.count,
                loading = extras?.getBoolean(DocumentsContract.EXTRA_LOADING) == true,
                failed = extras?.containsKey(DocumentsContract.EXTRA_ERROR) == true,
                error = extras?.getString(DocumentsContract.EXTRA_ERROR),
                info = extras?.getString(DocumentsContract.EXTRA_INFO))
        }
    }

    override fun stat(location: Location): Entry {
        val d = doc(location)
        val cursor = guard(d) { resolver.query(d.documentUri(), columns, null, null, null) }
            ?: throw FsException(Failure.GONE, label(d))
        return readCursor(d, cursor) {
            if (!it.moveToFirst()) throw FsException(Failure.GONE, label(d))
            entryFrom(it, d.treeUri) ?: throw FsException(Failure.PROVIDER, label(d))
        }
    }

    private fun <T> readCursor(d: Location.Document, cursor: Cursor, read: (Cursor) -> T): T = try {
        cursor.use(read)
    } catch (failure: FsException) {
        throw failure
    } catch (cancelled: java.util.concurrent.CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        throw FsException(Failure.PROVIDER, label(d), failure)
    }

    /** A name for messages, without asking the provider again. */
    private fun label(d: Location.Document) = names[d.treeUri to d.documentId] ?: d.name

    fun displayName(location: Location.Document): String =
        names[location.treeUri to location.documentId] ?: runCatching { stat(location).name }.getOrDefault(location.name)
            .also { names[location.treeUri to location.documentId] = it }

    private fun entryFrom(c: Cursor, tree: String): Entry? {
        val id = c.getString(0) ?: return null
        val name = c.getString(1) ?: id
        val mime = c.getString(2) ?: return null // Without a type a folder could be mistaken for a file.
        val flags = if (c.isNull(5)) 0 else c.getInt(5)
        val isDir = mime == Document.MIME_TYPE_DIR
        return Entry(
            location = Location.Document(tree, id), name = name,
            type = if (isDir) EntryType.DIRECTORY else EntryType.FILE,
            size = if (isDir || c.isNull(3)) null else c.getLong(3),
            modified = if (c.isNull(4)) null else c.getLong(4).takeIf { it > 0 },
            mimeType = mime,
            synthetic = buildSet {
                val writeFlag = if (isDir) Document.FLAG_DIR_SUPPORTS_CREATE else Document.FLAG_SUPPORTS_WRITE
                if (flags and writeFlag != 0) add("writable")
                if (flags and Document.FLAG_SUPPORTS_DELETE != 0) add("deletable")
                if (flags and Document.FLAG_SUPPORTS_RENAME != 0) add("renamable")
                if (flags and Document.FLAG_SUPPORTS_MOVE != 0) add("movable")
            },
        )
    }

    override fun parent(location: Location): Location? {
        val d = doc(location)
        val rootId = DocumentsContract.getTreeDocumentId(d.tree())
        if (d.documentId == rootId) return null
        parents[d.treeUri to d.documentId]?.let { return Location.Document(d.treeUri, it) }
        val path = runCatching { DocumentsContract.findDocumentPath(resolver, d.documentUri()) }.getOrNull()
        val ids = path?.path ?: return null
        val i = ids.indexOf(d.documentId)
        if (i <= 0) return null
        val parentId = ids[i - 1]
        parents[d.treeUri to d.documentId] = parentId
        return Location.Document(d.treeUri, parentId)
    }

    override fun child(dir: Location, name: String): Location {
        val d = doc(dir)
        // Provider ids are opaque: find the child by listing instead of constructing an id.
        val listing = listFully(dir)
        if (!listing.complete) throw FsException(FsError.IO, "Incomplete document listing")
        val matches = listing.entries.filter { it.name == name }
        if (matches.size > 1) throw FsException(FsError.EXISTS, "Ambiguous document name: $name")
        val match = matches.singleOrNull()
            ?: throw FsException(FsError.NOT_FOUND, "No entry named \"$name\" in \"${label(d)}\"")
        return match.location
    }

    fun childOrNull(dir: Location, name: String): Location? = try { child(dir, name) } catch (e: FsException) {
        if (e.error == FsError.NOT_FOUND) null else throw e
    }

    override fun capabilities(location: Location): Capabilities {
        val e = runCatching { stat(location) }.getOrNull()
        return documentCapabilities(e, unflushed = doc(location).treeUri in unflushed)
    }

    override fun openInput(location: Location, offset: Long): InputStream {
        val d = doc(location)
        val input = guard(d) { resolver.openInputStream(d.documentUri()) } ?: throw FsException(Failure.PROVIDER, label(d))
        if (offset > 0) {
            var left = offset
            while (left > 0) {
                val n = input.skip(left)
                if (n <= 0) { input.close(); throw FsException(Failure.PROVIDER, label(d)) }
                left -= n
            }
        }
        return input
    }

    override fun openOutput(location: Location): OutputStream = flushing(doc(location), openStage(location))

    /**
     * A stage is written without a flush. Only [publishDocument] can publish it, and that flushes
     * the published copy before it deletes the stage and before the caller deletes a source or draft.
     */
    internal fun openStage(location: Location): OutputStream {
        val d = doc(location)
        return guard(d) { resolver.openOutputStream(d.documentUri(), "wt") } ?: throw FsException(Failure.PROVIDER, label(d))
    }

    override fun writeWithReceipt(location: Location, write: (OutputStream) -> Unit): String? {
        openStage(location).use(write)
        return null
    }

    override fun openAppend(location: Location): OutputStream {
        val d = doc(location)
        return guard(d) { resolver.openOutputStream(d.documentUri(), "wa") }?.let { flushing(d, it) } ?: throw FsException(Failure.PROVIDER, label(d))
    }

    private fun flushing(d: Location.Document, out: OutputStream) = documentOutput(out, fsync = {
        if (out !is FileOutputStream) EINVAL
        else try { Os.fsync(out.fd); 0 } catch (e: ErrnoException) { e.errno }
    }, onUnsupported = { unflushed.add(d.treeUri) })

    override fun createDirectory(dir: Location, name: String) = create(dir, name, Document.MIME_TYPE_DIR)

    override fun createFile(dir: Location, name: String): Location = createFile(dir, name, null)

    internal fun createFile(dir: Location, name: String, onCreated: ((Location.Document) -> Unit)?): Location {
        val ext = name.substringAfterLast('.', "").lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        return create(dir, name, mime, onCreated)
    }

    private fun create(dir: Location, name: String, mime: String, onCreated: ((Location.Document) -> Unit)? = null): Location {
        validateName(name)
        val before = listFully(dir)
        if (!before.complete) throw FsException(FsError.IO, "Incomplete document listing")
        if (before.entries.any { it.name == name }) throw FsException(FsError.EXISTS, "Already exists: $name")
        return createChecked(dir, name, mime, onCreated) { id -> before.entries.any { it.location == id } }
    }

    internal fun createChecked(
        dir: Location, name: String, mime: String,
        onCreated: ((Location.Document) -> Unit)? = null, occupied: (Location) -> Boolean,
    ): Location {
        validateName(name)
        val d = doc(dir)
        ReservedNames.check(d, name)
        val uri = guard(d) { DocumentsContract.createDocument(resolver, d.documentUri(), mime, name) }
            ?: throw FsException(FsError.IO, "Provider refused to create $name")
        val created = Location.Document(d.treeUri, DocumentsContract.getDocumentId(uri))
        if (created == d || occupied(created)) {
            throw FsException(FsError.IO, "Provider returned an existing document")
        }
        onCreated?.invoke(created)
        verifyCreatedDocument(name, created.documentId) { stat(created) }
        parents[d.treeUri to created.documentId] = d.documentId
        return created
    }

    override fun publishNoReplace(staged: Location, newName: String) = publishNoReplace(staged, newName) {}

    override fun publishNoReplace(staged: Location, newName: String, onCreated: (Entry) -> Unit): Location {
        val dir = parent(staged) ?: throw FsException(FsError.INVALID, "Unknown document parent")
        return publishDocument(dir, staged, newName, onCreated = onCreated)
    }

    override fun delete(location: Location) {
        val d = doc(location)
        deleteDocumentChecked(stat(location), children = { listFully(location) }) {
            guard(d) { DocumentsContract.deleteDocument(resolver, d.documentUri()) }
        }
    }

    override fun rename(location: Location, newName: String): Location {
        validateName(newName)
        val d = doc(location)
        d.externalPath()?.parent?.let { ReservedNames.check(joinPath(it, newName)) }
        parent(location)?.let { p -> if (childOrNull(p, newName) != null) throw FsException(FsError.EXISTS, "Already exists: $newName") }
        val uri = guard(d) { DocumentsContract.renameDocument(resolver, d.documentUri(), newName) }
        val renamed = if (uri == null) d else Location.Document(d.treeUri, DocumentsContract.getDocumentId(uri))
        parents[d.treeUri to d.documentId]?.let { parents[renamed.treeUri to renamed.documentId] = it }
        return renamed
    }

    override fun move(location: Location, newParent: Location, newName: String): Location? {
        val d = doc(location)
        if (newParent !is Location.Document || newParent.treeUri != d.treeUri || newName != stat(location).name) return null
        val oldParent = parent(location) as? Location.Document ?: return null
        if (childOrNull(newParent, newName) != null) throw FsException(FsError.EXISTS, "Already exists: $newName")
        val uri = runCatching {
            DocumentsContract.moveDocument(resolver, d.documentUri(), oldParent.documentUri(), newParent.documentUri())
        }.getOrNull() ?: return null
        val moved = Location.Document(d.treeUri, DocumentsContract.getDocumentId(uri))
        parents[moved.treeUri to moved.documentId] = newParent.documentId
        return moved
    }

    private inline fun <T> guard(d: Location.Document, block: () -> T): T = try {
        block()
    } catch (e: java.util.concurrent.CancellationException) {
        throw e
    } catch (e: Exception) {
        when (e) {
            is SecurityException, is FileNotFoundException, is IllegalArgumentException,
            is IllegalStateException, is UnsupportedOperationException ->
                throw FsException(documentFailure(e), label(d), e)
            else -> throw e
        }
    }

    companion object {
        internal const val MAX_NAMES = 20_000
        private const val ROWS_PER_CHECK = 256

        fun rootOf(tree: Uri): Location.Document =
            Location.Document(tree.toString(), DocumentsContract.getTreeDocumentId(tree))
    }
}

/**
 * A provider runs in another process, so only the exception's type and message arrive here.
 * Callers treat NOT_FOUND as proof that a document is gone. A rejected call is not that proof.
 */
internal fun documentFailure(e: Exception): Failure {
    val text = e.message.orEmpty()
    return when (e) {
        is SecurityException -> Failure.DENIED
        is UnsupportedOperationException -> Failure.UNSUPPORTED
        is FileNotFoundException ->
            // The resolver also uses this type when the provider itself died or was removed.
            if (text.startsWith("Dead content provider") || text.startsWith("No content provider")) Failure.PROVIDER
            else failureOf(e) ?: Failure.GONE
        is IllegalArgumentException ->
            // Android's own provider checks a document against its tree first. For a deleted
            // document that check fails with this type, and only the text says why.
            if ("java.io.FileNotFoundException" in text) Failure.GONE
            else failureOf(e) ?: Failure.PROVIDER
        else -> failureOf(e) ?: Failure.PROVIDER
    }
}

/**
 * [unread] entries, a provider that is still [loading] and one that [failed] each leave the listing
 * incomplete, but need different advice. [info] is only a remark.
 */
internal fun documentListing(
    entries: List<Entry>, unread: Boolean, loading: Boolean, failed: Boolean, error: String?, info: String?,
): Listing {
    fun quote(text: String?) = text?.replace(Regex("""[\s\p{Cc}]+"""), " ")?.trim()?.take(200)
        ?.ifEmpty { null }?.let { if (it.last() in ".!?…") it else "$it." }
    val note = listOfNotNull(
        if (failed) quote(error)?.let { "The provider reported a problem: $it" }
            ?: "The provider reported a problem. Refresh to try again." else null,
        if (loading) "The provider is still loading. Refresh to see more." else null,
        if (unread) "Some entries could not be read." else null,
        quote(info)?.let { "The provider says: $it" },
    ).joinToString(" ").ifEmpty { null }
    return Listing(entries, totalBlocks = null, complete = !(unread || loading || failed), note = note)
}

// Linux errno values. OsConstants reads as 0 in host tests.
private const val EBADF = 9
private const val EINVAL = 22
private const val ENOSYS = 38
private const val EOPNOTSUPP = 95

/**
 * Flushes a document to storage before closing it (ADR-0013). [fsync] returns an errno, or 0.
 * Use Os.fsync for it: FileDescriptor.sync drops the errno, which separates a pipe or proxy
 * that cannot be flushed from a failed write. Android answers EBADF for a proxy whose provider has
 * no onFsync. EROFS counts as a failure because a file system that shut itself down after an error
 * can return it.
 */
internal fun documentOutput(out: OutputStream, fsync: () -> Int, onUnsupported: () -> Unit): OutputStream =
    object : FilterOutputStream(out) {
        private var closed = false
        override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
        override fun close() {
            if (closed) return
            closed = true
            out.use {
                it.flush()
                when (val errno = fsync()) {
                    0 -> {}
                    EBADF, EINVAL, ENOSYS, EOPNOTSUPP -> onUnsupported()
                    else -> {
                        val reason = when (val failure = errnoFailure(errno)) {
                            Failure.FULL, Failure.READ_ONLY, Failure.STORAGE_GONE -> failure
                            else -> Failure.STORAGE
                        }
                        throw FsException(FsError.IO, reason.text(""))
                    }
                }
            }
        }
    }

/** Providers may recursively remove a folder. Never infer emptiness from a partial or failed query. */
internal fun deleteDocumentChecked(entry: Entry, children: () -> Listing, remove: () -> Boolean) {
    if (entry.isDirectory) {
        val listing = try {
            children()
        } catch (failure: Exception) {
            // A failed child query is not evidence that the requested parent is gone.
            throw FsException(FsError.IO, "Could not verify folder contents: ${entry.name}", failure)
        }
        if (!listing.complete) throw FsException(FsError.IO, "Incomplete folder listing: ${entry.name}")
        if (listing.entries.isNotEmpty()) throw FsException(FsError.NOT_EMPTY, "Directory not empty: ${entry.name}")
    }
    if (!remove()) throw FsException(FsError.IO, "Provider did not delete ${entry.name}")
}

internal fun documentCapabilities(e: Entry?, unflushed: Boolean = false): Capabilities {
    val flags = e?.synthetic.orEmpty()
    return Capabilities(
        write = "writable" in flags, rename = "renamable" in flags, nativeMove = "movable" in flags,
        publishNoReplace = e?.type == EntryType.DIRECTORY && "writable" in flags,
        recoverableReplace = false, publishByCopy = true, unflushedWrites = unflushed,
        note = "Document provider: new documents may be visible during publication. Safe replacement is unavailable.",
    )
}

/**
 * SAF rename has no no-overwrite flag. createDocument creates a separate document and
 * can uniquify the name. Require the exact name and ID and verify the copy before
 * consuming the staged document. A provider cannot guarantee an atomic replacement.
 */
internal fun FileSystem.publishDocument(
    dir: Location, staged: Location, name: String,
    check: () -> Unit = { RemoteCancellation.current?.checkStopRequested() }, onCreated: (Entry) -> Unit = {},
): Location {
    validateName(name)
    val source = stat(staged)
    if (!capabilities(dir).publishNoReplace || source.type != EntryType.FILE || "deletable" !in source.synthetic) {
        throw FsException(FsError.UNSUPPORTED, "Cannot publish this document safely")
    }
    if (source.name == name) throw FsException(FsError.EXISTS, "Already exists: $name")
    check()
    try {
        val target = createFile(dir, name)
        if (target == staged) throw FsException(FsError.IO, "Provider reused the staging document")
        val created = stat(target)
        requireDocumentName(name, created)
        if (child(dir, name) != target) throw FsException(FsError.EXISTS, "Document name conflict: $name")
        onCreated(created)
        val digest = MessageDigest.getInstance("SHA-256")
        val count = java.security.DigestInputStream(SignOfLife.reading(openInput(staged)), digest).use { data ->
            openOutput(target).use { output ->
                var copied = 0L
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    check()
                    val n = data.read(buffer)
                    check()
                    if (n < 0) break
                    output.write(buffer, 0, n)
                    copied += n
                }
                copied
            }
        }
        val written = stat(target)
        val expected = digest.digest()
        SignOfLife.reading(openInput(target)).use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                check()
                val n = input.read(buffer)
                check()
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        if ((source.size != null && source.size != count) || !expected.contentEquals(digest.digest()) ||
            written.location != target || stat(target) != written ||
            child(dir, name) != target || stat(staged) != source) {
            throw FsException(FsError.IO, "Could not verify the published document")
        }
        check()
        delete(staged)
        return target
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        // The caller already journalled both names. Leave them for reconciliation. After a
        // user's Cancel the queue reports them from that journal (ADR-0025).
        throw cancelled
    } catch (failure: Exception) {
        // SAF has no conditional delete. Even matching size and mtime cannot prove
        // ownership after a digest mismatch. Preserve both names for reconciliation.
        throw FsException((failure as? FsException)?.error ?: FsError.IO,
            "Publication failed. Check destination $name and stage ${source.name}. ${describe(failure, name)}", failure)
    }
}

internal fun verifyCreatedDocument(name: String, id: String, stat: () -> Entry) {
    val created = try { stat() } catch (failure: Exception) {
        throw FsException(FsError.IO, "Could not confirm creation of $name. Check document ID $id", failure)
    }
    requireDocumentName(name, created)
}

internal fun requireDocumentName(name: String, created: Entry) {
    if (created.name != name) {
        throw FsException(FsError.EXISTS, "Provider created ${created.name} instead of $name")
    }
}

/** One transfer owns this view. createDocument is authoritative on misses. */
internal class DocumentTransfer(
    private val backend: FileSystem,
    private val check: () -> Unit = {},
) : FileSystem by backend {
    override fun publishNoReplace(staged: Location, newName: String, onCreated: (Entry) -> Unit): Location {
        val dir = parent(staged) ?: throw FsException(FsError.INVALID, "Unknown document parent")
        return publishDocument(dir, staged, newName, check, onCreated)
    }

    private class Index(entries: List<Entry>) {
        val names = HashMap<String, Location>()
        val ids = HashSet<Location>()
        init { entries.forEach { add(it.name, it.location) } }
        fun add(name: String, location: Location) {
            if (names.put(name, location) != null || !ids.add(location))
                throw FsException(FsError.EXISTS, "Ambiguous document: $name")
        }
    }
    private val directories = HashMap<Location, Index>()

    private fun index(dir: Location) = directories.getOrPut(dir) {
        val contents = backend.list(dir)
        if (!contents.complete) throw FsException(FsError.IO, "Incomplete document listing")
        Index(contents.entries)
    }

    override fun child(dir: Location, name: String): Location {
        val id = index(dir).names[name] ?: throw FsException(FsError.NOT_FOUND, "Missing document: $name")
        if (backend.stat(id).name != name) {
            directories.remove(dir)
            throw FsException(FsError.EXISTS, "Document changed: $name")
        }
        return id
    }

    override fun createFile(dir: Location, name: String) = create(dir, name, false)
    override fun createDirectory(dir: Location, name: String) = create(dir, name, true)

    private fun create(dir: Location, name: String, folder: Boolean): Location {
        validateName(name)
        val index = index(dir)
        if (name in index.names) throw FsException(FsError.EXISTS, "Already exists: $name")
        try {
            val created = if (backend is DocumentFileSystem) {
                val mime = if (folder) Document.MIME_TYPE_DIR else
                    MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                        ?: "application/octet-stream"
                backend.createChecked(dir, name, mime, occupied = index.ids::contains)
            } else if (folder) backend.createDirectory(dir, name) else backend.createFile(dir, name)
            if (created == dir || backend.stat(created).name != name)
                throw FsException(FsError.EXISTS, "Document name conflict: $name")
            index.add(name, created)
            return created
        } catch (failure: Throwable) {
            directories.remove(dir)
            throw failure
        }
    }

    override fun delete(location: Location) {
        val parent = backend.parent(location)
        val name = backend.stat(location).name
        backend.delete(location)
        val index = directories[parent] ?: return
        index.names.remove(name, location)
        index.ids.remove(location)
    }
}
