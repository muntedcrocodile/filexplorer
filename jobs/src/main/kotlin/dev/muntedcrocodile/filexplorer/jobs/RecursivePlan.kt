package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.time.Instant

/** Limits are durable execution policy, not a claim that reported file sizes are trustworthy.
 * Unknown sizes are allowed only with the same actual-byte ceiling enforced during execution. */
data class RecursiveJobLimits(val maxItems: Int = 10_000, val maxDepth: Int = 64,
    val maxBytes: Long = 1L shl 40, val maxBatch: Int = 1024, val maxTextUnits: Int = 8 * 1024 * 1024) {
    init { require(maxItems in 1..100_000 && maxDepth in 0..256 && maxBytes >= 0 && maxBatch in 1..100_000 && maxTextUnits in 1..16 * 1024 * 1024) }
}
internal data class PlannedNode(val index: Int, val parent: Int?, val root: Int,
    val source: SourceObject, val rawName: String, val type: EntryType,
    val mode: Metadata<PosixMode>, val modified: Metadata<Instant>, val linkText: String?,
    val owner: Metadata<Principal>, val group: Metadata<Principal>,
    val targetMetadata: ManagedTreeTargetMetadata? = null,
    val sourceSha256: String? = null)
internal data class RecursivePlan(val nodes: List<PlannedNode>, val limits: RecursiveJobLimits,
    val knownBytes: Long, val unknownSizes: Int) {
    /** Children-before-parent order for finalization/deletion; pre-order is creation order. */
    fun postOrder(): List<PlannedNode> = nodes.asReversed()
}
internal class PlanFailure(val failure: Failure) : Exception()

/** Read-only bounded enumeration via the worker SPI. Nothing creates a stage, submits a job or
 * mutates content. A partial/changed/denied plan is rejected in its entirety before effects. */
