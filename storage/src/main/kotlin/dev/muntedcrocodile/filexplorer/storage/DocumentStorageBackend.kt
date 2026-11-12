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
class DocumentStorageBackend(private val resolver: ContentResolver) : StorageBackend, OwnedIoInspection {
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
    override fun observedPathCapabilities() = setOf(ObservedPathVerb.READ, ObservedPathVerb.READ_OWNED, ObservedPathVerb.CREATE_FILE, ObservedPathVerb.WRITE_FRESH, ObservedPathVerb.REPLACE_FILE, ObservedPathVerb.RENAME, ObservedPathVerb.DELETE)
    private val observedFreshDocs = ConcurrentHashMap<Location, ObservedPathOutput>()
    private suspend fun observedFile(source: ObservedPathSource, write: Boolean = false): Row {
        val loc = document(source.location); authorize(loc, write)
        return query(loc).also {
            checkObserved(it.entry, source)
            if (it.entry.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE) || it.flags and Doc.FLAG_VIRTUAL_DOCUMENT != 0)
                unsupported("Observed SAF scope is ordinary byte files only")
        }
    }
    private suspend fun observedDirectory(parent: ObservedPathDirectory, afterOwnDirectoryRead: Boolean = false): Row {
        val loc = document(parent.location); authorize(loc, write = true)
        return query(loc).also {
            if (it.mime != Doc.MIME_TYPE_DIR) unsupported("Chosen observed SAF parent is not a directory")
            checkObserved(it.entry, ObservedPathSource(parent.location, parent.expected), afterRead = afterOwnDirectoryRead)
        }
    }
    private suspend fun observedChildren(parent: Location, limit: Int): List<DirectoryEntry> {
        require(limit in 1..100_000)
        val entries = ArrayList<DirectoryEntry>(); val seen = HashSet<Location>(); var text = 0L
        list(parent) { event -> when (event) {
            is ListingEvent.Incomplete -> throw StorageFailure(event.failure)
            is ListingEvent.Entries -> for (entry in event.entries) {
                if (entries.size >= limit) unsupported("SAF complete-name scan budget exhausted")
                text += entry.rawName.length.toLong() + entry.location.toString().length + (entry.evidence.objectToken?.length ?: 0)
                if (text > 8L * 1024 * 1024) unsupported("SAF complete-name scan text budget exhausted")
                if (!seen.add(entry.location)) fail(FailureCode.CHANGED, "Repeated child address in SAF listing")
                entries += entry
            }
            else -> Unit
        } }.get()
        return entries
    }
    private suspend fun checkReturnedParent(location: Location.Document, parent: ObservedPathDirectory) {
        authorize(location, true)
        val actual = this.parent(location).get() as? ParentNavigation.Available
            ?: unsupported("Provider cannot establish returned document parent")
        if (actual.location != parent.location) fail(FailureCode.AMBIGUOUS_OUTCOME, "Returned SAF document is not in the chosen parent")
    }
    private fun observedResult(actual: DirectoryEntry?, parent: DirectoryEntry?, checks: List<ObservedPathCheck>) =
        ObservedPathMutationReceipt(ObservedPathResult(actual?.let { ObservedPathSource(it.location, PathObservation.from(it)) },
            parent?.let { ObservedPathDirectory(it.location, PathObservation.from(it)) }, checks + listOf(ObservedPathCheck.GRANT_AND_ANCESTRY)))
    private val ownedReads = OwnedIoRegistry(id)
    override fun inspectOwnedIo(limit: Int) = ownedReads.inspectOwnedIo(limit)
    override suspend fun openReadOwnedObserved(request: ObservedReadRequest, retain: (OwnedObservedRead) -> Unit): Outcome<Unit> {
        val frozen = try { request.owned() } catch (_: Exception) { return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Invalid owned read request")) }
        val location = frozen.source.location as? Location.Document
            ?: return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Owned SAF context unavailable"))
        if (frozen.maxObservedBytes == 0L || frozen.offsetBytes != 0L || frozen.source.interpretation != ObservedPathInterpretation.REPORTED_REGULAR_FILE)
            return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Owned SAF read request unavailable"))
        val slot = when (val r = ownedReads.reserve(OwnedIoOperation.READ)) { is Outcome.Success -> r.value; is Outcome.Failed -> return r }
        val holder = object : OwnedObservedReadOwner(frozen, id, ownedReads, slot) {
            val signal = android.os.CancellationSignal()
            var parcel: ParcelFileDescriptor? = null
            // Exact client cursors stay in this actual holder, including uncertain close.
            val cursors = ArrayList<Cursor>()
            val closeAttempted = java.util.IdentityHashMap<Cursor, Boolean>()
            var cursorCloseFailed = false
            fun closeCursor(cursor: Cursor) {
                if (closeAttempted.put(cursor, true) != null) return
                try { cursor.close() } catch (_: Exception) {
                    cursorCloseFailed = true
                    throw java.io.IOException("Owned SAF cursor close remains unconfirmed")
                }
            }
            suspend fun ownedQuery(): Row {
                authorize(location)
                signal.throwIfCanceled()
                val cursor = resolver.query(Uri.parse(location.documentUri), projection, null, null, null, signal)
                    ?: fail(FailureCode.IO, "Provider returned no owned query cursor")
                cursors += cursor // Capture BEFORE traversal, any suspension or close attempt.
                var primary: Throwable? = null
                try {
                    if (!cursor.moveToFirst()) fail(FailureCode.NOT_FOUND, "Document not found")
                    return row(cursor, location)
                } catch (failure: Throwable) { primary = failure; throw failure }
                finally {
                    try { closeCursor(cursor) }
                    catch (close: Exception) { if (primary == null) throw close else primary.addSuppressed(close) }
                }
            }
            override suspend fun acquire(): DirectoryEntry {
                val row = ownedQuery()
                checkObserved(row.entry, frozen.source)
                if (row.entry.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE) || row.flags and Doc.FLAG_VIRTUAL_DOCUMENT != 0)
                    unsupported("Owned SAF scope is ordinary nonvirtual byte files only")
                // Do not use providerIo/resourceIo lost-delivery cleanup. This actual task is
                // retained and joined; capture returned PFD before any later query/suspension.
                signal.throwIfCanceled()
                parcel = resolver.openFileDescriptor(Uri.parse(location.documentUri), "r", signal)
                    ?: fail(FailureCode.IO, "Provider returned no owned descriptor")
                if (!S_ISREG(Os.fstat(parcel!!.fileDescriptor).st_mode)) unsupported("Owned SAF currently requires regular delivery FD; pipes/virtual unsupported")
                return row.entry
            }
            override suspend fun readActual(buffer: ByteArray, length: Int): Int = Os.read(parcel!!.fileDescriptor, buffer, 0, length).let { if (it == 0) -1 else it }
            override suspend fun inspectAfter(): DirectoryEntry = ownedQuery().entry
            override fun abortActual() { signal.cancel() }
            override suspend fun closeActualAndJoin() {
                // Settle EVERY remaining actual resource even when a cursor close is sticky.
                var failed = cursorCloseFailed
                for (cursor in cursors) try { closeCursor(cursor) } catch (_: Exception) { failed = true }
                try { parcel?.close(); parcel = null } catch (_: Exception) { failed = true }
                if (failed) throw java.io.IOException("Owned SAF query/descriptor cleanup remains unconfirmed")
                cursors.clear()
            }
        }
        return holder.open(retain)
    }
    override suspend fun openReadObserved(source: ObservedPathSource, offset: Long): Outcome<ContentReader> = resourceIo { guarded(source.location) {
        if (offset != 0L) unsupported("Observed SAF reads are not resumable snapshots")
        observedFile(source)
        // Original supplied tokens stay intact; never call the nullable-evidence read as a bypass.
        val loc = document(source.location)
        val parcel = providerIo { signal -> resolver.openFileDescriptor(Uri.parse(loc.documentUri), "r", signal) }
            ?: fail(FailureCode.IO, "Provider returned no observed input descriptor")
        val stream = ParcelFileDescriptor.AutoCloseInputStream(parcel)
        object : ContentReader {
            private var closed = false
            override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                bounds(buffer, offset, length); check(!closed); if (length == 0) return 0
                return cancellableIo({ close() }) { stream.read(buffer, offset, length) }
            }
            @Synchronized override fun close() { if (!closed) { closed = true; stream.close() } }
        }
    } }
    override suspend fun createFileObserved(parent: ObservedPathDirectory, rawName: String, operationId: String, maxDirectoryEntries: Int, afterOwnDirectoryRead: Boolean,
        retain: suspend (ObservedPathOutput) -> Unit): Outcome<ObservedPathMutationReceipt> = guarded(parent.location, true) {
        if (rawName.isEmpty() || rawName in setOf(".", "..") || '\u0000' in rawName || operationId.isBlank()) fail(FailureCode.INVALID_INPUT, "Invalid observed document output")
        val directory = observedDirectory(parent, afterOwnDirectoryRead)
        if (directory.flags and Doc.FLAG_DIR_SUPPORTS_CREATE == 0) unsupported("Provider cannot create children")
        val before = observedChildren(parent.location, maxDirectoryEntries)
        if (before.any { it.rawName == rawName }) fail(FailureCode.CONFLICT, "Observed SAF output name is occupied")
        observedDirectory(parent, true)
        var attempted = false
        val caller = currentCoroutineContext()
        try {
            // Only the RPC and actual returned-address retention are noncancellable. Querying
            // the result is outside this block; cancellation wins delivery AFTER retention.
            val created = withContext(NonCancellable + Dispatchers.IO) {
                caller.ensureActive(); attempted = true
                val uri = DocumentsContract.createDocument(resolver, Uri.parse(document(parent.location).documentUri), "application/octet-stream", rawName)
                    ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Provider create returned no address")
                val actual = Location.Document(uri.toString(), document(parent.location).grantUri)
                retain(ObservedPathOutput(id, operationId, actual)); actual
            }
            val actual = query(created).entry
            val output = ObservedPathOutput(id, operationId, created, PathObservation.from(actual))
            withContext(NonCancellable) { retain(output) }
            checkReturnedParent(created, parent)
            val after = observedChildren(parent.location, maxDirectoryEntries)
            if (before.any { it.location == created } || actual.rawName != rawName ||
                after.count { it.rawName == rawName } != 1 || after.singleOrNull { it.location == created }?.rawName != rawName ||
                actual.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE))
                fail(FailureCode.AMBIGUOUS_OUTCOME, "Provider adjusted/duplicated/reused output; actual URI retained without writing")
            val parentAfter = query(document(parent.location)).entry
            if (parent.expected.evidence.objectToken != null && parentAfter.evidence.objectToken != parent.expected.evidence.objectToken)
                fail(FailureCode.AMBIGUOUS_OUTCOME, "Chosen SAF parent identity changed after create")
            observedFreshDocs[created] = output
            observedResult(actual, parentAfter, listOf(ObservedPathCheck.EXACT_PARENT_OBSERVATION, ObservedPathCheck.COMPLETE_BOUNDED_NAME_SCAN,
                ObservedPathCheck.PROVIDER_NEW_DOCUMENT, ObservedPathCheck.ACTUAL_RETURNED_ADDRESS_AND_NAME, ObservedPathCheck.READ_ACCESS_TIME_MAY_CHANGE))
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (attempted) fail(FailureCode.AMBIGUOUS_OUTCOME, "SAF create outcome uncertain; returned address, if any, retained")
            throw failure
        }
    }
    override suspend fun openWriteObserved(output: ObservedPathOutput): Outcome<ObservedPathWriter> = resourceIo { guarded(output.location, true) {
        if (output.backendId != id || !observedFreshDocs.remove(output.location, output)) unsupported("Only a fresh SAF output may open once; no weak resume")
        val source = ObservedPathSource(output.location, output.observed ?: unsupported("Returned output facts unavailable"))
        val value = observedFile(source, true)
        if (value.entry.metadata.sizeBytes.valueOrNull() != 0L) unsupported("Provider has not confirmed an empty new output")
        observedDocumentWriter(source, value, "w")
    } }
    override suspend fun openReplaceObserved(source: ObservedPathSource): Outcome<ObservedPathWriter> = resourceIo { guarded(source.location, true) {
        val value = observedFile(source, true)
        observedDocumentWriter(source, value, "rwt")
    } }
    private suspend fun observedDocumentWriter(source: ObservedPathSource, value: Row, mode: String): ObservedPathWriter {
        if (value.flags and Doc.FLAG_SUPPORTS_WRITE == 0) unsupported("Provider has not advertised file writing")
        val loc = document(source.location)
        val parcel = providerIo { signal -> resolver.openFileDescriptor(Uri.parse(loc.documentUri), mode, signal) }
            ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Provider returned no observed writer; mutation may have occurred")
        val stream = ParcelFileDescriptor.AutoCloseOutputStream(parcel)
        return object : ObservedPathWriter {
            private var closed = false
            override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
                bounds(buffer, offset, length); check(!closed); var count = 0
                while (count < length) { val n = minOf(65536, length - count); cancellableIo({ close() }) { stream.write(buffer, offset + count, n) }; count += n }
            }
            override suspend fun finish(): ObservedPathMutationReceipt {
                check(!closed); cancellableIo({ close() }) { stream.flush() }; close()
                val actual = query(loc).entry
                observedWriteResultMismatch(actual, source)?.let { throw StorageFailure(it) }
                if (actual.metadata.type != Metadata.Reported(EntryType.REGULAR_FILE)) fail(FailureCode.AMBIGUOUS_OUTCOME, "Provider output changed type")
                if (source.expected.evidence.objectToken != null && actual.evidence.objectToken != source.expected.evidence.objectToken)
                    fail(FailureCode.AMBIGUOUS_OUTCOME, "Provider write returned a changed document identity")
                return observedResult(actual, null, listOf(ObservedPathCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_EFFECT, ObservedPathCheck.DIRECT_NON_ATOMIC_WRITE))
            }
            @Synchronized override fun close() { if (!closed) { closed = true; stream.close() } }
        }
    }
    override suspend fun renameObserved(source: ObservedPathSource, parent: ObservedPathDirectory, rawName: String,
        destination: ObservedPathDestinationExpectation, maxDirectoryEntries: Int, afterOwnDirectoryRead: Boolean, retain: suspend (Location) -> Unit): Outcome<ObservedPathMutationReceipt> = guarded(source.location, true) {
        if (destination !is ObservedPathDestinationExpectation.Absent) unsupported("SAF cannot replace a different document by rename; no delete/rename emulation")
        if (rawName.isEmpty() || rawName in setOf(".", "..") || '\u0000' in rawName || rawName == source.expected.rawName) fail(FailureCode.INVALID_INPUT, "Invalid/same document name")
        val value = observedFile(source, true); observedDirectory(parent, afterOwnDirectoryRead); checkReturnedParent(document(source.location), parent)
        if (value.flags and Doc.FLAG_SUPPORTS_RENAME == 0) unsupported("Provider has not advertised rename")
        if (observedChildren(parent.location, maxDirectoryEntries).any { it.rawName == rawName }) fail(FailureCode.CONFLICT, "Rename output name occupied")
        observedFile(source, true); observedDirectory(parent, true)
        var attempted = false
        val caller = currentCoroutineContext()
        try {
            val renamed = withContext(NonCancellable + Dispatchers.IO) {
                caller.ensureActive(); attempted = true
                val uri = DocumentsContract.renameDocument(resolver, Uri.parse(document(source.location).documentUri), rawName)
                    ?: fail(FailureCode.AMBIGUOUS_OUTCOME, "Provider rename returned no address")
                val actual = Location.Document(uri.toString(), document(source.location).grantUri)
                retain(actual); actual
            }
            val actual = query(renamed).entry; checkReturnedParent(renamed, parent)
            val names = observedChildren(parent.location, maxDirectoryEntries)
            if (actual.rawName != rawName || names.count { it.rawName == rawName } != 1 || names.singleOrNull { it.location == renamed }?.rawName != rawName)
                fail(FailureCode.AMBIGUOUS_OUTCOME, "Provider renamed to adjusted/duplicate namespace; returned URI retained")
            val parentAfter = query(document(parent.location)).entry
            if (parent.expected.evidence.objectToken != null && parentAfter.evidence.objectToken != parent.expected.evidence.objectToken)
                fail(FailureCode.AMBIGUOUS_OUTCOME, "Chosen parent changed after rename")
            observedResult(actual, parentAfter, listOf(ObservedPathCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_EFFECT, ObservedPathCheck.EXACT_PARENT_OBSERVATION,
                ObservedPathCheck.COMPLETE_BOUNDED_NAME_SCAN, ObservedPathCheck.ACTUAL_RETURNED_ADDRESS_AND_NAME, ObservedPathCheck.RENAME_ACKNOWLEDGED, ObservedPathCheck.READ_ACCESS_TIME_MAY_CHANGE))
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) { currentCoroutineContext().ensureActive(); if (attempted) fail(FailureCode.AMBIGUOUS_OUTCOME, "SAF rename outcome uncertain; no replay"); throw failure }
    }
    override suspend fun deleteObserved(source: ObservedPathSource, maxDirectoryEntries: Int): Outcome<ObservedPathMutationReceipt> = guarded(source.location, true) {
        val value = observedFile(source, true)
        require(maxDirectoryEntries in 1..100_000)
        val loc = document(source.location)
        val parent = (parent(source.location).get() as? ParentNavigation.Available)?.location
        if (parent == null && DocumentsContract.isTreeUri(Uri.parse(loc.grantUri))) unsupported("Provider cannot establish direct parent for bounded post-delete absence check")
        val parentBefore = parent?.let { query(document(it)).entry }
        if (value.flags and Doc.FLAG_SUPPORTS_DELETE == 0) unsupported("Provider has not advertised delete")
        var attempted = false
        val caller = currentCoroutineContext()
        try {
            val deleted = withContext(NonCancellable + Dispatchers.IO) { caller.ensureActive(); attempted = true; DocumentsContract.deleteDocument(resolver, Uri.parse(document(source.location).documentUri)) }
            if (!deleted) fail(FailureCode.AMBIGUOUS_OUTCOME, "Provider did not acknowledge deletion")
            // Query the bounded original parent: deleted children may no longer pass SAF
            // isChildDocument, so access-denied on the old URI is NOT absence proof.
            val parentAfter = if (parent != null) {
                if (observedChildren(parent, maxDirectoryEntries).any { it.location == source.location }) fail(FailureCode.AMBIGUOUS_OUTCOME, "Deleted document address remains listed")
                query(document(parent)).entry.also {
                    if (parentBefore!!.evidence.objectToken != null && it.evidence.objectToken != parentBefore.evidence.objectToken)
                        fail(FailureCode.AMBIGUOUS_OUTCOME, "Original parent changed after deletion")
                }
            } else {
                when (val after = inspect(source.location)) {
                    is Outcome.Success -> fail(FailureCode.AMBIGUOUS_OUTCOME, "Deleted single-grant address remains occupied")
                    is Outcome.Failed -> if (after.failure.code != FailureCode.NOT_FOUND) fail(FailureCode.AMBIGUOUS_OUTCOME, "Single-grant deletion absence unknown")
                }; null
            }
            observedResult(null, parentAfter, listOf(ObservedPathCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_EFFECT, ObservedPathCheck.DELETE_ACKNOWLEDGED,
                ObservedPathCheck.POST_DELETE_ADDRESS_ABSENT))
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) { currentCoroutineContext().ensureActive(); if (attempted) fail(FailureCode.AMBIGUOUS_OUTCOME, "SAF delete outcome uncertain; no replay"); throw failure }
    }

}
