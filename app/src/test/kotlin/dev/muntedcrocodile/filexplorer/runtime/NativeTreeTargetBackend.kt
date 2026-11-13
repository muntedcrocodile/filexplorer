package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import java.net.URI
import java.nio.file.Path

/** Host TEST adapter only: an opaque document namespace over the existing real
 * inode/held-directory DiskBackend fixture. No provider or remote strong-ID claim.
 * Distinct context avoids competing with the actual private Local router. */
internal class NativeTreeTargetBackend(private val root:Path,private val disk:DiskBackend=DiskBackend()):StorageBackend by disk {
 private val grant="content://native.tree.target/root"
 fun location(path:Path):Location.Document {check(path.startsWith(root));return Location.Document(URI("content","native.tree.target",path.toString(),null).toASCIIString(),grant)}
 private fun local(v:Location):Location.Local {check(v is Location.Document&&v.grantUri==grant);val path=Path.of(URI(v.documentUri).path);check(path.startsWith(root));return Location.Local(AbsolutePath(path.toString()))}
 private fun external(v:Location)=location(Path.of((v as Location.Local).navigationPath.value))
 private fun source(v:SourceObject)=v.copy(location=local(v.location))
 private fun binding(v:DirectoryBinding)=DirectoryBinding(v.anchor.copy(location=local(v.anchor.location)),v.descendants.map{it.copy(location=local(it.location))})
 private fun stage(v:StagedObject)=v.copy(location=local(v.location))
 private fun external(v:StagedObject)=v.copy(location=external(v.location))
 private fun external(v:DirectoryEntry)=v.copy(location=external(v.location))
 private fun external(v:MutationReceipt)=v.copy(observed=v.observed?.let(::external),publicationStage=v.publicationStage?.let{it.copy(stage=external(it.stage),observedAlias=it.observedAlias?.let{a->a.copy(location=external(a.location))})})
 private inline fun <A,B> Outcome<A>.mapped(f:(A)->B):Outcome<B> =when(this){is Outcome.Failed->this;is Outcome.Success->Outcome.Success(f(value))}
 override fun accepts(location:Location)=location is Location.Document&&location.grantUri==grant
 override suspend fun inspect(location:Location)=disk.inspect(local(location)).mapped(::external)
 override suspend fun capabilities(location:Location)=disk.capabilities(local(location))
 override suspend fun parent(location:Location):Outcome<ParentNavigation>{val path=Path.of(local(location).navigationPath.value);return Outcome.Success(if(path==root)ParentNavigation.Boundary(BoundaryKind.PROVIDER_GRANT,"Controlled host fixture")else ParentNavigation.Available(location(path.parent)))}
 override suspend fun list(location:Location,emit:suspend(ListingEvent)->Unit)=disk.list(local(location)){event->emit(when(event){is ListingEvent.Entries->event.copy(entries=event.entries.map(::external));else->event})}
 override suspend fun openRead(location:Location,expected:ObjectEvidence?,offset:Long)=disk.openRead(local(location),expected,offset)
 override suspend fun create(parent:Location,rawName:String,kind:CreationKind)=disk.create(local(parent),rawName,kind).mapped(::external)
 override suspend fun create(parent:DirectoryBinding,rawName:String,kind:CreationKind,guarantee:MutationGuarantee)=disk.create(binding(parent),rawName,kind,guarantee).mapped(::external)
 override suspend fun stage(parent:Location,operationId:String)=disk.stage(local(parent),operationId).mapped(::external)
 override suspend fun stage(parent:DirectoryBinding,operationId:String,guarantee:MutationGuarantee)=disk.stage(binding(parent),operationId,guarantee).mapped(::external)
 override suspend fun openWrite(stage:StagedObject,resume:ResumePoint?)=disk.openWrite(stage(stage),resume)
 override suspend fun publish(stage:StagedObject,expected:ObjectEvidence,parent:Location,rawName:String,destination:DestinationExpectation,guarantee:MutationGuarantee)=disk.publish(stage(stage),expected,local(parent),rawName,destination,guarantee).mapped(::external)
 override suspend fun publish(stage:StagedObject,expected:ObjectEvidence,parent:DirectoryBinding,rawName:String,destination:DestinationExpectation,guarantee:MutationGuarantee)=disk.publish(stage(stage),expected,binding(parent),rawName,destination,guarantee).mapped(::external)
 override suspend fun cleanupPublishedStage(stage:StagedObject,expectedAlias:ObjectEvidence,published:SourceObject,parent:DirectoryBinding,guarantee:MutationGuarantee)=disk.cleanupPublishedStage(stage(stage),expectedAlias,source(published),binding(parent),guarantee).mapped(::external)
 override suspend fun syncDirectory(directory:DirectoryBinding)=disk.syncDirectory(binding(directory)).mapped(::external)
 override suspend fun delete(source:SourceObject,guarantee:MutationGuarantee)=disk.delete(source(source),guarantee).mapped(::external)
 override suspend fun rename(source:SourceObject,parent:Location,rawName:String,destination:DestinationExpectation,guarantee:MutationGuarantee)=disk.rename(source(source),local(parent),rawName,destination,guarantee).mapped(::external)
 override suspend fun rename(source:SourceObject,parent:DirectoryBinding,rawName:String,destination:DestinationExpectation,guarantee:MutationGuarantee)=disk.rename(source(source),binding(parent),rawName,destination,guarantee).mapped(::external)
 override suspend fun setMode(source:SourceObject,mode:PosixMode)=disk.setMode(source(source),mode).mapped(::external)
 override suspend fun setOwner(source:SourceObject,uid:Int?,gid:Int?)=disk.setOwner(source(source),uid,gid).mapped(::external)
 override suspend fun setModified(source:SourceObject,time:java.time.Instant)=disk.setModified(source(source),time).mapped(::external)
}
