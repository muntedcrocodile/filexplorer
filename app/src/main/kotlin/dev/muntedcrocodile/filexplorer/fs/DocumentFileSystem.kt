// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.fs

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.webkit.MimeTypeMap
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Storage Access Framework trees the user granted. Locations stay exact document URIs;
 * parents come from the provider (or from listings we performed), never from guessing paths.
 */
class DocumentFileSystem(private val resolver: ContentResolver) : FileSystem {
    override fun handles(location: Location) = location is Location.Document

    /** child document id -> parent document id, learned from listings, keyed per tree. */
    private val parents = ConcurrentHashMap<Pair<String, String>, String>()
    private val names = ConcurrentHashMap<Pair<String, String>, String>()

    private fun doc(location: Location) = location as Location.Document

    private val columns = arrayOf(
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
    )

    override fun list(dir: Location): Listing {
        val d = doc(dir)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(d.tree(), d.documentId)
        val entries = ArrayList<Entry>()
        val cursor = guard(d) { resolver.query(childrenUri, columns, null, null, null) }
            ?: throw FsException(FsError.IO, "Provider returned no listing for ${d.display}")
        var partial = false
        readCursor(cursor) {
            while (it.moveToNext()) {
                val e = entryFrom(it, d.treeUri) ?: run { partial = true; null } ?: continue
                parents[d.treeUri to (e.location as Location.Document).documentId] = d.documentId
                names[d.treeUri to e.location.documentId] = e.name
                entries.add(e)
            }
            val extras = it.extras
            if (extras?.getBoolean(DocumentsContract.EXTRA_LOADING) == true ||
                extras?.containsKey(DocumentsContract.EXTRA_ERROR) == true || entries.size != it.count) partial = true
        }
        return Listing(entries, totalBlocks = null, complete = !partial,
            note = if (partial) "The provider reported a partial listing; refresh to load more" else null)
    }

    override fun stat(location: Location): Entry {
        val d = doc(location)
        val cursor = guard(d) { resolver.query(d.documentUri(), columns, null, null, null) }
            ?: throw FsException(FsError.NOT_FOUND, "Not found: ${d.display}")
        return readCursor(cursor) {
            if (!it.moveToFirst()) throw FsException(FsError.NOT_FOUND, "Not found: ${d.display}")
            entryFrom(it, d.treeUri) ?: throw FsException(FsError.IO, "Unreadable document ${d.display}")
        }
    }

