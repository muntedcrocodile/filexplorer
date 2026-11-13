package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*

/** Read-only FileWorkspace view of ONE explicitly opened private snapshot. Borrowed from
 * the session, not a registry that opens arbitrary Location.Archive values or nested files.
 * Non-archive calls delegate unchanged. Archive jobs require separately prepared real
 * private output sources; this view does not submit archive paths to the job executor. */
class ArchiveWorkspace private constructor(
    private val session: ArchiveSession,
    private val delegate: FileWorkspace,
    private val nodes: Map<Location.Archive, Node>,
    private val rootNode: Node,
) : FileWorkspace by delegate {
    val root: Location.Archive get() = rootNode.location

    private class Node(
        var location: Location.Archive,
        val rawName: String,
        val parent: Node?,
        var member: ArchiveMember? = null,
    ) {
        val children = LinkedHashMap<String, Node>()
        val directory get() = member?.directory ?: true
        fun entry(): DirectoryEntry {
            val actual = member
            val type = when {
                actual == null -> Metadata.Synthetic(EntryType.DIRECTORY, if (parent == null) "Explicit archive root; not a stored directory entry" else "Archive hierarchy prefix; no stored directory entry")
                !actual.supported -> Metadata.Unknown(UnknownReason.UNSUPPORTED)
                actual.directory -> Metadata.Reported(EntryType.DIRECTORY)
                else -> Metadata.Reported(EntryType.REGULAR_FILE)
            }
            val size = actual?.let { Metadata.Reported(it.size) } ?: unknown<Long>()
            return DirectoryEntry(location, rawName, (actual?.metadata?:EntryMetadata()).copy(type = type, sizeBytes = size), ObjectEvidence(null, null, size))
        }
    }

    internal companion object {
        fun build(session: ArchiveSession, delegate: FileWorkspace, members: List<ArchiveMember>, budget: Budget): ArchiveWorkspace {
            val root = Node(Location.Archive(session.container, ""), "[archive root]", null)
            var count = 0
            val collisionKeys = HashMap<String, String>()
            for (member in members) {
                var parent = root
                val parts = member.location.memberPath.removeSuffix("/").split('/')
                var prefix = ""
                for ((index, part) in parts.withIndex()) {
                    budget.check(part.length.toLong() + 1)
                    prefix = if (prefix.isEmpty()) part else "$prefix/$part"
                    val collisionKey = java.text.Normalizer.normalize(prefix, java.text.Normalizer.Form.NFC).lowercase(java.util.Locale.ROOT)
                    val previous = collisionKeys.putIfAbsent(collisionKey, prefix)
                    if (previous != null && previous != prefix) reject(ArchiveCode.UNSAFE)
                    val node = parent.children[part] ?: run {
                        if (++count > budget.limits.entries) reject(ArchiveCode.LIMIT)
                        Node(Location.Archive(session.container, "$prefix/"), part, parent).also { parent.children[part] = it }
                    }
                    if (index == parts.lastIndex) {
                        // Replace only the implicit hierarchy descriptor. Original stored entry
                        // identity is kept byte-for-byte, including presence/absence of '/'.
                        node.member = member
                        node.location = member.location
                    }
                    parent = node
                }
            }
            val indexed = LinkedHashMap<Location.Archive, Node>()
            fun collect(node: Node) { indexed[node.location] = node; node.children.values.forEach(::collect) }
            collect(root)
            return ArchiveWorkspace(session, delegate, indexed, root)
        }
    }

    internal fun selection(locations:List<Location.Archive>):ArchiveSelection {
        val chosen=LinkedHashSet<Node>()
        fun add(node:Node){if(node!==rootNode)chosen.add(node);if(node.directory)node.children.values.forEach(::add)}
        for(location in locations)add(nodes[location]?:reject(ArchiveCode.INVALID))
        for(node in chosen.toList()){var parent=node.parent;while(parent!=null&&parent!==rootNode){chosen.add(parent);parent=parent.parent}}
        val selected=chosen.map { node ->
            var parent=node.parent;var unsupported:Location.Archive?=null
            while(parent!=null&&parent!==rootNode){if(parent.member?.supported==false)unsupported=parent.location;parent=parent.parent}
            ExtractionNode(node.location,node.location.memberPath.removeSuffix("/").split('/'),node.member,unsupported)
        }
        return ArchiveSelection(session,selected,locations)
    }

    private fun failure(code: FailureCode, message: String) = Outcome.Failed(Failure(code, message))
    private fun archiveFailure(error: ArchiveException): Outcome.Failed = when (error.code) {
        ArchiveCode.CLOSED -> failure(FailureCode.DISCONNECTED, "Archive snapshot is closed")
        ArchiveCode.INVALID, ArchiveCode.UNSAFE -> failure(FailureCode.INVALID_INPUT, "Invalid archive operation")
        ArchiveCode.CORRUPT_OR_PASSWORD, ArchiveCode.SOURCE_FAILED -> failure(FailureCode.IO, "Archive data or credentials unavailable")
        else -> failure(FailureCode.UNSUPPORTED, "Archive bounded operation unavailable")
    }
    private suspend fun <T> result(block: suspend () -> Outcome<T>): Outcome<T> = try {
        currentCoroutineContext().ensureActive()
        session.validateOpen()
        block()
    } catch (e: CancellationException) { throw e }
      catch (e: java.io.InterruptedIOException) { throw e }
      catch (e: ArchiveException) { archiveFailure(e) }
      catch (_: Exception) { failure(FailureCode.IO, "Archive private IO failed") }
    private fun node(location: Location.Archive) = nodes[location]
    private fun missing(location: Location.Archive) = if (location.container == session.container)
        failure(FailureCode.NOT_FOUND, "Exact archive member is not present")
        else failure(FailureCode.UNSUPPORTED, "An explicitly opened archive snapshot is required")

    override suspend fun inspect(location: Location): Outcome<DirectoryEntry> {
        if (location !is Location.Archive) return delegate.inspect(location)
        return result { node(location)?.let { Outcome.Success(it.entry()) } ?: missing(location) }
    }
    override suspend fun capabilities(location: Location): Outcome<LocationCapabilities> {
        if (location !is Location.Archive) return delegate.capabilities(location)
        return result {
            val node = node(location) ?: return@result missing(location)
            val supported = mutableSetOf<Capability>()
            if (node.directory) supported.add(Capability.LIST)
            else if (node.member?.supported == true) supported.addAll(listOf(Capability.READ, Capability.SEEK_READ))
            Outcome.Success(LocationCapabilities(Capability.entries.associateWith {
                if (it in supported) CapabilitySupport.Supported
                else CapabilitySupport.Unavailable("Read-only archive snapshot; capability not available for this member")
            }))
        }
    }
    override suspend fun parent(location: Location): Outcome<ParentNavigation> {
        if (location !is Location.Archive) return delegate.parent(location)
        return result {
            val node = node(location) ?: return@result missing(location)
            Outcome.Success(node.parent?.let { ParentNavigation.Available(it.location) }
                ?: ParentNavigation.Boundary(BoundaryKind.ARCHIVE_ROOT, "Explicit archive boundary"))
        }
    }
    override suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit): Outcome<Unit> {
        if (location !is Location.Archive) return delegate.list(location, emit)
        val selected = result {
            val node = node(location) ?: return@result missing(location)
            if (!node.directory) failure(FailureCode.UNSUPPORTED, "Archive member is not a directory") else Outcome.Success(node)
        }
        if (selected is Outcome.Failed) return selected
        val rows = (selected as Outcome.Success).value.children.values.iterator()
        while (rows.hasNext()) {
            val state = result { Outcome.Success(Unit) }
            if (state is Outcome.Failed) { emit(ListingEvent.Incomplete(state.failure)); return state }
            val batch = ArrayList<DirectoryEntry>(64)
            repeat(64) { if (rows.hasNext()) batch.add(rows.next().entry()) }
            // Observer exceptions/cancellation propagate; never masquerade as completed enumeration.
            emit(ListingEvent.Entries(batch))
        }
        return result { Outcome.Success(Unit) }
    }
    override suspend fun openRead(location: Location, expected: ObjectEvidence?, offsetBytes: Long): Outcome<ContentReader> {
        if (location !is Location.Archive) return delegate.openRead(location, expected, offsetBytes)
        return result {
            val node = node(location) ?: return@result missing(location)
            val member = node.member
            if (member == null || member.directory || !member.supported) return@result failure(FailureCode.UNSUPPORTED, "Archive member cannot be read")
            if (offsetBytes < 0 || offsetBytes > member.size) return@result failure(FailureCode.INVALID_INPUT, "Archive read offset is outside member")
            if (expected != null && (expected.objectToken != null || expected.revisionToken != null))
                return@result failure(FailureCode.UNSUPPORTED, "Archive snapshot has no durable object or revision token")
            if (expected != null && expected != node.entry().evidence) return@result failure(FailureCode.CHANGED, "Archive member observations differ")
            val owner=session.reserveContentOwner() // Actual retained composite BEFORE dispatcher/output/opening.
            try{
                Outcome.Success(withContext(Dispatchers.IO){owner.call{
                    owner.outputOpeningStarted()
                    val output=session.materialize(member)
                    owner.captureOutput(output){if(output is AsyncContentClose)output.closeAndJoin()else{output.close();Outcome.Success(Unit)}}
                    val input=if(output is NativePrivateArchiveOutput)output.openStrict(owner)else{
                        val source=output.source()
                        owner.inputOpeningStarted()
                        delegate.openRead(source.location,source.expected,0).value().also(owner::captureInput)
                    }
                    var skipped=0L;val buffer=ByteArray(32768)
                    while(skipped<offsetBytes){
                        session.readerWork(0)
                        val requested=session.readerAllowance(minOf(buffer.size.toLong(),offsetBytes-skipped).toInt())
                        val n=input.read(buffer,0,requested)
                        if(n !in 1..requested)reject(ArchiveCode.SOURCE_FAILED)
                        session.readerWork(n.toLong());skipped+=n
                    }
                    owner.opened()
                    MemberReader(session,input,owner,member.size-offsetBytes)
                }})
            }catch(primary:Throwable){
                withContext(NonCancellable+Dispatchers.IO){
                    try{if(owner.closeAndJoin() is Outcome.Failed)primary.addSuppressed(ArchiveException(ArchiveCode.UNSUPPORTED))}
                    catch(_:Throwable){primary.addSuppressed(ArchiveException(ArchiveCode.UNSUPPORTED))}
                }
                throw primary
            }
        }
    }
    private class MemberReader(
        private val session:ArchiveSession,private val input:ContentReader,
        private val owner:ArchiveContentOwners.Owner,private var remaining:Long,
    ):ContentReader,AsyncContentClose {
        private var endVerified=false
        override suspend fun read(buffer:ByteArray,offset:Int,length:Int):Int=owner.call{
            require(offset>=0&&length>=0&&offset<=buffer.size-length)
            if(length==0)return@call 0
            session.readerWork(0)
            if(remaining==0L){
                if(input is ArchiveEndRead&&!endVerified){session.readerAllowance(1);input.verifyEnd();endVerified=true}
                return@call -1 // Legacy segment bound; native input also verifies actual EOF/finish.
            }
            val requested=session.readerAllowance(minOf(length.toLong(),remaining,32768).toInt())
            val n=try{input.read(buffer,offset,requested)}catch(cancel:CancellationException){throw cancel}
                catch(_:Exception){reject(ArchiveCode.SOURCE_FAILED)}
            if(n !in 1..requested)reject(ArchiveCode.SOURCE_FAILED)
            remaining-=n;session.readerWork(n.toLong());n
        }
        override fun abort()=owner.abort()
        override suspend fun closeAndJoin():Outcome<Unit> = owner.closeAndJoin() // Issuer guard sees ORIGINAL context.
        override fun close(){
            if(owner.isClosed())return
            owner.abort();reject(ArchiveCode.UNSUPPORTED) // Signal only; never block Main or fake joined closure.
        }
    }
    override suspend fun submit(request: OperationRequest): Outcome<JobId> {
        val locations: List<Location> = when (request) {
            is OperationRequest.Copy -> request.sources.map { it.location } + request.destinationDirectory
            is OperationRequest.Move -> request.sources.map { it.location } + request.destinationDirectory
            is OperationRequest.Rename -> listOf(request.source.location)
            is OperationRequest.Delete -> request.consent.sources.map { it.location }
            is OperationRequest.Create -> listOf(request.parent)
            is OperationRequest.SetMode -> listOf(request.source.location)
            is OperationRequest.SetOwner -> listOf(request.source.location)
            is OperationRequest.CreateLink -> listOfNotNull(request.parent, (request.target as? LinkTarget.Hard)?.source?.location)
            is OperationRequest.Checksum -> request.sources.map { it.location }
            is OperationRequest.ReplaceContent -> listOf(request.source.location, request.stagedContent)
        }
        if (locations.any { it is Location.Archive }) return failure(FailureCode.UNSUPPORTED, "Materialize and retain a private regular source before preparing a real job")
        return delegate.submit(request)
    }
}
