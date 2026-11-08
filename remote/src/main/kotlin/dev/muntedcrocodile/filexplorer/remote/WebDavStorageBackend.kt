package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import okhttp3.Response
import java.net.URI
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64

/** Raw DAV facts, not a promise of immutable object identity or filesystem durability. */
data class WebDavProperties(val entry: DirectoryEntry, val strongETag: String?, val weakETag: String?, val resourceId: String?)

class WebDavStorageBackend(profiles: List<WebDavProfile>) : StorageBackend, AutoCloseable {
    override val id = "https-webdav-v1"
    private val profiles = profiles.associateBy { it.endpoint.id }
    private val transports: Map<EndpointId, DavTransport>
    init {
        require(this.profiles.size == profiles.size) { "Duplicate DAV endpoint ID" }
        val built = mutableMapOf<EndpointId, DavTransport>()
        try { profiles.forEach { built[it.endpoint.id] = DavTransport(it) } }
        catch (e: Exception) { built.values.forEach { it.close() }; throw IllegalArgumentException("Invalid DAV TLS profile") }
        transports = built.toMap()
    }
    override fun accepts(location: Location) = location is Location.Remote &&
        location.endpoint.protocol == RemoteProtocol.HTTPS_WEBDAV && profiles[location.endpoint.id]?.endpoint == location.endpoint
    private fun remote(location: Location): Location.Remote {
        if (!accepts(location)) davReject(FailureCode.INVALID_INPUT, "Unregistered DAV endpoint")
        val loc = location as Location.Remote
        DavPaths.url(profiles.getValue(loc.endpoint.id), loc.path.value)
        return loc
    }
    private fun request(loc: Location.Remote, method: String, headers: Map<String, String> = emptyMap(), data: ByteArray? = null) =
        transports.getValue(loc.endpoint.id).request(loc, method, headers, data)
    private val xml = ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
        "<d:propfind xmlns:d=\"DAV:\"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/>" +
        "<d:getetag/><d:creationdate/><d:resource-id/></d:prop></d:propfind>").toByteArray(Charsets.UTF_8)
    private fun encoded(value: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))
    private fun scope(loc: Location.Remote) = encoded(loc.endpoint.id.value + "\u0000" + DavPaths.url(profiles.getValue(loc.endpoint.id), loc.path.value))
    private fun strong(tag: String): Boolean = tag.length >= 2 && tag.first() == '"' && tag.last() == '"' &&
        tag.substring(1, tag.length - 1).all { it.code in 33..126 && it != '"' }
    private fun revision(loc: Location.Remote, tag: String) = "dav-etag-v1:${scope(loc)}:${encoded(tag)}"
    private fun expectedTag(loc: Location.Remote, expected: ObjectEvidence): String {
        val prefix = "dav-etag-v1:${scope(loc)}:"
        val token = expected.revisionToken ?: davReject(FailureCode.UNSUPPORTED, "DAV strong representation validator unavailable")
        if (!token.startsWith(prefix)) davReject(FailureCode.INVALID_INPUT, "DAV revision belongs to another address or issuer")
        val tag = try { Base64.getUrlDecoder().decode(token.removePrefix(prefix)).toString(Charsets.UTF_8) }
        catch (_: Exception) { davReject(FailureCode.INVALID_INPUT, "Invalid DAV revision") }
        if (!strong(tag)) davReject(FailureCode.UNSUPPORTED, "DAV revision is not a strong ETag")
        return tag
    }
    private fun facts(loc: Location.Remote, result: DavResponse): WebDavProperties {
        result.status?.let { if (it !in 200..299) davReject(when (it) {
            401, 403 -> FailureCode.DENIED; 404, 410 -> FailureCode.NOT_FOUND; else -> FailureCode.IO
        }, "DAV multistatus member failed (HTTP $it)") }
        val props = result.properties
        val collection = props["resourcetype"]?.collection ?: davReject(FailureCode.IO, "DAV omitted successful resource type")
        val size = props["getcontentlength"]?.text?.let {
            if (!it.matches(Regex("[0-9]+"))) davReject(FailureCode.IO, "DAV returned invalid content length")
            it.toLongOrNull() ?: davReject(FailureCode.IO, "DAV content length exceeds signed 64-bit range")
        }
        val modified = props["getlastmodified"]?.text?.let { runCatching { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }.getOrNull() }
        val created = props["creationdate"]?.text?.let { runCatching { Instant.parse(it) }.getOrNull() }
        val etag = props["getetag"]?.text
        val strong = etag?.takeIf { strong(it) }
        val weak = etag?.takeIf { it.startsWith("W/") && strong(it.removePrefix("W/")) }
        val resource = props["resource-id"]?.text?.let { value ->
            val uri = runCatching { URI(value) }.getOrNull()
            if (value.length > 4096 || uri == null || !uri.isAbsolute || uri.rawUserInfo != null || uri.rawFragment != null || uri.rawQuery != null)
                davReject(FailureCode.IO, "DAV resource-id is not an absolute non-secret identifier")
            value
        }
        val sizeMetadata: Metadata<Long> = size?.let { Metadata.Reported(it) } ?: unknown()
        val modifiedMetadata: Metadata<Instant> = modified?.let { Metadata.Reported(it) } ?: unknown()
        val entry = DirectoryEntry(loc, DavPaths.rawName(loc.path.value), EntryMetadata(
            type = if (collection) Metadata.Reported(EntryType.DIRECTORY) else Metadata.Synthetic(EntryType.REGULAR_FILE, "DAV non-collection representation; POSIX type not reported"),
            sizeBytes = sizeMetadata, modified = modifiedMetadata, created = created?.let { Metadata.Reported(it) } ?: unknown(),
        ), ObjectEvidence(resource?.let { "dav-resource-id-v1:${encoded(loc.endpoint.id.value + "\u0000" + loc.endpoint.host + ":" + loc.endpoint.port)}:${encoded(it)}" },
            strong?.let { revision(loc, it) }, sizeMetadata, modifiedMetadata))
        return WebDavProperties(entry, strong, weak, resource)
    }
    private fun xmlResponse(response: Response) {
        val contentType = response.body.contentType()
        if (contentType == null || contentType.subtype !in setOf("xml", "dav+xml") && !contentType.subtype.endsWith("+xml"))
            davReject(FailureCode.IO, "DAV multistatus is not XML")
        if (response.header("Content-Encoding")?.lowercase()?.let { it != "identity" } == true)
            davReject(FailureCode.UNSUPPORTED, "DAV encoded representations are not supported")
    }
    private suspend fun propfind(loc: Location.Remote, depth: Int, emit: suspend (Location.Remote, DavResponse) -> Unit) = coroutineScope {
        val profile = profiles.getValue(loc.endpoint.id)
        val call = request(loc, "PROPFIND", mapOf("Depth" to depth.toString(), "Content-Type" to "application/xml; charset=utf-8"), xml)
        try {
            val response = call.execute()
            davStatus(response, expected = setOf(207)); xmlResponse(response)
            val events = Channel<DavResponse>(1)
            val parser = launch {
                try {
                    call.io {
                        DavXml.parse(response.body.byteStream(), profile.maxXmlBytes, profile.maxResponses) {
                            events.trySendBlocking(it).getOrThrow()
                        }
                    }
                    events.close()
                } catch (e: Exception) { events.close(e) }
            }
            try {
                for (event in events) emit(DavPaths.href(profile, loc, event.href), event)
                parser.join()
            } finally { events.cancel(); call.close(); parser.cancelAndJoin() }
        } finally { call.close() }
    }
    private suspend fun properties(loc: Location.Remote): WebDavProperties {
        var value: WebDavProperties? = null
        propfind(loc, 0) { address, response ->
            if (!DavPaths.samePath(address.path.value, loc.path.value) || value != null)
                davReject(FailureCode.IO, "DAV Depth:0 returned an unexpected or duplicate resource")
            value = facts(loc, response)
        }
        return value ?: davReject(FailureCode.IO, "DAV Depth:0 omitted requested resource")
    }
    suspend fun discover(location: Location): Outcome<WebDavProperties> = davOutcome(location) { properties(remote(location)) }
    override suspend fun inspect(location: Location) = davOutcome(location) { properties(remote(location)).entry }
    override suspend fun parent(location: Location) = davOutcome(location) {
        val loc = remote(location); val profile = profiles.getValue(loc.endpoint.id)
        properties(loc)
        if (DavPaths.components(loc.path.value) == DavPaths.components(profile.rootPath.value))
            ParentNavigation.Boundary(BoundaryKind.ENDPOINT_ROOT, "DAV profile collection root")
        else ParentNavigation.Available(loc.copy(path = AbsolutePath(loc.path.value.trimEnd('/').substringBeforeLast('/') + "/")))
    }
    override suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit): Outcome<Unit> {
        val result = davOutcome(location) {
            val loc = remote(location)
            if (!loc.path.value.endsWith('/')) davReject(FailureCode.INVALID_INPUT, "DAV collection address requires trailing slash")
            var self = false
            val seen = mutableSetOf<String>()
            val batch = ArrayList<DirectoryEntry>(128)
            propfind(loc, 1) { address, response ->
                if (!seen.add(DavPaths.components(address.path.value).joinToString("\u0000") + address.path.value.endsWith('/')))
                    davReject(FailureCode.IO, "DAV returned duplicate href")
                val value = facts(address, response)
                if (DavPaths.samePath(address.path.value, loc.path.value)) {
                    if (value.entry.metadata.type.valueOrNull() != EntryType.DIRECTORY) davReject(FailureCode.UNSUPPORTED, "DAV resource is not a collection")
                    self = true
                } else {
                    val parent = DavPaths.components(loc.path.value)
                    val child = DavPaths.components(address.path.value)
                    if (child.size != parent.size + 1 || child.take(parent.size) != parent)
                        davReject(FailureCode.IO, "DAV Depth:1 returned a non-child address")
                    batch.add(value.entry)
                    if (batch.size == 128) { emit(ListingEvent.Entries(batch.toList())); batch.clear() }
                }
            }
            if (batch.isNotEmpty()) emit(ListingEvent.Entries(batch.toList()))
            if (!self) davReject(FailureCode.IO, "DAV listing omitted collection response")
            emit(ListingEvent.Totals(Metadata.Unknown(UnknownReason.UNSUPPORTED)))
        }
        if (result is Outcome.Failed) emit(ListingEvent.Incomplete(result.failure))
        return result
    }
    override suspend fun capabilities(location: Location) = davOutcome(location) {
        val loc = remote(location); val value = properties(loc)
        val caps = Capability.entries.associateWith<Capability, CapabilitySupport> {
            CapabilitySupport.Unavailable("DAV identity/durability or operation guarantee unavailable")
        }.toMutableMap()
        val call = request(loc, "OPTIONS")
        val methods = try {
            val response = call.execute(); davStatus(response, expected = setOf(200, 204))
            response.headers.values("Allow").flatMap { it.split(',') }.map { it.trim().uppercase() }.toSet()
        } finally { call.close() }
        if (value.entry.metadata.type.valueOrNull() == EntryType.DIRECTORY) {
            caps[Capability.LIST] = CapabilitySupport.RequiresAuthorization("PROPFIND Depth:1 must be authorized")
            if ("PUT" in methods) caps[Capability.CREATE_FILE] = CapabilitySupport.RequiresAuthorization("Server must honor exclusive PUT precondition and authorize creation")
            if ("MKCOL" in methods) caps[Capability.CREATE_DIRECTORY] = CapabilitySupport.RequiresAuthorization("Server must authorize no-replace MKCOL")
        } else {
            if ("GET" in methods) caps[Capability.READ] = CapabilitySupport.RequiresAuthorization("Server must authorize GET")
            if (value.strongETag != null) caps[Capability.SEEK_READ] = CapabilitySupport.RequiresAuthorization("GET must honor If-Match and Range with validated 206")
        }
        LocationCapabilities(caps)
    }
    private fun checkExpected(loc: Location.Remote, actual: WebDavProperties, expected: ObjectEvidence): String {
        if ((expected.sizeBytes.valueOrNull() != null && actual.entry.evidence.sizeBytes.valueOrNull() != expected.sizeBytes.valueOrNull()) ||
            (expected.modified.valueOrNull() != null && actual.entry.evidence.modified.valueOrNull() != expected.modified.valueOrNull()))
            davReject(FailureCode.CHANGED, "DAV reported source facts changed")
        if (expected.objectToken != null && actual.entry.evidence.objectToken != expected.objectToken)
            davReject(if (actual.entry.evidence.objectToken == null) FailureCode.UNSUPPORTED else FailureCode.CHANGED, "DAV resource identity cannot be revalidated")
        val tag = expectedTag(loc, expected)
        if (actual.strongETag != tag) davReject(FailureCode.CHANGED, "DAV strong representation validator changed")
        return tag
    }
    override suspend fun openRead(location: Location, expected: ObjectEvidence?, offset: Long): Outcome<ContentReader> = davOutcome(location) {
        val loc = remote(location)
        if (offset < 0) davReject(FailureCode.INVALID_INPUT, "Negative DAV offset")
        val current = properties(loc)
        if (current.entry.metadata.type.valueOrNull() == EntryType.DIRECTORY) davReject(FailureCode.UNSUPPORTED, "DAV collection has no byte reader")
        val tag = if (expected != null) checkExpected(loc, current, expected) else if (offset > 0)
            current.strongETag ?: davReject(FailureCode.UNSUPPORTED, "DAV range requires strong representation evidence") else null
        val headers = mutableMapOf<String, String>()
        if (tag != null) headers["If-Match"] = tag
        if (offset > 0) headers["Range"] = "bytes=$offset-"
        val call = request(loc, "GET", headers)
        try {
            val response = call.execute()
            if (offset > 0 && response.code == 200) davReject(FailureCode.UNSUPPORTED, "DAV ignored range; restart unfinished read from zero explicitly")
            davStatus(response, expected = setOf(if (offset > 0) 206 else 200))
            if (response.header("Content-Encoding")?.lowercase()?.let { it != "identity" } == true)
                davReject(FailureCode.UNSUPPORTED, "Encoded DAV byte ranges are not supported")
            if (tag != null && response.header("ETag") != tag) davReject(FailureCode.CHANGED, "DAV response did not preserve the strong ETag")
            val body = response.body
            val length = if (offset > 0) {
                val match = Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)").matchEntire(response.header("Content-Range") ?: "")
                    ?: davReject(FailureCode.IO, "DAV range response omitted valid Content-Range")
                val first = match.groupValues[1].toLongOrNull(); val last = match.groupValues[2].toLongOrNull(); val total = match.groupValues[3].toLongOrNull()
                if (first == null || first != offset || last == null || total == null || last < first || last != total - 1 || total <= offset ||
                    (current.entry.evidence.sizeBytes.valueOrNull() != null && total != current.entry.evidence.sizeBytes.valueOrNull()))
                    davReject(FailureCode.CHANGED, "DAV returned inconsistent range/object bounds")
                val count = total - offset
                if (body.contentLength() >= 0 && body.contentLength() != count) davReject(FailureCode.IO, "DAV range length mismatch")
                count
            } else {
                val size = body.contentLength()
                val observedSize = if (tag != null) current.entry.evidence.sizeBytes.valueOrNull() else null
                if (observedSize != null && size >= 0 && size != observedSize)
                    davReject(FailureCode.CHANGED, "DAV response length differs from expected representation")
                // Chunked framing still needs byte-count validation against strong-tag-bound facts.
                observedSize ?: size
            }
            val input = body.byteStream()
            object : ContentReader {
                private var consumed = 0L
                @Volatile private var closed = false
                override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    checkBounds(buffer, offset, length); check(!closed) { "DAV reader closed" }
                    currentCoroutineContext().ensureActive()
                    if (length == 0) return 0
                    return call.io {
                        val count = input.read(buffer, offset, minOf(length, 32768))
                        if (count == 0) davReject(FailureCode.IO, "DAV read made no progress")
                        if (count < 0 && objectLengthMismatch()) davReject(FailureCode.IO, "DAV response ended before declared length")
                        if (count > 0) { consumed = Math.addExact(consumed, count.toLong()); if (lengthExpected >= 0 && consumed > lengthExpected) davReject(FailureCode.IO, "DAV response exceeded declared length") }
                        count
                    }
                }
                private val lengthExpected = length
                private fun objectLengthMismatch() = lengthExpected >= 0 && consumed != lengthExpected
                @Synchronized override fun close() { if (!closed) { closed = true; call.close() } }
            }
        } catch (e: Exception) { call.close(); throw e }
    }
    override suspend fun create(parent: Location, rawName: String, kind: CreationKind) = davOutcome(parent, true) {
        val loc = remote(parent)
        if (!loc.path.value.endsWith('/')) davReject(FailureCode.INVALID_INPUT, "DAV parent must be a collection address")
        if (properties(loc).entry.metadata.type.valueOrNull() != EntryType.DIRECTORY) davReject(FailureCode.UNSUPPORTED, "DAV parent is not a collection")
        val target = loc.copy(path = AbsolutePath(loc.path.value + DavPaths.encode(rawName) + if (kind == CreationKind.DIRECTORY) "/" else ""))
        val call = request(target, if (kind == CreationKind.DIRECTORY) "MKCOL" else "PUT", mapOf("If-None-Match" to "*"),
            if (kind == CreationKind.EMPTY_FILE) byteArrayOf() else null)
        try {
            val response = call.execute(true)
            if (response.code == 412) davReject(FailureCode.CONFLICT, "DAV exclusive create found existing resource")
            davStatus(response, true, setOf(201))
        } finally { call.close() }
        try { properties(target).entry }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { davReject(FailureCode.AMBIGUOUS_OUTCOME, "DAV created resource may exist; reconcile parent") }
    }
    private fun <T> refused(location: Location): Outcome<T> = try {
        // Even unavailable operations must not reflect an invalid URI's query/userinfo.
        val validated = remote(location)
        Outcome.Failed(Failure(FailureCode.UNSUPPORTED,
            "DAV stage/output or identity-conditioned mutation is not implemented; ETag alone is not object identity", validated))
    } catch (e: Exception) {
        Outcome.Failed(davFailure(e, false).copy(location = null))
    }
    override suspend fun stage(parent: Location, operationId: String): Outcome<StagedObject> = refused(parent)
    override suspend fun openWrite(stage: StagedObject, resume: ResumePoint?): Outcome<ContentWriter> = refused(stage.location)
    override suspend fun rename(source: SourceObject, parent: Location, rawName: String, destination: DestinationExpectation, guarantee: MutationGuarantee): Outcome<MutationReceipt> = refused(source.location)
    override suspend fun publish(stage: StagedObject, expected: ObjectEvidence, parent: Location, rawName: String, destination: DestinationExpectation, guarantee: MutationGuarantee): Outcome<MutationReceipt> = refused(stage.location)
    override suspend fun delete(source: SourceObject, guarantee: MutationGuarantee): Outcome<MutationReceipt> = refused(source.location)
    override suspend fun setMode(source: SourceObject, mode: PosixMode): Outcome<DirectoryEntry> = refused(source.location)
    override suspend fun setOwner(source: SourceObject, uid: Int?, gid: Int?): Outcome<DirectoryEntry> = refused(source.location)
    override suspend fun setModified(source: SourceObject, time: Instant): Outcome<DirectoryEntry> = refused(source.location)
    override suspend fun createLink(parent: Location, rawName: String, target: LinkTarget, guarantee: MutationGuarantee): Outcome<DirectoryEntry> = refused(parent)
    override fun close() { transports.values.forEach { it.close() } }
}
