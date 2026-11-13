package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import java.time.Instant
import java.util.IdentityHashMap

/** Concrete original gate/session routing. Construct/register only in the actual App
 * cohort or original catalog fixture; this does NOT seal or enable generic Local IO. */
class LocalPrivateReadRouter private constructor(internal val gate: PrivateIoGate, internal val context: LocalStrictEvidenceContext) {
    private val managed = IdentityHashMap<ManagedContentCatalogSession, Unit>()
    private val archives = IdentityHashMap<PrivateContentNamespace, Unit>()
    private val trees = IdentityHashMap<PrivateArchiveTreeNamespace, Unit>()
    private var selected = false
    companion object {
        fun create(gate: PrivateIoGate, context: LocalStrictEvidenceContext): LocalPrivateReadRouter {
            gate.requireEvidence(context)
            return LocalPrivateReadRouter(gate, context)
        }
    }
    fun register(session: ManagedContentCatalogSession) = synchronized(gate.monitor) {
        check(!selected); require(session.member.gate === gate && session.context === context)
        session.validateOriginal(); check(session.native > 0); managed[session] = Unit
    }
    fun register(namespace: PrivateContentNamespace) = synchronized(gate.monitor) {
        check(!selected); require(namespace.member.gate === gate && namespace.context === context)
        namespace.validate(); archives[namespace] = Unit
    }
    fun register(namespace:PrivateArchiveTreeNamespace) = synchronized(gate.monitor) {
        check(!selected);require(namespace.member.gate===gate && namespace.context===context);namespace.validate();trees[namespace]=Unit
    }
    internal fun select(gate: PrivateIoGate, context: LocalStrictEvidenceContext) = synchronized(this.gate.monitor) {
        require(this.gate === gate && this.context === context)
        check(managed.isNotEmpty() || archives.isNotEmpty() || trees.isNotEmpty())
        check(!selected)
        gate.selectPrivateRouter(this, context)
        selected = true
    }
    internal suspend fun read(request: StrictReadRequest, admission: PrivateReadAdmission, registry: OwnedIoRegistry,
        retain: (OwnedStrictRead) -> Unit): Outcome<Unit> {
        val frozen = request.owned()
        if (frozen.maxObservedBytes == 0L || frozen.offsetBytes != 0L || frozen.source.location !is Location.Local)
            return privateOnlyDenied()
        val route: Any = synchronized(gate.monitor) {
            check(selected)
            when (admission) {
                is ManagedReadPermit -> admission.consumer.session.takeIf { managed.containsKey(it) }
                is ManagedTreeReadPermit -> admission.consumer.session.namespace.takeIf { trees.containsKey(it) }
                is ArchiveBorrowAdmission -> admission.namespace.takeIf { archives.containsKey(it) }
                else -> null
            }
        } ?: return privateOnlyDenied()
        val slot = when (val result = registry.reserve(OwnedIoOperation.READ)) { is Outcome.Success -> result.value; is Outcome.Failed -> return result }
        return when (route) {
            is ManagedContentCatalogSession -> route.openRead(frozen, admission, registry, slot, retain)
            is PrivateArchiveTreeNamespace -> route.openRead(frozen, admission as ManagedTreeReadPermit, registry, slot, retain)
            is PrivateContentNamespace -> route.openBorrowedStrict(frozen, admission, registry, slot, retain)
            else -> error("Concrete private route unreachable")
        }
    }
}

/** A genuinely configured LOCAL private-read-only backend, NOT a delegated legacy
 * backend with flags. Every generic/observed/effect path is pure default refusal. */
internal class PrivateOnlyLocalStorageBackend(router: LocalPrivateReadRouter) : StorageBackend, OwnedIoInspection {
    private val routes = router
    private val reads = OwnedIoRegistry("android-local-v1")
    override val id = "android-local-v1"
    override fun accepts(location: Location) = location is Location.Local
    override fun supportsPrivateOwnedStrictRead() = true
    override suspend fun openReadPrivateOwnedStrict(request: StrictReadRequest, admission: PrivateReadAdmission, retain: (OwnedStrictRead) -> Unit) = routes.read(request, admission, reads, retain)
    override fun inspectOwnedIo(limit: Int) = reads.inspectOwnedIo(limit)
    override suspend fun inspect(location: Location): Outcome<DirectoryEntry> = privateOnlyDenied()
    override suspend fun capabilities(location: Location): Outcome<LocationCapabilities> = privateOnlyDenied()
    override suspend fun parent(location: Location): Outcome<ParentNavigation> = privateOnlyDenied()
    override suspend fun list(location: Location, emit: suspend (ListingEvent) -> Unit): Outcome<Unit> = privateOnlyDenied()
    override suspend fun openRead(location: Location, expected: ObjectEvidence?, offset: Long): Outcome<ContentReader> = privateOnlyDenied()
    override suspend fun create(parent: Location, rawName: String, kind: CreationKind): Outcome<DirectoryEntry> = privateOnlyDenied()
    override suspend fun stage(parent: Location, operationId: String): Outcome<StagedObject> = privateOnlyDenied()
    override suspend fun openWrite(stage: StagedObject, resume: ResumePoint?): Outcome<ContentWriter> = privateOnlyDenied()
    override suspend fun rename(source: SourceObject, parent: Location, rawName: String, destination: DestinationExpectation, guarantee: MutationGuarantee): Outcome<MutationReceipt> = privateOnlyDenied()
    override suspend fun publish(stage: StagedObject, expected: ObjectEvidence, parent: Location, rawName: String, destination: DestinationExpectation, guarantee: MutationGuarantee): Outcome<MutationReceipt> = privateOnlyDenied()
    override suspend fun delete(source: SourceObject, guarantee: MutationGuarantee): Outcome<MutationReceipt> = privateOnlyDenied()
    override suspend fun setMode(source: SourceObject, mode: PosixMode): Outcome<DirectoryEntry> = privateOnlyDenied()
    override suspend fun setOwner(source: SourceObject, uid: Int?, gid: Int?): Outcome<DirectoryEntry> = privateOnlyDenied()
    override suspend fun setModified(source: SourceObject, time: Instant): Outcome<DirectoryEntry> = privateOnlyDenied()
    override suspend fun createLink(parent: Location, rawName: String, target: LinkTarget, guarantee: MutationGuarantee): Outcome<DirectoryEntry> = privateOnlyDenied()
}
private fun <T> privateOnlyDenied(): Outcome<T> = Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Generic Local IO is unavailable on the configured private-only port"))
