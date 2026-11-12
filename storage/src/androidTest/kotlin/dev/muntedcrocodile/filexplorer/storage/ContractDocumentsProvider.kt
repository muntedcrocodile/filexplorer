package dev.muntedcrocodile.filexplorer.storage

import android.database.Cursor
import android.database.MatrixCursor
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document as Doc
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Test-APK-only provider: opaque IDs, duplicate names, null metadata, virtual content and pipes. */
class ContractDocumentsProvider : DocumentsProvider() {
    companion object {
        const val AUTHORITY = "dev.muntedcrocodile.filexplorer.storage.contract.documents"
        const val ROOT = "root:opaque%/boundary"
        const val FILE = "opaque/file:%2Fnot-a-path"
        const val PIPE = "pipe:stream"
        const val VIRTUAL = "virtual:no-bytes"
        const val OUTSIDE = "outside:grant"
    }
    private data class Node(val name: String, val mime: String, val flags: Int, val file: File?, val created: Boolean = false)
    private val nodes = ConcurrentHashMap<String, Node>()
    private var closeFailQuery = 0
    private var documentQueries = 0
    private var failedCursorSerial = 0
    private var failedCursorAttempts = 0
    private var failedCursor: Cursor? = null
    private var ownedReadOpened = 0
    private val ownedReadClosed = java.util.concurrent.atomic.AtomicInteger()
    private var adjusted = false
    private var duplicated = false
    private var queryFailure = false
    private var createCalls = 0; private var renameCalls = 0; private var deleteCalls = 0; private var writeCalls = 0
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method == "fixture_observed_control") {
            closeFailQuery = extras?.getInt("cursorCloseFailQuery", 0) ?: 0
            documentQueries = 0; failedCursorSerial = 0; failedCursorAttempts = 0; failedCursor = null
            adjusted = extras?.getBoolean("adjusted", false) ?: false
            duplicated = extras?.getBoolean("duplicated", false) ?: false
            queryFailure = extras?.getBoolean("queryFailure", false) ?: false
            return Bundle()
        }
        if (method == "fixture_observed_status") return Bundle().apply {
            putInt("failedCursorSerial", failedCursorSerial); putInt("failedCursorAttempts", failedCursorAttempts)
            putInt("readOpened", ownedReadOpened); putInt("readClosed", ownedReadClosed.get())
            putInt("created", createCalls); putInt("renamed", renameCalls); putInt("deleted", deleteCalls); putInt("writes", writeCalls)
        }
        return super.call(method, arg, extras)
    }
    override fun onCreate(): Boolean {
        val storage = File(context!!.cacheDir, "contract-provider").apply { mkdirs() }
        nodes[ROOT] = Node("grant root", Doc.MIME_TYPE_DIR, Doc.FLAG_DIR_SUPPORTS_CREATE, null)
        nodes[FILE] = Node("duplicate\nname", "text/plain", Doc.FLAG_SUPPORTS_DELETE or Doc.FLAG_SUPPORTS_RENAME,
            File(storage, "content").apply { writeText("abcdef") })
        nodes[PIPE] = Node("duplicate\nname", "text/plain", 0, null)
        nodes[VIRTUAL] = Node("virtual", "text/plain", Doc.FLAG_VIRTUAL_DOCUMENT, null)
        nodes[OUTSIDE] = Node("outside", "text/plain", 0, null)
        return true
    }
    override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(projection ?: arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID)).apply {
        val values = columnNames.map { if (it == DocumentsContract.Root.COLUMN_ROOT_ID) "fixture" else if (it == DocumentsContract.Root.COLUMN_DOCUMENT_ID) ROOT else null }
        addRow(values)
    }
    private fun cursor(ids: List<String>, projection: Array<out String>?, faultSerial: Int = 0): Cursor {
        val columns = projection ?: arrayOf(Doc.COLUMN_DOCUMENT_ID, Doc.COLUMN_DISPLAY_NAME, Doc.COLUMN_MIME_TYPE, Doc.COLUMN_FLAGS, Doc.COLUMN_SIZE, Doc.COLUMN_LAST_MODIFIED)
        return object : MatrixCursor(columns) {
            override fun close() {
                if (faultSerial != 0) {
                    failedCursor = this; failedCursorSerial = faultSerial; failedCursorAttempts++
                    throw IllegalStateException("Injected owned query cursor close failure")
                }
                super.close()
            }
        }.apply {
            ids.forEach { id ->
                val node = nodes[id] ?: throw FileNotFoundException()
                addRow(columns.map { column -> when (column) {
                    Doc.COLUMN_DOCUMENT_ID -> id; Doc.COLUMN_DISPLAY_NAME -> node.name; Doc.COLUMN_MIME_TYPE -> node.mime
                    Doc.COLUMN_FLAGS -> node.flags; Doc.COLUMN_SIZE -> node.file?.length(); Doc.COLUMN_LAST_MODIFIED -> null
                    else -> null
                } })
            }
        }
    }
    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        if (queryFailure && nodes[documentId]?.created == true) throw FileNotFoundException("Injected post-create query failure")
        val serial = ++documentQueries
        return cursor(listOf(documentId), projection, if (serial == closeFailQuery) serial else 0)
    }
    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor {
        if (parentDocumentId != ROOT) throw FileNotFoundException()
        return cursor(nodes.keys.filter { it != ROOT && it != OUTSIDE }.sorted(), projection)
    }
    override fun isChildDocument(parentDocumentId: String, documentId: String) = parentDocumentId == ROOT && documentId != OUTSIDE && nodes.containsKey(documentId)
    override fun findDocumentPath(parentDocumentId: String?, childDocumentId: String): DocumentsContract.Path =
        DocumentsContract.Path(null, if (childDocumentId == ROOT) listOf(ROOT) else listOf(ROOT, childDocumentId))
    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        if (parentDocumentId != ROOT) throw FileNotFoundException()
        createCalls++
        val id = "new:${UUID.randomUUID()}"
        val file = if (mimeType == Doc.MIME_TYPE_DIR) null else File(context!!.cacheDir, UUID.randomUUID().toString()).apply { createNewFile() }
        val name = if (adjusted) "$displayName (provider)" else displayName
        nodes[id] = Node(name, mimeType, Doc.FLAG_SUPPORTS_WRITE or Doc.FLAG_SUPPORTS_DELETE or Doc.FLAG_SUPPORTS_RENAME, file, true)
        if (duplicated) {
            val other = File(context!!.cacheDir, UUID.randomUUID().toString()).apply { createNewFile() }
            nodes["new:${UUID.randomUUID()}"] = Node(name, mimeType, Doc.FLAG_SUPPORTS_WRITE or Doc.FLAG_SUPPORTS_DELETE or Doc.FLAG_SUPPORTS_RENAME, other, true)
        }
        return id
    }
    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        signal?.throwIfCanceled()
        if (documentId == VIRTUAL) throw FileNotFoundException("Virtual")
        if (documentId == PIPE) {
            val pipe = ParcelFileDescriptor.createPipe()
            Thread {
                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write("pipe-data".toByteArray()) }
            }.start()
            return pipe[0]
        }
        val node = nodes[documentId] ?: throw FileNotFoundException()
        if (mode != "r") writeCalls++
        val file = node.file ?: throw FileNotFoundException()
        if (mode == "r" && closeFailQuery > 0) {
            ownedReadOpened++
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode),
                android.os.Handler(android.os.Looper.getMainLooper())) { ownedReadClosed.incrementAndGet(); Unit }
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
    }
    override fun deleteDocument(documentId: String) {
        val node = nodes[documentId] ?: throw FileNotFoundException()
        if (node.mime == Doc.MIME_TYPE_DIR) throw FileNotFoundException("No recursive fixture deletion")
        deleteCalls++; if (node.file != null && !node.file.delete()) throw FileNotFoundException("Actual unlink failed")
        nodes.remove(documentId)
    }
    override fun renameDocument(documentId: String, displayName: String): String {
        val node = nodes[documentId] ?: throw FileNotFoundException()
        if (node.mime == Doc.MIME_TYPE_DIR) throw FileNotFoundException("File-only fixture rename")
        renameCalls++; val returned = "renamed:${UUID.randomUUID()}"
        nodes[returned] = node.copy(name = displayName); nodes.remove(documentId); return returned
    }
}
