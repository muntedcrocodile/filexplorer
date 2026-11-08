package dev.muntedcrocodile.filexplorer.storage

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document as Doc
import android.system.Os
import android.system.OsConstants.*
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Exact persisted-grant SAF backend. IDs/URIs are never parsed as filesystem paths.
 * No generic provider has an object revision or conditional rename/delete operation.
 */
class DocumentStorageBackend(private val resolver: ContentResolver) : StorageBackend {
    override val id = "android-documents-v1"
    override fun accepts(location: Location) = location is Location.Document
    private val freshStages = ConcurrentHashMap<Location, StagedObject>()
    private data class Row(val entry: DirectoryEntry, val flags: Int, val mime: String?)
    private val projection = arrayOf(Doc.COLUMN_DOCUMENT_ID, Doc.COLUMN_DISPLAY_NAME, Doc.COLUMN_MIME_TYPE,
        Doc.COLUMN_FLAGS, Doc.COLUMN_SIZE, Doc.COLUMN_LAST_MODIFIED)
    private fun document(location: Location) = location as? Location.Document
        ?: fail(FailureCode.INVALID_INPUT, "Expected document location")
    private fun token(authority: String, documentId: String): String {
        fun encode(value: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))
        return "$id:${encode(authority)}:${encode(documentId)}"
    }
    /** Provider is the authority on ancestry; string prefixes of opaque IDs prove nothing. */
    private suspend fun authorize(location: Location.Document, write: Boolean = false) {
        val uri = Uri.parse(location.documentUri); val grantUri = Uri.parse(location.grantUri)
        val grant = resolver.persistedUriPermissions.firstOrNull { it.uri == grantUri }
            ?: fail(FailureCode.REVOKED_GRANT, "Persisted document grant revoked")
        if (!grant.isReadPermission || (write && !grant.isWritePermission))
            fail(FailureCode.DENIED, "Persisted grant does not authorize this operation")
        if (uri.authority != grantUri.authority) fail(FailureCode.DENIED, "Document authority differs from grant")
        try { DocumentsContract.getDocumentId(uri) } catch (e: IllegalArgumentException) {
            fail(FailureCode.INVALID_INPUT, "Not a document URI")
        }
        if (DocumentsContract.isTreeUri(grantUri)) {
            val rootId = DocumentsContract.getTreeDocumentId(grantUri)
            if (DocumentsContract.isTreeUri(uri) && DocumentsContract.getTreeDocumentId(uri) != rootId)
                fail(FailureCode.DENIED, "Document URI uses a different tree grant")
            if (DocumentsContract.getDocumentId(uri) != rootId) {
                val root = DocumentsContract.buildDocumentUriUsingTree(grantUri, rootId)
                if (!providerIo { DocumentsContract.isChildDocument(resolver, root, uri) })
                    fail(FailureCode.DENIED, "Provider did not confirm membership in grant")
            }
        } else if (uri != grantUri) fail(FailureCode.DENIED, "Single-document grant has no child access")
    }
    private fun row(cursor: Cursor, location: Location.Document): Row {
        fun text(column: String): String? = cursor.getColumnIndex(column).let { if (it < 0 || cursor.isNull(it)) null else cursor.getString(it) }
        fun number(column: String): Long? = cursor.getColumnIndex(column).let { if (it < 0 || cursor.isNull(it)) null else cursor.getLong(it) }
        val documentId = text(Doc.COLUMN_DOCUMENT_ID) ?: fail(FailureCode.IO, "Provider omitted opaque document ID")
        val name = text(Doc.COLUMN_DISPLAY_NAME) ?: fail(FailureCode.IO, "Provider omitted document name")
        if (name.isEmpty() || name in setOf(".", "..") || '\u0000' in name)
            fail(FailureCode.IO, "Provider returned an invalid document name")
        val uri = Uri.parse(location.documentUri)
        if (DocumentsContract.getDocumentId(uri) != documentId) fail(FailureCode.CHANGED, "Provider returned a different document ID")
        val flags = number(Doc.COLUMN_FLAGS)?.toInt() ?: 0
        val mime = text(Doc.COLUMN_MIME_TYPE)
        val size: Metadata<Long> = number(Doc.COLUMN_SIZE)?.takeIf { it >= 0 }?.let { Metadata.Reported(it) } ?: unknown()
        val modified: Metadata<Instant> = number(Doc.COLUMN_LAST_MODIFIED)?.takeIf { it > 0 }
            ?.let { Metadata.Reported(Instant.ofEpochMilli(it)) } ?: unknown()
        val type: Metadata<EntryType> = when {
            mime == Doc.MIME_TYPE_DIR -> Metadata.Reported(EntryType.DIRECTORY)
            flags and Doc.FLAG_VIRTUAL_DOCUMENT != 0 -> Metadata.Reported(EntryType.OTHER)
            mime != null -> Metadata.Reported(EntryType.REGULAR_FILE)
            else -> unknown()
        }
        return Row(DirectoryEntry(location, name, EntryMetadata(type = type, sizeBytes = size, modified = modified),
            ObjectEvidence(token(uri.authority!!, documentId), null, size, modified)), flags, mime)
    }
    private suspend fun query(location: Location.Document): Row {
        authorize(location)
        return providerIo { signal ->
            resolver.query(Uri.parse(location.documentUri), projection, null, null, null, signal)?.use { cursor ->
                if (!cursor.moveToFirst()) fail(FailureCode.NOT_FOUND, "Document not found")
                row(cursor, location)
            } ?: fail(FailureCode.IO, "Provider returned no query cursor")
        }
    }
    override suspend fun inspect(location: Location) = guarded(location) { query(document(location)).entry }
    override suspend fun capabilities(location: Location) = guarded(location) {
        val loc = document(location); val value = query(loc)
        val write = resolver.persistedUriPermissions.any { it.uri == Uri.parse(loc.grantUri) && it.isWritePermission }
        val caps = mutableMapOf<Capability, CapabilitySupport>()
        fun allow(vararg values: Capability) { values.forEach { caps[it] = CapabilitySupport.Supported } }
        if (value.mime == Doc.MIME_TYPE_DIR) {
            allow(Capability.LIST)
            if (write && value.flags and Doc.FLAG_DIR_SUPPORTS_CREATE != 0) allow(Capability.CREATE_FILE, Capability.CREATE_DIRECTORY)
        } else if (value.flags and Doc.FLAG_VIRTUAL_DOCUMENT == 0 && value.mime != null) allow(Capability.READ)
        if (write && value.flags and Doc.FLAG_SUPPORTS_WRITE != 0 && value.flags and Doc.FLAG_VIRTUAL_DOCUMENT == 0)
            caps[Capability.WRITE] = CapabilitySupport.Unavailable("Only newly created operation-owned staging documents can be written safely")
        caps[Capability.SEEK_READ] = CapabilitySupport.Unavailable("Descriptor may be a pipe; openRead probes nonzero offsets")
        caps[Capability.RESUME_WRITE] = CapabilitySupport.Unavailable("Provider has no revision token or portable prefix-validated append")
        caps[Capability.ATOMIC_REPLACE] = CapabilitySupport.Unavailable("Provider offers no conditional atomic replacement")
        for ((cap, flag) in listOf(Capability.DELETE to Doc.FLAG_SUPPORTS_DELETE, Capability.RENAME to Doc.FLAG_SUPPORTS_RENAME)) {
            caps[cap] = CapabilitySupport.Unavailable(if (value.flags and flag == 0) "Document flag does not support action"
                else "Provider supports action but has no observed revision / conditional mutation")
        }
        LocationCapabilities(caps)
    }
    override suspend fun parent(location: Location) = guarded(location) {
        val loc = document(location); authorize(loc)
        val grant = Uri.parse(loc.grantUri); val uri = Uri.parse(loc.documentUri)
        if (!DocumentsContract.isTreeUri(grant) || DocumentsContract.getDocumentId(uri) == DocumentsContract.getTreeDocumentId(grant))
            ParentNavigation.Boundary(BoundaryKind.PROVIDER_GRANT, "Document grant boundary")
        else {
            val path = providerIo { DocumentsContract.findDocumentPath(resolver, uri) }?.path
            val rootIndex = path?.indexOf(DocumentsContract.getTreeDocumentId(grant)) ?: -1
            val index = path?.indexOf(DocumentsContract.getDocumentId(uri)) ?: -1
            if (rootIndex < 0 || index <= rootIndex || index != path!!.lastIndex)
                ParentNavigation.Boundary(BoundaryKind.PROVIDER_GRANT, "Provider cannot establish a parent within grant")
            else {
                val parent = Location.Document(DocumentsContract.buildDocumentUriUsingTree(grant, path[index - 1]).toString(), loc.grantUri)
                authorize(parent)
                ParentNavigation.Available(parent)
            }
        }
    }
    override suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit): Outcome<Unit> {
        val result = guarded(location) {
            val loc = document(location); val directory = query(loc)
            if (directory.mime != Doc.MIME_TYPE_DIR) unsupported("Not a provider directory")
            val grant = Uri.parse(loc.grantUri)
            if (!DocumentsContract.isTreeUri(grant)) unsupported("Single document grant cannot enumerate children")
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(grant, DocumentsContract.getDocumentId(Uri.parse(loc.documentUri)))
            val cursor = providerIo { signal -> resolver.query(children, projection, null, null, null, signal) }
                ?: fail(FailureCode.IO, "Provider returned no child cursor")
            cursor.use {
                val batch = ArrayList<DirectoryEntry>(128)
                while (cancellableIo({ cursor.close() }) { cursor.moveToNext() }) {
                    currentCoroutineContext().ensureActive()
                    val child = cancellableIo({ cursor.close() }) {
                        val index = cursor.getColumnIndex(Doc.COLUMN_DOCUMENT_ID)
                        if (index < 0 || cursor.isNull(index)) fail(FailureCode.IO, "Provider omitted child ID")
                        val childUri = DocumentsContract.buildDocumentUriUsingTree(grant, cursor.getString(index))
                        row(cursor, Location.Document(childUri.toString(), loc.grantUri)).entry
                    }
                    // Query children is itself provider ancestry evidence; individual operations
                    // independently recheck grant ancestry and revocation before touching content.
                    batch += child
                    if (batch.size == 128) { emit(ListingEvent.Entries(batch.toList())); batch.clear() }
                }
                if (batch.isNotEmpty()) emit(ListingEvent.Entries(batch.toList()))
                val extras = cancellableIo({ cursor.close() }) { cursor.extras }
                if (extras.getBoolean(DocumentsContract.EXTRA_LOADING, false)) fail(FailureCode.IO, "Provider enumeration still loading; refresh required")
                if (extras.getString(DocumentsContract.EXTRA_ERROR) != null) fail(FailureCode.IO, "Provider reported incomplete enumeration")
            }
            emit(ListingEvent.Totals(Metadata.Unknown(UnknownReason.UNSUPPORTED)))
        }
        if (result is Outcome.Failed) emit(ListingEvent.Incomplete(result.failure))
        return result
    }
    override suspend fun openRead(location: Location, expected: ObjectEvidence?, offset: Long) = guarded(location) {
        if (offset < 0) fail(FailureCode.INVALID_INPUT, "Negative read offset")
        val loc = document(location); val value = query(loc)
        if (value.mime == Doc.MIME_TYPE_DIR) unsupported("Cannot byte-read a directory")
        if (value.flags and Doc.FLAG_VIRTUAL_DOCUMENT != 0) unsupported("Virtual document requires an explicitly chosen typed representation")
        expected?.let { validateEvidence(value.entry.evidence, it, requireRevision = false) }
        val parcel = providerIo { signal -> resolver.openFileDescriptor(Uri.parse(loc.documentUri), "r", signal) }
            ?: fail(FailureCode.IO, "Provider returned no content descriptor")
        try {
            if (offset != 0L) try { Os.lseek(parcel.fileDescriptor, offset, SEEK_SET) }
            catch (e: android.system.ErrnoException) { if (e.errno == ESPIPE || e.errno == EINVAL) unsupported("Provider descriptor is not seekable") else throw e }
            val stream = ParcelFileDescriptor.AutoCloseInputStream(parcel)
            object : ContentReader {
                @Volatile private var closed = false
                override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    bounds(buffer, offset, length); check(!closed)
                    if (length == 0) return 0
                    return cancellableIo({ close() }) { stream.read(buffer, offset, length) }
                }
                @Synchronized override fun close() { if (!closed) { closed = true; stream.close() } }
            }
        } catch (e: Exception) { parcel.close(); throw e }
    }
    override suspend fun create(parent: Location, rawName: String, kind: CreationKind) = guarded(parent, true) {
        // SAF names are provider names; '/' can be a legal display name. Do not sanitize it.
        if (rawName.isEmpty() || rawName in setOf(".", "..") || '\u0000' in rawName) fail(FailureCode.INVALID_INPUT, "Invalid document name")
        val loc = document(parent); authorize(loc, write = true)
        val row = query(loc)
        if (row.mime != Doc.MIME_TYPE_DIR || row.flags and Doc.FLAG_DIR_SUPPORTS_CREATE == 0) unsupported("Document does not support creating children")
        val created = providerIo { DocumentsContract.createDocument(resolver, Uri.parse(loc.documentUri),
            if (kind == CreationKind.DIRECTORY) Doc.MIME_TYPE_DIR else "application/octet-stream", rawName) }
            ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Provider did not return created document; reconcile parent")
        query(Location.Document(created.toString(), loc.grantUri)).entry
    }
    override suspend fun stage(parent: Location, operationId: String) = guarded(parent, true) {
        if (operationId.isBlank()) fail(FailureCode.INVALID_INPUT, "Operation ID required")
        val created = create(parent, ".filexplorer-${UUID.randomUUID()}.partial", CreationKind.EMPTY_FILE).get()
        val result = StagedObject(id, operationId, created.location, created.evidence)
        freshStages[created.location] = result
        result
    }
    override suspend fun openWrite(stage: StagedObject, resume: ResumePoint?) = guarded(stage.location) {
        if (stage.backendId != id) fail(FailureCode.INVALID_INPUT, "Staging backend mismatch")
        if (resume != null) unsupported("Provider resume unsupported; restart unfinished item into a new stage")
        val loc = document(stage.location); authorize(loc, write = true)
        val value = query(loc)
        validateEvidence(value.entry.evidence, stage.initialEvidence, requireRevision = false)
        if (value.flags and Doc.FLAG_VIRTUAL_DOCUMENT != 0 || value.flags and Doc.FLAG_SUPPORTS_WRITE == 0)
            unsupported("Staging document does not support byte writes")
        if (value.entry.metadata.sizeBytes.valueOrNull() != 0L) unsupported("Provider cannot confirm an empty staging document")
        if (!freshStages.remove(loc, stage)) unsupported("Only a newly created stage may be opened once; restart this item")
        val parcel = providerIo { signal -> resolver.openFileDescriptor(Uri.parse(loc.documentUri), "w", signal) }
            ?: fail(FailureCode.IO, "Provider returned no write descriptor")
        val stream = ParcelFileDescriptor.AutoCloseOutputStream(parcel)
        object : ContentWriter {
            @Volatile private var closed = false
            override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
                bounds(buffer, offset, length); check(!closed)
                var done = 0
                while (done < length) {
                    val count = minOf(length - done, 64 * 1024)
                    cancellableIo({ close() }) { stream.write(buffer, offset + done, count) }
                    done += count
                }
            }
            override suspend fun checkpoint(): ObjectEvidence {
                cancellableIo({ close() }) { stream.flush() }
                // Provider may publish size only on close; evidence has no durable revision.
                return query(loc).entry.evidence
            }
            @Synchronized override fun close() { if (!closed) { closed = true; stream.close() } }
        }
    }
    private suspend fun refuse(source: SourceObject): Outcome<MutationReceipt> = guarded(source.location) {
        val value = query(document(source.location))
        // Distinguish stale identity before reporting unsupported revision safety.
        validateEvidence(value.entry.evidence, source.expected)
        unsupported("Provider has no conditional identity/version mutation")
    }
    override suspend fun delete(source: SourceObject, guarantee: MutationGuarantee) = refuse(source)
    override suspend fun rename(source: SourceObject, parent: Location, rawName: String, destination: DestinationExpectation, guarantee: MutationGuarantee) = refuse(source)
    override suspend fun publish(stage: StagedObject, expected: ObjectEvidence, parent: Location, rawName: String, destination: DestinationExpectation, guarantee: MutationGuarantee) = refuse(SourceObject(stage.location, expected))
    override suspend fun setMode(source: SourceObject, mode: PosixMode): Outcome<DirectoryEntry> = noPosix(source.location)
    override suspend fun setOwner(source: SourceObject, uid: Int?, gid: Int?): Outcome<DirectoryEntry> = noPosix(source.location)
    override suspend fun setModified(source: SourceObject, time: Instant): Outcome<DirectoryEntry> = noPosix(source.location)
    override suspend fun createLink(parent: Location, rawName: String, target: LinkTarget, guarantee: MutationGuarantee): Outcome<DirectoryEntry> = noPosix(parent)
    private fun noPosix(location: Location) = Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Document API has no POSIX/link/time setter", location))
}