    private fun <T> readCursor(cursor: Cursor, read: (Cursor) -> T): T = try {
        cursor.use(read)
    } catch (failure: FsException) {
        throw failure
    } catch (failure: Exception) {
        throw FsException(FsError.IO, "Could not read the document provider cursor", failure)
    }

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
        val listing = list(dir)
        if (!listing.complete) throw FsException(FsError.IO, "Incomplete document listing")
        val matches = listing.entries.filter { it.name == name }
        if (matches.size > 1) throw FsException(FsError.EXISTS, "Ambiguous document name: $name")
        val match = matches.singleOrNull()
            ?: throw FsException(FsError.NOT_FOUND, "No entry named \"$name\" in ${d.display}")
        return match.location
    }

    fun childOrNull(dir: Location, name: String): Location? = try { child(dir, name) } catch (e: FsException) {
        if (e.error == FsError.NOT_FOUND) null else throw e
    }

    override fun capabilities(location: Location): Capabilities {
        val e = runCatching { stat(location) }.getOrNull()
        return documentCapabilities(e)
    }

    override fun openInput(location: Location, offset: Long): InputStream {
        val d = doc(location)
        val input = guard(d) { resolver.openInputStream(d.documentUri()) } ?: throw FsException(FsError.IO, "Cannot open ${d.display}")
        if (offset > 0) {
            var left = offset
            while (left > 0) {
                val n = input.skip(left)
                if (n <= 0) { input.close(); throw FsException(FsError.IO, "Cannot seek in ${d.display}") }
                left -= n
            }
        }
        return input
    }

    override fun openOutput(location: Location): OutputStream {
        val d = doc(location)
        return guard(d) { resolver.openOutputStream(d.documentUri(), "wt") } ?: throw FsException(FsError.IO, "Cannot write ${d.display}")
    }

    override fun openAppend(location: Location): OutputStream {
        val d = doc(location)
        return guard(d) { resolver.openOutputStream(d.documentUri(), "wa") } ?: throw FsException(FsError.IO, "Cannot append ${d.display}")
    }

    override fun createDirectory(dir: Location, name: String) = create(dir, name, Document.MIME_TYPE_DIR)

    override fun createFile(dir: Location, name: String): Location = createFile(dir, name, null)

    internal fun createFile(dir: Location, name: String, onCreated: ((Location.Document) -> Unit)?): Location {
        val ext = name.substringAfterLast('.', "").lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        return create(dir, name, mime, onCreated)
    }

    private fun create(dir: Location, name: String, mime: String, onCreated: ((Location.Document) -> Unit)? = null): Location {
        validateName(name)
        val d = doc(dir)
        val before = list(dir)
        if (!before.complete) throw FsException(FsError.IO, "Incomplete document listing")
        if (before.entries.any { it.name == name }) throw FsException(FsError.EXISTS, "Already exists: $name")
        val uri = guard(d) { DocumentsContract.createDocument(resolver, d.documentUri(), mime, name) }
            ?: throw FsException(FsError.IO, "Provider refused to create $name")
        val created = Location.Document(d.treeUri, DocumentsContract.getDocumentId(uri))
        if (created == d || before.entries.any { it.location == created }) {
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
        return publishDocument(dir, staged, newName, onCreated)
    }

    override fun delete(location: Location) {
        val d = doc(location)
        deleteDocumentChecked(stat(location), children = { list(location) }) {
            guard(d) { DocumentsContract.deleteDocument(resolver, d.documentUri()) }
        }
    }

    override fun rename(location: Location, newName: String): Location {
        validateName(newName)
        val d = doc(location)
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
    } catch (e: SecurityException) {
        throw FsException(FsError.ACCESS_DENIED, "Access to this document tree was revoked or denied: ${d.display}", e)
    } catch (e: FileNotFoundException) {
        throw FsException(FsError.NOT_FOUND, "Not found: ${d.display}", e)
    } catch (e: IllegalArgumentException) {
        throw FsException(FsError.NOT_FOUND, "Provider rejected ${d.display}: ${e.message}", e)
    } catch (e: UnsupportedOperationException) {
        throw FsException(FsError.UNSUPPORTED, "The provider does not support this operation", e)
    }

    companion object {
        fun rootOf(tree: Uri): Location.Document =
            Location.Document(tree.toString(), DocumentsContract.getTreeDocumentId(tree))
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

internal fun documentCapabilities(e: Entry?): Capabilities {
    val flags = e?.synthetic.orEmpty()
    return Capabilities(
        write = "writable" in flags, rename = "renamable" in flags, nativeMove = "movable" in flags,
        publishNoReplace = e?.type == EntryType.DIRECTORY && "writable" in flags,
        recoverableReplace = false, publishByCopy = true,
        note = "Document provider: new documents may be visible during publication. Safe replacement is unavailable.",
    )
}

/**
 * SAF rename has no no-overwrite flag. createDocument creates a separate document and
 * can uniquify the name. Require the exact name and ID and verify the copy before
 * consuming the staged document. A provider cannot guarantee an atomic replacement.
 */
internal fun FileSystem.publishDocument(
    dir: Location, staged: Location, name: String, onCreated: (Entry) -> Unit = {},
): Location {
    validateName(name)
    val source = stat(staged)
    if (!capabilities(dir).publishNoReplace || source.type != EntryType.FILE || "deletable" !in source.synthetic) {
        throw FsException(FsError.UNSUPPORTED, "Cannot publish this document safely")
    }
    if (source.name == name) throw FsException(FsError.EXISTS, "Already exists: $name")
    try {
        val target = createFile(dir, name)
        if (target == staged) throw FsException(FsError.IO, "Provider reused the staging document")
        val created = stat(target)
        requireDocumentName(name, created)
        if (child(dir, name) != target) throw FsException(FsError.EXISTS, "Document name conflict: $name")
        onCreated(created)
        val digest = MessageDigest.getInstance("SHA-256")
        val count = java.security.DigestInputStream(openInput(staged), digest).use { data ->
            openOutput(target).use { data.copyTo(it) }
        }
        val written = stat(target)
        val expected = digest.digest()
        openInput(target).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        if ((source.size != null && source.size != count) || !expected.contentEquals(digest.digest()) ||
            written.location != target || stat(target) != written ||
            child(dir, name) != target || stat(staged) != source) {
            throw FsException(FsError.IO, "Could not verify the published document")
        }
        delete(staged)
        return target
    } catch (failure: Exception) {
        // SAF has no conditional delete. Even matching size and mtime cannot prove
        // ownership after a digest mismatch. Preserve both names for reconciliation.
        throw FsException((failure as? FsException)?.error ?: FsError.IO,
            "Publication failed. Check destination $name and stage ${source.name}. ${failure.message}", failure)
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
