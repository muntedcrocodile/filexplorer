package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import java.time.Instant

/** Selected only by the explicit original-cohort factory, never a legacy delegate.
 * This first composition implements metadata/list/owned strong+private reads only. */
internal class NativeUserLocalStorageBackend(private val io:NativeLocalIo,private val routes:LocalPrivateReadRouter):StorageBackend,OwnedIoInspection{
    init{io.factoryBackend(this)}
    override val id="android-local-v1"
    override fun accepts(location:Location)=location is Location.Local
    override fun supportsOwnedStrictRead()=true
    override fun supportsPrivateOwnedStrictRead()=true
    override suspend fun openReadOwnedStrict(request:StrictReadRequest,retain:(OwnedStrictRead)->Unit)=io.openStrict(request,retain)
    override suspend fun openReadPrivateOwnedStrict(request:StrictReadRequest,admission:PrivateReadAdmission,retain:(OwnedStrictRead)->Unit)=io.readPrivate(routes,request,admission,retain)
    override fun inspectOwnedIo(limit:Int)=io.inspectOwnedIo(limit)
    override suspend fun inspect(location:Location):Outcome<DirectoryEntry> =
        if(location is Location.Local)io.inspect(location){}else refused()
    override suspend fun capabilities(location:Location):Outcome<LocationCapabilities> = when(val observed=inspect(location)){
        is Outcome.Failed->observed
        is Outcome.Success->{
            val entry=observed.value
            val values=when(entry.metadata.type.valueOrNull()){
                EntryType.DIRECTORY->mapOf(Capability.LIST to CapabilitySupport.Supported)
                EntryType.REGULAR_FILE->mapOf(Capability.READ to when(val supported=io.readSupported(entry.location as Location.Local)){
                    is Outcome.Failed->return supported
                    is Outcome.Success->if(supported.value)CapabilitySupport.Supported else CapabilitySupport.Unavailable("Filesystem data-read policy unavailable")
                })
                else->emptyMap()
            }
            Outcome.Success(LocationCapabilities(values))
        }
    }
    override suspend fun parent(location:Location):Outcome<ParentNavigation>{
        if(location !is Location.Local)return refused()
        when(val original=inspect(location)){is Outcome.Failed->return original;is Outcome.Success->Unit}
        val path=location.navigationPath.value
        if(path=="/")return Outcome.Success(ParentNavigation.Boundary(BoundaryKind.FILESYSTEM_ROOT,"Filesystem root"))
        val parent=Location.Local(AbsolutePath(path.substringBeforeLast('/').ifEmpty{"/"}))
        return when(val actual=inspect(parent)){
            is Outcome.Failed->actual
            is Outcome.Success->if(actual.value.metadata.type.valueOrNull()==EntryType.DIRECTORY)Outcome.Success(ParentNavigation.Available(parent))else refused()
        }
    }
    override suspend fun list(location:Location,emit:suspend(ListingEvent)->Unit):Outcome<Unit>{
        if(location !is Location.Local)return refused()
        var cursor:NativeLocalDirectory?=null;var primary:Throwable?=null
        var result:Outcome<Unit> = refused()
        try{
            val bounds=NativeLocalDirectoryBounds(deadlineNanos=Math.addExact(System.nanoTime(),60_000_000_000L))
            result=io.openDirectory(location,bounds){cursor=it}
            if(result is Outcome.Success){
                while(true){
                    currentCoroutineContext().ensureActive()
                    when(val page=cursor!!.nextPage()){
                        is Outcome.Failed->{result=page;break}
                        is Outcome.Success->{if(page.value.entries.isNotEmpty())emit(ListingEvent.Entries(page.value.entries));if(page.value.eofObserved)break}
                    }
                }
            }
        }catch(t:Throwable){primary=t;throw t}
        finally{
            val closed=withContext(NonCancellable+Dispatchers.IO){cursor?.closeAndJoin()}
            if(closed is Outcome.Failed){if(primary!=null)primary.addSuppressed(java.io.IOException("Actual Native Local listing owner retained"))else result=closed}
        }
        when(result){is Outcome.Failed->emit(ListingEvent.Incomplete(result.failure));is Outcome.Success->emit(ListingEvent.Totals(unknown()))}
        return result
    }
    private fun <T> refused():Outcome<T> = Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Exact Native Local port is not implemented for this operation"))
    override suspend fun openRead(location:Location,expected:ObjectEvidence?,offset:Long):Outcome<ContentReader>{
        if(location !is Location.Local)return refused()
        var actual:NativeLocalReader?=null
        return when(val result=io.openRead(location,expected,offset,NativeLocalReadBounds()){actual=it}){
            is Outcome.Failed->result
            is Outcome.Success->Outcome.Success(checkNotNull(actual))
        }
    }
    override suspend fun create(parent:Location,rawName:String,kind:CreationKind):Outcome<DirectoryEntry> = refused()
    override suspend fun stage(parent:Location,operationId:String):Outcome<StagedObject> = refused()
    override suspend fun openWrite(stage:StagedObject,resume:ResumePoint?):Outcome<ContentWriter> = refused()
    override suspend fun rename(source:SourceObject,parent:Location,rawName:String,destination:DestinationExpectation,guarantee:MutationGuarantee):Outcome<MutationReceipt> = refused()
    override suspend fun publish(stage:StagedObject,expected:ObjectEvidence,parent:Location,rawName:String,destination:DestinationExpectation,guarantee:MutationGuarantee):Outcome<MutationReceipt> = refused()
    override suspend fun delete(source:SourceObject,guarantee:MutationGuarantee):Outcome<MutationReceipt> = refused()
    override suspend fun setMode(source:SourceObject,mode:PosixMode):Outcome<DirectoryEntry> = refused()
    override suspend fun setOwner(source:SourceObject,uid:Int?,gid:Int?):Outcome<DirectoryEntry> = refused()
    override suspend fun setModified(source:SourceObject,time:Instant):Outcome<DirectoryEntry> = refused()
    override suspend fun createLink(parent:Location,rawName:String,target:LinkTarget,guarantee:MutationGuarantee):Outcome<DirectoryEntry> = refused()
}