internal class RecursivePlanner(private val files: FileWorkspace, private val limits: RecursiveJobLimits) {
    constructor(registry: BackendRegistry, limits: RecursiveJobLimits) : this(BackendFileWorkspace(registry), limits)
    private val nodes = ArrayList<PlannedNode>()
    private val locations = HashSet<Location>()
    private val directories = HashSet<Pair<Any, String>>()
    private var textUnits = 0L
    private var knownBytes = 0L
    private var unknownSizes = 0
    private fun fail(code: FailureCode, message: String, location: Location? = null): Nothing = throw PlanFailure(Failure(code, message, location))
    private fun <T> Outcome<T>.value(): T = when (this) { is Outcome.Success -> value; is Outcome.Failed -> throw PlanFailure(failure) }
    private fun context(location: Location): Any = when (location) {
        is Location.Local -> "local"
        is Location.Remote -> location.endpoint
        is Location.Document -> location.grantUri
        is Location.Archive -> location.container
    }
    private fun strong(actual: DirectoryEntry, expected: SourceObject) {
        if (actual.location != expected.location || actual.evidence.objectToken == null || actual.evidence.revisionToken == null ||
            expected.expected.objectToken == null || expected.expected.revisionToken == null)
            fail(FailureCode.UNSUPPORTED, "Recursive plan requires exact strong object/version evidence", expected.location)
        if (actual.evidence.objectToken != expected.expected.objectToken || actual.evidence.revisionToken != expected.expected.revisionToken)
            fail(FailureCode.CHANGED, "Recursive source changed while planning", expected.location)
    }
    suspend fun build(roots: List<SourceObject>): RecursivePlan {
        require(nodes.isEmpty()) { "Planner is single use" }
        if (roots.isEmpty()) fail(FailureCode.INVALID_INPUT, "Recursive plan needs at least one root")
        for (root in roots) reserve(root.location)
        for (root in roots) visit(root, null, nodes.size, 0)
        // Revalidate all facts after enumeration, not merely each directory while visiting it.
        for (node in nodes) {
            currentCoroutineContext().ensureActive()
            val actual = files.inspect(node.source.location).value()
            strong(actual, node.source)
            if (actual.rawName != node.rawName || actual.metadata.type.valueOrNull() != node.type ||
                actual.metadata.mode != node.mode || actual.metadata.modified != node.modified || actual.metadata.owner != node.owner || actual.metadata.group != node.group ||
                (node.type == EntryType.SYMBOLIC_LINK && actual.metadata.symlinkTarget != Metadata.Reported(node.linkText)))
                fail(FailureCode.CHANGED, "Recursive source metadata changed while planning", node.source.location)
        }
        return RecursivePlan(nodes.toList(), limits, knownBytes, unknownSizes)
    }
    private fun reserve(location: Location) {
        if (locations.size >= limits.maxItems) fail(FailureCode.UNSUPPORTED, "Recursive item budget exhausted", location)
        if (!locations.add(location)) fail(FailureCode.INVALID_INPUT, "Overlapping roots or repeated source address", location)
    }
    private suspend fun visit(source: SourceObject, parent: Int?, root: Int, depth: Int) {
        currentCoroutineContext().ensureActive()
        if (depth > limits.maxDepth) fail(FailureCode.UNSUPPORTED, "Recursive depth budget exhausted", source.location)
        if (nodes.size >= limits.maxItems) fail(FailureCode.UNSUPPORTED, "Recursive item budget exhausted", source.location)
        val entry = files.inspect(source.location).value(); strong(entry, source)
        val type = (entry.metadata.type as? Metadata.Reported)?.value
            ?: fail(FailureCode.UNSUPPORTED, "Recursive source type is unknown or synthetic", source.location)
        if (type !in setOf(EntryType.DIRECTORY, EntryType.REGULAR_FILE, EntryType.SYMBOLIC_LINK))
            fail(FailureCode.UNSUPPORTED, "Recursive source type cannot be transferred", source.location)
        if (type == EntryType.DIRECTORY && !directories.add(context(source.location) to entry.evidence.objectToken!!))
            fail(FailureCode.CHANGED, "Repeated directory identity or cycle in recursive plan", source.location)
        val linkText = if (type == EntryType.SYMBOLIC_LINK) (entry.metadata.symlinkTarget as? Metadata.Reported)?.value
            ?: fail(FailureCode.UNSUPPORTED, "Raw symbolic link text was not reported", source.location) else null
        if (type == EntryType.REGULAR_FILE) {
            val size = (entry.metadata.sizeBytes as? Metadata.Reported)?.value
            if (size == null) unknownSizes++ else {
                if (size < 0 || size > limits.maxBytes - knownBytes) fail(FailureCode.UNSUPPORTED, "Recursive reported-byte budget exhausted", source.location)
                knownBytes += size
            }
        }
        if (parent != null) {
            when (val navigation = files.parent(source.location).value()) {
                is ParentNavigation.Available -> if (navigation.location != nodes[parent].source.location)
                    fail(FailureCode.CHANGED, "Backend could not establish the exact planned parent", source.location)
                is ParentNavigation.Boundary -> fail(FailureCode.UNSUPPORTED, "Child ancestry crosses a backend boundary", source.location)
            }
        }
        fun locationUnits(location: Location, depth: Int = 0): Long {
            if (depth >= 16) fail(FailureCode.UNSUPPORTED, "Nested location budget exhausted", source.location)
            return when (location) {
                is Location.Local -> location.navigationPath.value.length.toLong()
                is Location.Remote -> location.path.value.length.toLong() + location.endpoint.id.value.length + location.endpoint.host.length + (location.endpoint.share?.length ?: 0)
                is Location.Document -> location.documentUri.length.toLong() + location.grantUri.length
                is Location.Archive -> location.memberPath.length.toLong() + locationUnits(location.container, depth + 1)
            }
        }
        fun <T> metadataUnits(value: Metadata<T>, units: (T) -> Long): Long = when (value) {
            is Metadata.Reported -> units(value.value)
            is Metadata.Synthetic -> units(value.value) + value.explanation.length
            is Metadata.Unknown -> 0
        }
        textUnits += metadataUnits(entry.metadata.owner) { (it.name?.length ?: 0).toLong() } +
            metadataUnits(entry.metadata.group) { (it.name?.length ?: 0).toLong() } + metadataUnits(entry.metadata.mode) { 0 } +
            metadataUnits(entry.metadata.modified) { 0 } + metadataUnits(entry.evidence.modified) { 0 } + metadataUnits(entry.evidence.sizeBytes) { 0 }
        textUnits += locationUnits(source.location) + entry.rawName.length + entry.evidence.objectToken!!.length + entry.evidence.revisionToken!!.length + (linkText?.length ?: 0)
        if (textUnits > limits.maxTextUnits) fail(FailureCode.UNSUPPORTED, "Recursive plan text budget exhausted", source.location)
        val index = nodes.size
        nodes += PlannedNode(index, parent, root, source, entry.rawName, type, entry.metadata.mode, entry.metadata.modified, linkText, entry.metadata.owner, entry.metadata.group)
        if (type != EntryType.DIRECTORY) return
        val children = ArrayList<SourceObject>()
        val names = HashSet<String>()
        val result = files.list(source.location) { event ->
            currentCoroutineContext().ensureActive()
            when (event) {
                is ListingEvent.Incomplete -> throw PlanFailure(event.failure)
                is ListingEvent.Entries -> {
                    if (event.entries.size > limits.maxBatch) fail(FailureCode.UNSUPPORTED, "Recursive listing batch budget exhausted", source.location)
                    for (child in event.entries) {
                        currentCoroutineContext().ensureActive()
                        reserve(child.location)
                        if (!names.add(child.rawName)) fail(FailureCode.CONFLICT, "Duplicate raw child names cannot map to an exclusive destination", source.location)
                        children += SourceObject(child.location, child.evidence)
                    }
                }
                is ListingEvent.Totals -> Unit
            }
        }
        result.value()
        strong(files.inspect(source.location).value(), source)
        for (child in children) visit(child, index, root, depth + 1)
        strong(files.inspect(source.location).value(), source)
    }
}

/** Read-only preparation through FileWorkspace. Returning facts is NEVER permanent-delete consent.
 * The caller must explicitly confirm the complete scope, including roots, using the core consent. */
data class RecursiveDeletionPreview(val roots: List<SourceObject>, val scope: List<SourceObject>)
class RecursiveDeletePreviewer(private val files: FileWorkspace, private val limits: RecursiveJobLimits = RecursiveJobLimits()) {
    suspend fun prepare(roots: List<SourceObject>): Outcome<RecursiveDeletionPreview> = try {
        val owned = roots.toList()
        val plan = RecursivePlanner(files, limits).build(owned)
        Outcome.Success(RecursiveDeletionPreview(owned, plan.nodes.map { it.source }))
    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
      catch (e: PlanFailure) { Outcome.Failed(e.failure) }
      catch (_: Exception) { Outcome.Failed(Failure(FailureCode.IO, "Recursive preview failed; no consent or mutation")) }
}
