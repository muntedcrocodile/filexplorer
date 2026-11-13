package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import java.time.Instant

/** Immutable registry member; before actual native readiness every call refuses.
 * Binding is a one-shot private Application bootstrap operation, never a public
 * interface/facts/ID conversion or a generic Local fallback. */
internal class ApplicationPrivateLocal(private val owner:ApplicationInfrastructure,
    private val gate:PrivateIoGate,private val context:LocalStrictEvidenceContext):StorageBackend by DeniedApplicationLocal,OwnedIoInspection {
    internal class Bootstrap private constructor(internal val generation:ApplicationInfrastructure.Generation){
        internal companion object {fun reserve(actual:ApplicationInfrastructure.Generation)=Bootstrap(actual)}
    }
    private val monitor=Any()
    private val routes=LocalPrivateReadRouter.create(gate,context)
    private var retained:ManagedContentCatalogSession?=null
    private var archives:List<PrivateContentNamespace>?=null
    private var tree:PrivateArchiveTreeNamespace?=null
    private var binding=false
    @Volatile private var delegate:StorageBackend?=null
    @Volatile private var held=false
    internal fun retainSession(actual:ManagedContentCatalogSession,proof:Bootstrap){
        owner.verifyPrivateBootstrap(this,proof,gate,context)
        synchronized(monitor){check(!held&&retained==null&&delegate==null&&!binding);retained=actual}
    }
    internal fun archiveNamespaces(actual:List<PrivateContentNamespace>,proof:Bootstrap){
        owner.verifyPrivateBootstrap(this,proof,gate,context)
        require(actual.size==4&&actual.distinct().size==4)
        synchronized(monitor){check(archives==null&&!binding&&delegate==null);archives=java.util.Collections.unmodifiableList(actual.toList())}
    }
    internal fun archiveTreeNamespace(actual:PrivateArchiveTreeNamespace,proof:Bootstrap){
        owner.verifyPrivateBootstrap(this,proof,gate,context)
        synchronized(monitor){check(tree==null&&!binding&&delegate==null);tree=actual}
    }
    internal fun sessionReady(actual:ManagedContentCatalogSession,proof:Bootstrap){
        owner.verifyPrivateBootstrap(this,proof,gate,context)
        synchronized(monitor){check(!held&&!binding&&retained===actual&&delegate==null);binding=true}
        try{
            // Native validation/fstat happens OUTSIDE Application/adapter monitors.
            archives?.forEach{routes.register(it)}
            tree?.let{routes.register(it)}
            routes.register(actual)
            val selected=LocalStorageBackend.configuredPrivateOnly(gate,context,routes)
            synchronized(monitor){check(retained===actual&&delegate==null);delegate=selected;binding=false}
        }catch(primary:Throwable){held=true;throw primary}
    }
    internal fun isBound()=delegate!=null&&!held
    override fun supportsPrivateOwnedStrictRead()=isBound()
    override suspend fun openReadPrivateOwnedStrict(request:StrictReadRequest,admission:PrivateReadAdmission,retain:(OwnedStrictRead)->Unit):Outcome<Unit> {
        val actual=delegate?:return localUnavailable()
        if(held)return localUnavailable()
        return actual.openReadPrivateOwnedStrict(request,admission,retain)
    }
    override fun inspectOwnedIo(limit:Int):Outcome<OwnedIoCustodySnapshot> {
        if(limit !in 1..1000)return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Owned IO inspection bound"))
        val actual=delegate
        return if(actual==null)emptyIo.inspectOwnedIo(limit)else(actual as OwnedIoInspection).inspectOwnedIo(limit)
    }
    private val emptyIo=OwnedIoRegistry("android-local-v1") // no IO/task admission before bind
}
private fun <T> localUnavailable():Outcome<T> = Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original private Local ingress is not ready"))
/** Pure default refusal for all generic reads/effects/metadata/cleanup, including after
 * private bind. Private availability does not advertise generic graph coverage. */
private object DeniedApplicationLocal:StorageBackend {
    override val id="android-local-v1"
    override fun accepts(location:Location)=location is Location.Local
    override suspend fun inspect(location:Location):Outcome<DirectoryEntry> = localUnavailable()
    override suspend fun capabilities(location:Location):Outcome<LocationCapabilities> = localUnavailable()
    override suspend fun parent(location:Location):Outcome<ParentNavigation> = localUnavailable()
    override suspend fun list(location:Location,emit:suspend(ListingEvent)->Unit):Outcome<Unit> = localUnavailable()
    override suspend fun openRead(location:Location,expected:ObjectEvidence?,offset:Long):Outcome<ContentReader> = localUnavailable()
    override suspend fun create(parent:Location,rawName:String,kind:CreationKind):Outcome<DirectoryEntry> = localUnavailable()
    override suspend fun stage(parent:Location,operationId:String):Outcome<StagedObject> = localUnavailable()
    override suspend fun openWrite(stage:StagedObject,resume:ResumePoint?):Outcome<ContentWriter> = localUnavailable()
    override suspend fun rename(source:SourceObject,parent:Location,rawName:String,destination:DestinationExpectation,guarantee:MutationGuarantee):Outcome<MutationReceipt> = localUnavailable()
    override suspend fun publish(stage:StagedObject,expected:ObjectEvidence,parent:Location,rawName:String,destination:DestinationExpectation,guarantee:MutationGuarantee):Outcome<MutationReceipt> = localUnavailable()
    override suspend fun delete(source:SourceObject,guarantee:MutationGuarantee):Outcome<MutationReceipt> = localUnavailable()
    override suspend fun setMode(source:SourceObject,mode:PosixMode):Outcome<DirectoryEntry> = localUnavailable()
    override suspend fun setOwner(source:SourceObject,uid:Int?,gid:Int?):Outcome<DirectoryEntry> = localUnavailable()
    override suspend fun setModified(source:SourceObject,time:Instant):Outcome<DirectoryEntry> = localUnavailable()
    override suspend fun createLink(parent:Location,rawName:String,target:LinkTarget,guarantee:MutationGuarantee):Outcome<DirectoryEntry> = localUnavailable()
}
