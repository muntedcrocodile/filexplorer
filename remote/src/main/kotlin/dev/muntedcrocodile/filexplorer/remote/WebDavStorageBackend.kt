package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

class WebDavStorageBackend private constructor(profiles: List<WebDavProfile>, private val observedLimits: ObservedRemoteLimits,
    private val canonical: Boolean, private val canonicalTests: CanonicalRequestFactory? = null,
    private val readPublication:CanonicalReadIndex.Hooks=CanonicalReadIndex.Hooks()) : StorageBackend, AutoCloseable, OwnedIoInspection, CanonicalRemoteIoInspection {
    constructor(profiles: List<WebDavProfile>, observedLimits: ObservedRemoteLimits = ObservedRemoteLimits()):this(profiles,observedLimits,false)
    companion object {
        fun configuredCanonical(profiles: List<WebDavProfile>, observedLimits: ObservedRemoteLimits = ObservedRemoteLimits()) = WebDavStorageBackend(profiles,observedLimits,true)
        internal fun canonicalForTests(profiles:List<WebDavProfile>,requests:CanonicalRequestFactory,readPublication:CanonicalReadIndex.Hooks=CanonicalReadIndex.Hooks())=WebDavStorageBackend(profiles,ObservedRemoteLimits(),true,requests,readPublication)
    }
    /** Null in production. Scripted responses prove no authentication/protocol success. */
    internal fun interface CanonicalRequestFactory {
        fun create(profile:WebDavProfile,location:Location.Remote,method:String,headers:Map<String,String>,data:ByteArray?,body:okhttp3.RequestBody?):DavOwnedTransport
    }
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
    private fun request(loc: Location.Remote, method: String, headers: Map<String, String> = emptyMap(), data: ByteArray? = null): DavCall {
        if(canonical)davReject(FailureCode.UNSUPPORTED,"Canonical DAV never falls back to legacy request IO")
        return transports.getValue(loc.endpoint.id).request(loc, method, headers, data)
    }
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
        if(canonical)return@coroutineScope canonicalPropfind(loc,depth,emit)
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
        val methods = if(canonical)canonicalOptions(loc)else {
        val call = request(loc, "OPTIONS")
        try {
            val response = call.execute(); davStatus(response, expected = setOf(200, 204))
            response.headers.values("Allow").flatMap { it.split(',') }.map { it.trim().uppercase() }.toSet()
        } finally { call.close() }
        }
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
        if(canonical)return@davOutcome canonicalRead(loc,expected,offset)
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
        if(canonical)return@davOutcome canonicalCreate(loc,rawName,kind)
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
    private val ownedIo = OwnedIoRegistry(id, maxWriters = observedLimits.maxLiveWriters)
    private fun canonicalStreamFailure(error:Throwable):Throwable=when(error){
        is CanonicalIoException->WebDavIoException(error.failure)
        is SftpIoException->WebDavIoException(error.failure)
        else->error
    }
    private val canonicalIo = CanonicalIoOwners(id, ownedIo)
    private val canonicalLock = Any()
    private var canonicalClosed = false
    private val canonicalReads=CanonicalReadIndex(id,readPublication)
    private val canonicalWriters=java.util.IdentityHashMap<ObservedPathStreamWriter,Unit>()
    private val canonicalClosing=Mutex()
    private var canonicalCloseFailure:Failure?=null
    private fun retainCanonicalCloseFailure(failure:Failure){synchronized(canonicalLock){if(canonicalCloseFailure==null)canonicalCloseFailure=failure}}
    private fun signalCanonical(action:()->Unit){try{action()}catch(_:Throwable){retainCanonicalCloseFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual DAV stop signal remains unconfirmed"))}}

    private val canonicalOwners = java.util.IdentityHashMap<CanonicalIoOwner, Unit>()
    override fun inspectCanonicalIo(limit: Int) = canonicalIo.inspectCanonicalIo(limit)
    fun bindJobEffects(member:JobEffectBackendMember):Outcome<Unit>{
        if(!canonical)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Only canonical DAV supports original job effect custody"))
        synchronized(canonicalLock){if(canonicalClosed)return Outcome.Failed(Failure(FailureCode.DISCONNECTED,"DAV backend closed"))}
        return canonicalIo.bindJobEffects(this,member)
    }
    private data class CanonicalDav(val owner: CanonicalIoOwner, val lease: DavBackendLease)
    private suspend fun canonicalSession(request: CanonicalIoRequest,retain:(CanonicalDav)->Unit={}): CanonicalDav =
        try{canonicalSessionCaptured(request,canonicalIo.captureJobUse(this),retain)}
        catch(error:CanonicalIoException){throw WebDavIoException(error.failure)}
    private fun retainCanonicalOwner(actual:CanonicalIoOwner){
        val stop=synchronized(canonicalLock){canonicalOwners[actual]=Unit;canonicalClosed}
        if(stop)actual.signalClose()
    }
    private fun releaseUntouchedCanonicalOwner(actual:CanonicalIoOwner){synchronized(canonicalLock){canonicalOwners.remove(actual)}}
    private suspend fun canonicalSessionCaptured(request:CanonicalIoRequest,originalUse:CanonicalJobUse?,retain:(CanonicalDav)->Unit={}):CanonicalDav{
        synchronized(canonicalLock) {
            if(canonicalClosed) davReject(FailureCode.DISCONNECTED, "Canonical DAV backend closed")
        }
        val owner=when(val reserved=canonicalIo.reserve(request,originalUse,::retainCanonicalOwner,::releaseUntouchedCanonicalOwner)){
            is Outcome.Failed->throw WebDavIoException(reserved.failure)
            is Outcome.Success->reserved.value
        }
        try {
            return owner.call {
                val held = acquire({ lease(request.operation, attribution=request.location, operationId=request.operationId) },
                    { closeLease(it) }, { it.abort() })
                CanonicalDav(owner, held).also(retain)
            }
        } catch(primary: Throwable) { retireCanonical(owner, primary); throw primary }
    }
    private suspend fun retireCanonical(owner: CanonicalIoOwner, primary: Throwable? = null) {
        when(val retired=canonicalIo.retire(owner)) {
            is Outcome.Success -> synchronized(canonicalLock) { canonicalOwners.remove(owner) }
            is Outcome.Failed -> if(primary == null) throw WebDavIoException(retired.failure)
                else primary.addSuppressed(ContentCloseException(retired.failure))
        }
    }
    private suspend fun <T> canonicalUse(request: CanonicalIoRequest, block: suspend(CanonicalDav)->T):T {
        val actual=canonicalSession(request);var primary:Throwable?=null
        try{return block(actual)}catch(error:Throwable){val safe=canonicalStreamFailure(error);primary=safe;throw safe}
        finally{retireCanonical(actual.owner,primary)}
    }
    /** The actual parser is retained under the canonical producer; the suspending
     * consumer stays in the ORIGINAL caller scope so backpressure can be cancelled.
     * Cancellation unblocks the channel and revokes transport before parser joining. */
    private suspend fun canonicalPropfind(loc:Location.Remote,depth:Int,emit:suspend(Location.Remote,DavResponse)->Unit) =
        canonicalUse(CanonicalIoRequest(if(depth==1)CanonicalIoKind.LIST else CanonicalIoKind.PROPERTIES,loc)){session->
            coroutineScope {
                val profile=profiles.getValue(loc.endpoint.id);val events=Channel<DavResponse>(1)
                val parser=launch {
                    try {
                        session.owner.call {
                            val budget=ObservedRemoteBudget(observedLimits);budget.metadata()
                            val actual=ownedRequest(session.lease,loc,"PROPFIND",mapOf("Depth" to depth.toString(),"Content-Type" to "application/xml; charset=utf-8"),xml)
                            val response=actual.execute();davStatus(response,expected=setOf(207));xmlResponse(response)
                            actual.io{DavXml.parse(it.body.byteStream(),profile.maxXmlBytes,profile.maxResponses){event->events.trySendBlocking(event).getOrThrow()}}
                        }
                        events.close()
                    } catch(error:Throwable) { events.close(error) }
                }
                try{for(event in events)emit(DavPaths.href(profile,loc,event.href),event);parser.join()}
                finally{events.cancel();session.lease.abort();withContext(NonCancellable){parser.cancelAndJoin()}}
            }
        }
    private suspend fun canonicalOptions(loc:Location.Remote):Set<String> =
        canonicalUse(CanonicalIoRequest(CanonicalIoKind.CAPABILITIES,loc)){session->session.owner.call{
            val actual=ownedRequest(session.lease,loc,"OPTIONS");val response=actual.execute();davStatus(response,expected=setOf(200,204))
            response.headers.values("Allow").flatMap{it.split(',')}.map{it.trim().uppercase()}.toSet()
        }}
    private suspend fun canonicalRead(loc:Location.Remote,expected:ObjectEvidence?,offset:Long):ContentReader {
        if(offset<0)davReject(FailureCode.INVALID_INPUT,"Negative DAV offset")
        val session=canonicalSession(CanonicalIoRequest(CanonicalIoKind.READ,loc,expected,offset))
        try{
            val responseAndLength=session.owner.call {
                val current=propertiesOwned(loc,session.lease,ObservedRemoteBudget(observedLimits))
                if(current.entry.metadata.type.valueOrNull()==EntryType.DIRECTORY)davReject(FailureCode.UNSUPPORTED,"DAV collection has no byte reader")
                val tag=if(expected!=null)checkExpected(loc,current,expected)else if(offset>0)
                    current.strongETag?:davReject(FailureCode.UNSUPPORTED,"DAV range requires strong representation evidence")else null
                val headers=mutableMapOf<String,String>();if(tag!=null)headers["If-Match"]=tag;if(offset>0)headers["Range"]="bytes=$offset-"
                val actual=ownedRequest(session.lease,loc,"GET",headers);val response=actual.execute()
                if(offset>0&&response.code==200)davReject(FailureCode.UNSUPPORTED,"DAV ignored range; no resume inferred")
                davStatus(response,expected=setOf(if(offset>0)206 else 200))
                if(response.header("Content-Encoding")?.lowercase()?.let{it!="identity"}==true)davReject(FailureCode.UNSUPPORTED,"Encoded DAV byte ranges unsupported")
                if(tag!=null&&response.header("ETag")!=tag)davReject(FailureCode.CHANGED,"DAV response changed original strong ETag")
                val length=if(offset>0){
                    val match=Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)").matchEntire(response.header("Content-Range")?:"")?:davReject(FailureCode.IO,"DAV range omitted valid Content-Range")
                    val first=match.groupValues[1].toLongOrNull();val last=match.groupValues[2].toLongOrNull();val total=match.groupValues[3].toLongOrNull()
                    if(first==null||first!=offset||last==null||total==null||last<first||last!=total-1||total<=offset||
                        (current.entry.evidence.sizeBytes.valueOrNull()!=null&&total!=current.entry.evidence.sizeBytes.valueOrNull()))davReject(FailureCode.CHANGED,"DAV returned inconsistent range/object bounds")
                    val count=total-offset;if(response.body.contentLength()>=0&&response.body.contentLength()!=count)davReject(FailureCode.IO,"DAV range length mismatch");count
                }else{
                    val size=response.body.contentLength();val observed=if(tag!=null)current.entry.evidence.sizeBytes.valueOrNull()else null
                    if(observed!=null&&size>=0&&size!=observed)davReject(FailureCode.CHANGED,"DAV response length differs from original representation")
                    observed?:size
                }
                actual to length
            }
            val actual=responseAndLength.first;val length=responseAndLength.second;var consumed=0L
            return CanonicalReader(canonicalIo,session.owner,observedLimits,{synchronized(canonicalLock){canonicalOwners.remove(session.owner)}},classify=::canonicalStreamFailure){buffer,allowed->
                actual.io{response->
                    val n=response.body.byteStream().read(buffer,0,allowed)
                    if(n>0){consumed=Math.addExact(consumed,n.toLong());if(length>=0&&consumed>length)davReject(FailureCode.IO,"DAV exceeded original response length")}
                    if(n == -1&&length>=0&&consumed!=length)davReject(FailureCode.IO,"DAV truncated original response")
                    n
                }
            }
        }catch(primary:Throwable){retireCanonical(session.owner,primary);throw primary}
    }
    private suspend fun canonicalCreate(loc:Location.Remote,rawName:String,kind:CreationKind):DirectoryEntry {
        if(!loc.path.value.endsWith('/'))davReject(FailureCode.INVALID_INPUT,"DAV parent must be a collection")
        val target=loc.copy(path=AbsolutePath(loc.path.value+DavPaths.encode(rawName)+if(kind==CreationKind.DIRECTORY)"/" else ""))
        return canonicalUse(CanonicalIoRequest(CanonicalIoKind.CREATE,loc,rawName=rawName,creationKind=kind)){session->
            session.owner.call {
                val actual=ownedRequest(session.lease,target,if(kind==CreationKind.DIRECTORY)"MKCOL" else "PUT",mapOf("If-None-Match" to "*"),if(kind==CreationKind.EMPTY_FILE)byteArrayOf()else null)
                val response=actual.execute{known->if(known.code==201){returnedAddress(target)};Unit}
                if(response.code==412)davReject(FailureCode.CONFLICT,"DAV exclusive create found existing resource")
                davStatus(response,true,setOf(201))
                session.lease.retire(actual) // SAME actual typed close before another metadata request
                try{propertiesOwned(target,session.lease,ObservedRemoteBudget(observedLimits)).entry}
                catch(cancel:CancellationException){throw cancel}
                catch(_:Exception){davReject(FailureCode.AMBIGUOUS_OUTCOME,"DAV actual created resource retained; reconcile parent")}
            }
        }
    }

    private val leaseLock = canonicalLock // SAME stopped-admission gate; construction/IO stays outside.
    private val leases = java.util.IdentityHashMap<DavBackendLease, Unit>()
    private var ownedClosed = false
    override fun inspectOwnedIo(limit: Int) = if(canonical)canonicalReads.inspect(ownedIo,limit)else ownedIo.inspectOwnedIo(limit)
    private fun lease(kind: OwnedIoOperation, source: ObservedPathSource? = null, parent: ObservedPathDirectory? = null,
        attribution: Location? = source?.location, operationId: String? = null): DavBackendLease = synchronized(leaseLock) {
        if (ownedClosed) davReject(FailureCode.DISCONNECTED, "DAV backend closed")
        DavBackendLease(ownedIo, id, kind, source, parent, attribution, operationId).also { leases[it] = Unit }
    }
    private suspend fun closeLease(held: DavBackendLease) { held.close(); synchronized(leaseLock) { leases.remove(held) } }
    private fun ownedRequest(held: DavBackendLease, loc: Location.Remote, method: String, headers: Map<String, String> = emptyMap(),
        data: ByteArray? = null, body: okhttp3.RequestBody? = null): DavOwnedTransport {
        if (DavPaths.components(loc.path.value).size > observedLimits.maxComponents) davReject(FailureCode.UNSUPPORTED, "Owned DAV component budget exhausted")
        return held.adopt(canonicalTests?.create(profiles.getValue(loc.endpoint.id),loc,method,headers,data,body) ?: transports.getValue(loc.endpoint.id).ownedRequest(loc, method, headers, data, body))
    }
    private suspend fun <T> observedDavOutcome(location: Location?, action: suspend () -> T): Outcome<T> = davOutcome(location) {
        try { action() } catch (error: SftpIoException) { throw WebDavIoException(error.failure) }
    }
    private suspend fun propfindOwned(loc: Location.Remote, depth: Int, held: DavBackendLease, budget: ObservedRemoteBudget,
        emit: (Location.Remote, DavResponse) -> Unit) {
        budget.metadata()
        val actual = ownedRequest(held, loc, "PROPFIND", mapOf("Depth" to depth.toString(), "Content-Type" to "application/xml; charset=utf-8"), xml)
        var primary: Throwable? = null
        try {
            val response = actual.execute(); davStatus(response, expected = setOf(207)); xmlResponse(response)
            val profile = profiles.getValue(loc.endpoint.id)
            actual.io { DavXml.parse(it.body.byteStream(), profile.maxXmlBytes, profile.maxResponses) { event -> emit(DavPaths.href(profile, loc, event.href), event) } }
        } catch (error: Throwable) { primary = error; throw error }
        finally { try { held.retire(actual) } catch (close: Throwable) { if (primary == null) throw close else primary.addSuppressed(IllegalStateException("Owned DAV retirement unconfirmed")) } }
    }
    private suspend fun propertiesOwned(loc: Location.Remote, held: DavBackendLease, budget: ObservedRemoteBudget): WebDavProperties {
        var value: WebDavProperties? = null
        propfindOwned(loc, 0, held, budget) { address, response ->
            if (!DavPaths.samePath(address.path.value, loc.path.value) || value != null) davReject(FailureCode.IO, "Owned DAV Depth:0 unexpected/duplicate resource")
            value = facts(loc, response)
        }
        return value ?: davReject(FailureCode.IO, "Owned DAV Depth:0 omitted requested resource")
    }
    private suspend fun namesOwned(loc: Location.Remote, held: DavBackendLease, budget: ObservedRemoteBudget, max: Int): Set<String> {
        val seen = HashSet<String>(); val names = HashSet<String>(); var self = false
        propfindOwned(loc, 1, held, budget) { address, response ->
            if (!seen.add(DavPaths.components(address.path.value).joinToString("\u0000") + address.path.value.endsWith('/'))) davReject(FailureCode.IO, "Owned DAV duplicate href")
            val value = facts(address, response)
            if (DavPaths.samePath(address.path.value, loc.path.value)) {
                if (value.entry.metadata.type != Metadata.Reported(EntryType.DIRECTORY)) davReject(FailureCode.UNSUPPORTED, "Owned DAV parent is not collection")
                self = true
            } else {
                val parent = DavPaths.components(loc.path.value); val child = DavPaths.components(address.path.value)
                if (child.size != parent.size + 1 || child.take(parent.size) != parent) davReject(FailureCode.IO, "Owned DAV Depth:1 non-child")
                if (!names.add(value.entry.rawName) || names.size > max) davReject(FailureCode.UNSUPPORTED, "Owned DAV complete name scan duplicate/over budget")
            }
        }
        if (!self) davReject(FailureCode.IO, "Owned DAV scan omitted parent")
        return names
    }
    override fun observedPathInterpretations() = setOf(ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION)
    override fun observedPathCapabilities() = setOf(ObservedPathVerb.READ, ObservedPathVerb.READ_OWNED, ObservedPathVerb.CREATE_FILE_STREAM)
    private val observedKind = ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION
    private fun checkObservedDav(actual: WebDavProperties, source: ObservedPathSource, afterRead: Boolean = false) {
        observedKind(source, observedKind)
        observedPathMismatch(actual.entry, source, afterRead)?.let { throw WebDavIoException(it) }
        if (actual.entry.metadata.type.valueOrNull() != EntryType.REGULAR_FILE) davReject(FailureCode.UNSUPPORTED, "DAV collection is not an eligible representation")
    }
    override suspend fun inspectObservedFile(source: ObservedPathSource, afterOwnRead: Boolean) = observedDavOutcome(source.location) {
        observedKind(source, observedKind); val loc = remote(source.location); val held = lease(OwnedIoOperation.OTHER, source)
        var primary: Throwable? = null
        try { propertiesOwned(loc, held, ObservedRemoteBudget(observedLimits)).also { checkObservedDav(it, source, afterOwnRead) }.entry }
        catch (error: Throwable) { primary = error; throw error }
        finally { try { closeLease(held) } catch (close: Throwable) { if (primary == null) throw close else primary.addSuppressed(IllegalStateException("Owned DAV inspection retirement unconfirmed")) } }
    }
    private fun checkGet(response: Response, loc: Location.Remote, source: ObservedPathSource): Long {
        davStatus(response, expected = setOf(200))
        if (response.header("Content-Encoding")?.lowercase()?.let { it != "identity" } == true) davReject(FailureCode.UNSUPPORTED, "Encoded observed DAV representation refused")
        source.expected.evidence.revisionToken?.let { if (response.header("ETag") != expectedTag(loc, source.expected.evidence)) davReject(FailureCode.CHANGED, "DAV lost original representation validator") }
        val expected = source.expected.evidence.sizeBytes.valueOrNull() ?: source.expected.metadata.sizeBytes.valueOrNull()
        val declared = response.body.contentLength()
        if (declared > observedLimits.maxPayloadBytes || expected != null && declared >= 0 && declared != expected) davReject(FailureCode.CHANGED, "Observed DAV response size changed/exceeds budget")
        return declared
    }
    private fun getOwned(held: DavBackendLease, loc: Location.Remote, source: ObservedPathSource): DavOwnedTransport {
        val headers = source.expected.evidence.revisionToken?.let { mapOf("If-Match" to expectedTag(loc, source.expected.evidence)) } ?: emptyMap()
        return ownedRequest(held, loc, "GET", headers)
    }
    private fun readGet(input: java.io.InputStream, buffer: ByteArray, offset: Int, length: Int, budget: ObservedRemoteBudget,
        count: Long, declared: Long, source: ObservedPathSource): Int {
        val requested = budget.readRequest(minOf(length, 32768)); val n = input.read(buffer, offset, requested)
        if (n != -1 && n !in 1..requested) davReject(FailureCode.IO, "Invalid observed DAV read count")
        if (n > 0) budget.data(n)
        val expected = source.expected.evidence.sizeBytes.valueOrNull() ?: source.expected.metadata.sizeBytes.valueOrNull()
        if (n == -1 && (expected != null && count != expected || declared >= 0 && count != declared)) davReject(FailureCode.CHANGED, "Observed DAV response length differs")
        return n
    }
    override suspend fun openReadObserved(source: ObservedPathSource, offset: Long) = observedDavOutcome(source.location) {
        observedKind(source, observedKind); if (offset != 0L) davReject(FailureCode.UNSUPPORTED, "Observed DAV offset unsupported")
        val loc = remote(source.location)
        if(canonical)return@observedDavOutcome canonicalObservedRead(source,loc)
        val held = lease(OwnedIoOperation.READ, source); val budget = ObservedRemoteBudget(observedLimits)
        try {
            checkObservedDav(propertiesOwned(loc, held, budget), source)
            val actual = getOwned(held, loc, source); val response = actual.execute(); val declared = checkGet(response, loc, source)
            val input = response.body.byteStream()
            object : ContentReader {
                var count = 0L; var eof = false
                override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    checkBounds(buffer, offset, length); if (length == 0) return 0; if (eof) return -1
                    return actual.io { readGet(input, buffer, offset, length, budget, count, declared, source).also { if (it > 0) count += it; if (it == -1) eof = true } }
                }
                override fun close() { runBlocking(Dispatchers.IO) { closeLease(held) } }
            }
        } catch (error: Throwable) { try { closeLease(held) } catch (_: Throwable) { error.addSuppressed(IllegalStateException("Owned DAV read retirement unconfirmed")) }; throw error }
    }
    private suspend fun canonicalObservedRead(source:ObservedPathSource,loc:Location.Remote):ContentReader {
        val session=canonicalSession(CanonicalIoRequest(CanonicalIoKind.READ,loc,source.expected.evidence,0))
        val budget=ObservedRemoteBudget(observedLimits)
        try{
            val opened=session.owner.call{
                checkObservedDav(propertiesOwned(loc,session.lease,budget),source)
                val actual=getOwned(session.lease,loc,source);val response=actual.execute()
                Triple(actual,response.body.byteStream(),checkGet(response,loc,source))
            }
            var count=0L
            return CanonicalReader(canonicalIo,session.owner,observedLimits,
                {synchronized(canonicalLock){canonicalOwners.remove(session.owner)}},classify=::canonicalStreamFailure){bytes,length->
                opened.first.io{readGet(opened.second,bytes,0,length,budget,count,opened.third,source).also{if(it>0)count+=it}}
            }
        }catch(primary:Throwable){retireCanonical(session.owner,primary);throw primary}
    }
    override suspend fun openReadOwnedObserved(request: ObservedReadRequest, retain: (OwnedObservedRead) -> Unit): Outcome<Unit> {
        val frozen = try { request.owned() } catch (_: Exception) { return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Invalid owned DAV request")) }
        if (frozen.maxObservedBytes == 0L || frozen.offsetBytes != 0L || frozen.source.interpretation != observedKind || !accepts(frozen.source.location))
            return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Exact owned DAV context unavailable"))
        val loc = try { remote(frozen.source.location) } catch (error: Exception) { return Outcome.Failed(davFailure(error, false)) }
        val originalUse=if(canonical)try{canonicalIo.captureJobUse(this)}catch(error:CanonicalIoException){return Outcome.Failed(error.failure)}else null
        fun newHolder(slot:OwnedIoRegistry.Slot):OwnedObservedReadOwner=object : OwnedObservedReadOwner(frozen, id, ownedIo, slot) {
            var held: DavBackendLease? = null; var get: DavOwnedTransport? = null
            var session:CanonicalDav?=null
            override fun closedConfirmed(){if(canonical)canonicalReads.closedConfirmed(this)}
            private suspend fun <T> runActual(action:suspend()->T):T {val actual=session;return if(actual!=null)actual.owner.call{action()}else action()}
            var count = 0L; var declared = -1L; lateinit var input: java.io.InputStream
            val budget = ObservedRemoteBudget(observedLimits)
            override fun classifyFailure(error: Exception) = when(error) { is WebDavIoException -> error.failure; is SftpIoException -> error.failure; else -> super.classifyFailure(error) }
            override suspend fun acquire(): DirectoryEntry {
                if(canonical)canonicalSessionCaptured(CanonicalIoRequest(CanonicalIoKind.READ,loc,frozen.source.expected.evidence,0),originalUse){session=it;held=it.lease}
                else held=lease(OwnedIoOperation.OTHER,frozen.source)
                return runActual{
                    val actualLease=checkNotNull(held)
                    val original = propertiesOwned(loc, actualLease, budget); checkObservedDav(original, frozen.source)
                    val actual = getOwned(actualLease, loc, frozen.source); get = actual
                    val response = actual.execute(); declared = checkGet(response, loc, frozen.source); input = response.body.byteStream()
                    original.entry
                }
            }
            override suspend fun readActual(buffer: ByteArray, length: Int): Int = runActual{get!!.io {
                readGet(input, buffer, 0, length, budget, count, declared, frozen.source).also { if (it > 0) count += it }
            }}
            override suspend fun inspectAfter(): DirectoryEntry = runActual{
                get?.let { held!!.retire(it); get = null }
                propertiesOwned(loc, held!!, budget).also { checkObservedDav(it, frozen.source, snapshot().readCalls > 0) }.entry
            }
            override fun abortActual() { session?.owner?.signalClose()?:held?.abort() }
            override suspend fun closeActualAndJoin() {
                val actual=session
                if(actual!=null)retireCanonical(actual.owner)else held?.let { closeLease(it) }
            }
        }
        val holder=if(canonical)synchronized(canonicalLock){
            if(canonicalClosed)return Outcome.Failed(Failure(FailureCode.DISCONNECTED,"DAV backend closed"))
            try{canonicalReads.requireCapacity()}catch(_:IllegalStateException){return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Actual DAV read custody capacity retained"))}
            val slot=when(val r=ownedIo.reserve(OwnedIoOperation.READ)){is Outcome.Success->r.value;is Outcome.Failed->return r}
            newHolder(slot).also{canonicalReads.register(slot,it)}
        }else{
            val slot=when(val r=ownedIo.reserve(OwnedIoOperation.READ)){is Outcome.Success->r.value;is Outcome.Failed->return r};newHolder(slot)
        }
        return holder.open(retain)
    }
    override suspend fun openCreateObserved(request: ObservedPathCreateRequest, retain: suspend (ObservedPathOutput) -> Unit): Outcome<ObservedPathStreamWriter> = observedDavOutcome(request.parent.location) {
        if (request.interpretation != observedKind) davReject(FailureCode.UNSUPPORTED, "Explicit DAV representation interpretation required")
        val p = remote(request.parent.location)
        if (!p.path.value.endsWith('/')) davReject(FailureCode.INVALID_INPUT, "Exact collection address required")
        val target = remote(p.copy(path = AbsolutePath(p.path.value + DavPaths.encode(request.rawName))))
        val session=if(canonical)canonicalSession(CanonicalIoRequest(CanonicalIoKind.CREATE,p,rawName=request.rawName,
            creationKind=CreationKind.EMPTY_FILE,operationId=request.operationId))else null
        val held = session?.lease?:lease(OwnedIoOperation.WRITER_PREFLIGHT, parent = request.parent, attribution = target, operationId = request.operationId)
        val effectProducer=java.util.concurrent.atomic.AtomicReference<CanonicalIoProducer?>()
        try {
            suspend fun prepare():DavObservedWriter {
            val budget = ObservedRemoteBudget(observedLimits)
            suspend fun current(location: Location.Remote): WebDavProperties = propertiesOwned(location, held, budget)
            val original = current(p).entry
            observedPathMismatch(original, ObservedPathSource(p, request.parent.expected), request.afterOwnDirectoryRead)?.let { throw WebDavIoException(it) }
            if (original.metadata.type != Metadata.Reported(EntryType.DIRECTORY)) davReject(FailureCode.UNSUPPORTED, "DAV parent must be collection")
            val names = namesOwned(p, held, budget, request.maxDirectoryEntries)
            if (request.rawName in names) davReject(FailureCode.CONFLICT, "DAV destination exists")
            observedPathMismatch(current(p).entry, ObservedPathSource(p, request.parent.expected), true)?.let { throw WebDavIoException(it) }
            var actualAddress = target
            return DavObservedWriter(minOf(request.maxPayloadBytes, observedLimits.maxPayloadBytes),
                beforeRequest = {
                    observedPathMismatch(current(p).entry, ObservedPathSource(p, request.parent.expected), true)?.let { throw WebDavIoException(it) }
                }, open = { body -> ownedRequest(held, target, "PUT", mapOf("If-None-Match" to "*"), body = body) },
                abortOwner = held::abort, closeOwner = { if(session!=null)retireCanonical(session.owner)else closeLease(held) }, retire = held::retire,
                capture = { response ->
                    if (response.code == 201) {
                        // Capture a safely representable returned address BEFORE scope/metadata validation.
                        // Attribution only: never resolve it through a different backend or perform IO there.
                        val returned = response.header("Location")?.let { header ->
                            runCatching {
                                require(header.length <= 32768)
                                val uri = URI(header)
                                require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null && !uri.isOpaque)
                                val resolved = URI(DavPaths.url(profiles.getValue(p.endpoint.id), target.path.value).toString()).resolve(uri)
                                require(resolved.scheme == "https" && resolved.host?.lowercase() == p.endpoint.host.lowercase() &&
                                    (if (resolved.port == -1) 443 else resolved.port) == p.endpoint.port)
                                val rawPath = uri.rawPath ?: error("Missing path")
                                DavPaths.validatePath(if (rawPath.startsWith('/')) rawPath else "/$rawPath") // reject dots BEFORE resolve normalization
                                DavPaths.validatePath(resolved.rawPath)
                                target.copy(path = AbsolutePath(resolved.rawPath))
                            }.getOrNull()
                        }
                        actualAddress = returned ?: target
                        effectProducer.get()?.returnedAddress(actualAddress) // Same live actual producer BEFORE delivery/query.
                        withContext(NonCancellable) { retain(ObservedPathOutput(id, request.operationId, actualAddress, interpretation = observedKind)) }
                        if (response.header("Location") != null && returned == null)
                            davReject(FailureCode.AMBIGUOUS_OUTCOME, "DAV returned address cannot be safely represented; requested address retained")
                    }
                }, complete = { response, bodyCount ->
                    if (response.code == 412) davReject(FailureCode.CONFLICT, "DAV conditional create found an occupant")
                    davStatus(response, true, setOf(201))
                    if (bodyCount == null) davReject(FailureCode.AMBIGUOUS_OUTCOME, "DAV response arrived without a confirmed complete body sink; returned address retained")
                    // Redirect/location headers never become an alternate IO authority.
                    val locationHeader = response.header("Location")
                    if (locationHeader != null && !DavPaths.samePath(DavPaths.href(profiles.getValue(p.endpoint.id), target, locationHeader).path.value, target.path.value))
                        davReject(FailureCode.AMBIGUOUS_OUTCOME, "DAV returned a different creation address; original retained")
                    val final = current(actualAddress); checkObservedDav(final, ObservedPathSource(actualAddress, PathObservation.from(final.entry), observedKind))
                    if (final.entry.evidence.sizeBytes.valueOrNull()?.let { it != bodyCount } == true) davReject(FailureCode.AMBIGUOUS_OUTCOME, "DAV stored size differs from completed body")
                    val parentAfter = current(p).entry
                    ObservedPathMutationReceipt(ObservedPathResult(ObservedPathSource(actualAddress, PathObservation.from(final.entry), observedKind), ObservedPathDirectory(p, PathObservation.from(parentAfter)),
                        listOf(ObservedPathCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_EFFECT, ObservedPathCheck.EXACT_PARENT_OBSERVATION, ObservedPathCheck.COMPLETE_BOUNDED_NAME_SCAN,
                            ObservedPathCheck.READ_ACCESS_TIME_MAY_CHANGE, ObservedPathCheck.DAV_NON_COLLECTION_REPRESENTATION_CHECKED, ObservedPathCheck.SINGLE_REQUEST_CONDITIONAL_CREATE,
                            ObservedPathCheck.DIRECT_NON_ATOMIC_WRITE), streamedBodyBytesWritten = bodyCount))
                }, performOwned={action->
                    if(session==null)action()else session.owner.call{
                        effectProducer.set(this)
                        try{action()}finally{effectProducer.set(null)}
                    }
                },closedConfirmed={actual->if(canonical)synchronized(canonicalLock){canonicalWriters.remove(actual)}})
            }
            val writer=if(session!=null)session.owner.call{prepare()}else prepare()
            if(canonical){val stop=synchronized(canonicalLock){canonicalWriters[writer]=Unit;canonicalClosed};if(stop)writer.abort()}
            writer
        } catch (error: Throwable) {
            try { if(session!=null)retireCanonical(session.owner)else closeLease(held) } catch (_: Throwable) { error.addSuppressed(IllegalStateException("Owned DAV preflight retirement unconfirmed")) }
            throw error
        }
    }
    suspend fun closeCanonicalAndJoin():Outcome<Unit>{
        if(!canonical)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Legacy DAV has no canonical global retirement contract"))
        val forbidden=canonicalIo.globalRetirementRefusal() // BEFORE mutex, NC or any all-owner join
        close();if(forbidden!=null)return Outcome.Failed(forbidden)
        return withContext(NonCancellable){canonicalClosing.withLock{
            for(actual in synchronized(canonicalLock){canonicalOwners.keys.toList()})when(val result=canonicalIo.retire(actual)){
                is Outcome.Failed->retainCanonicalCloseFailure(result.failure)
                is Outcome.Success->synchronized(canonicalLock){canonicalOwners.remove(actual)}
            }
            for(actual in canonicalReads.originals())try{when(val result=actual.closeAndJoin()){
                is Outcome.Failed->retainCanonicalCloseFailure(result.failure)
                is Outcome.Success->Unit
            }}catch(_:Throwable){retainCanonicalCloseFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual DAV read custody publication remains held"))}
            for(actual in synchronized(canonicalLock){canonicalWriters.keys.toList()})try{
                actual.closeAndJoin();synchronized(canonicalLock){canonicalWriters.remove(actual)}
            }catch(_:Throwable){retainCanonicalCloseFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual DAV writer closure remains held"))}
            for(actual in synchronized(leaseLock){leases.keys.toList()})try{closeLease(actual)}
                catch(_:Throwable){retainCanonicalCloseFailure(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual DAV preflight closure remains held"))}
            synchronized(canonicalLock){canonicalCloseFailure}?.let{return@withLock Outcome.Failed(it)}
            val snapshot=when(val r=canonicalIo.inspectCanonicalIo(1000)){is Outcome.Success->r.value;is Outcome.Failed->return@withLock r}
            if(snapshot.truncated||snapshot.entries.isNotEmpty())return@withLock Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual DAV canonical owners remain held"))
            if(snapshot.effects.isNotEmpty())return@withLock Outcome.Failed(Failure(FailureCode.CONFLICT,"Canonical DAV effects await actual original job-issuer acknowledgement; local resources settled"))
            Outcome.Success(Unit)
        }}
    }
    override fun close() {
        if(canonical){
            val actuals=synchronized(canonicalLock){canonicalClosed=true;ownedClosed=true
                Triple(canonicalOwners.keys.toList(),canonicalReads.originals(),canonicalWriters.keys.toList())}
            actuals.first.forEach{actual->signalCanonical{actual.signalClose()}}
            actuals.second.forEach{actual->signalCanonical{actual.abort()}};actuals.third.forEach{actual->signalCanonical{actual.abort()}}
            synchronized(leaseLock){leases.keys.toList()}.forEach{actual->signalCanonical{actual.abort()}}
            transports.values.forEach{actual->signalCanonical{actual.close()}}
            return
        }
        val current = synchronized(leaseLock) { ownedClosed = true; leases.keys.toList() }
        current.forEach { it.abort() }
        transports.values.forEach { it.close() }
    }
}
