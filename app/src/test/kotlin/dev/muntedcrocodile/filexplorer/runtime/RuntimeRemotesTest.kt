package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import dev.muntedcrocodile.filexplorer.remote.*
import dev.muntedcrocodile.filexplorer.jobs.FileJobJournal
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.util.IdentityHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Unexpected ${failure.code}")}
private fun <T> ConnectionResult<T>.ok():T=when(this){is ConnectionResult.Success->value;is ConnectionResult.Failed->error("Unexpected $code")}
/** Actual isolated disk IO behind injected protocol-address ports. This is route/lifetime
 * evidence ONLY, not SFTP/SMB/DAV protocol, authentication, trust or Android acceptance. */
class RuntimeRemotesTest {
 companion object {
  // Exact test-owned objects survive deliberate unknown outcomes until worker exit.
  // Dropping a fixture or unlinking its private store is not successful reconciliation.
  private val retainedAttention=java.util.concurrent.CopyOnWriteArrayList<Any>()
 }
 private class Keys:CredentialKeys {
  val keys=mutableMapOf<String,SecretKey>();var acquired=0
  override fun create(id:String)=KeyGenerator.getInstance("AES").apply{init(256)}.generateKey().also{keys[id]=it;acquired++}
  override fun existing(id:String)=keys.getValue(id).also{acquired++}
 }
 private class DiskRemote(val endpoint:RemoteEndpoint,val root:Path):StorageBackend by DiskBackend(),AutoCloseable,OwnedIoInspection {
  val disk=DiskBackend();var inspectGate:(suspend()->Unit)?=null;var readGate:(suspend()->Unit)?=null;var stageGate:(suspend(StagedObject)->Unit)?=null
  var inspectFailure:FailureCode?=null;var closeFails=false;var closed=false;var closes=0;var inspected=0;var writerCalls=0
  val readers=linkedSetOf<ContentReader>();val writers=linkedSetOf<ContentWriter>();val stages=IdentityHashMap<StagedObject,StagedObject>()
  override val id=when(endpoint.protocol){RemoteProtocol.SFTP->"sftp-v3-v1";RemoteProtocol.SMB3->"smb3-v1";RemoteProtocol.HTTPS_WEBDAV->"https-webdav-v1"}
  val ownedIo=OwnedIoRegistry(id);var inspectionFails=false
  var enableOwnedRead=false;var ownedCloseFails=false;var ownedAcquisitions=0;var ownedCloseAttempts=0
  var ownedAcquireGate:(suspend()->Unit)?=null
  var enableOwnedWriters=false;var ownedWriterCloseFails=false;var ownedWriterCloses=0;var ownedWriterOpens=0
  var ownedWriterOpenGate:(suspend()->Unit)?=null;var ownedWriteGate:(suspend()->Unit)?=null
  var ownedFinishFailure:Pair<FailureCode,Boolean>?=null
  val ownedAborted=CompletableDeferred<Unit>();val ownedChannels=mutableListOf<java.nio.channels.FileChannel>()
  override fun inspectOwnedIo(limit:Int):Outcome<OwnedIoCustodySnapshot> = if(inspectionFails)Outcome.Failed(Failure(FailureCode.IO,"Injected inspection failure"))else ownedIo.inspectOwnedIo(limit)
  override fun observedPathCapabilities()=(if(enableOwnedRead)setOf(ObservedPathVerb.READ_OWNED)else emptySet())+
   (if(enableOwnedWriters)setOf(ObservedPathVerb.READ,ObservedPathVerb.CREATE_FILE_OWNED,ObservedPathVerb.REPLACE_FILE_OWNED)else emptySet())
  override suspend fun inspectObservedFile(source:ObservedPathSource,afterOwnRead:Boolean):Outcome<DirectoryEntry>{
   val actual=entry(disk.inspect(local(source.location)).ok())
   return observedPathMismatch(actual,source,afterOwnRead)?.let{Outcome.Failed(it)}?:Outcome.Success(actual)
  }
  override suspend fun openReadObserved(source:ObservedPathSource,offset:Long)=openRead(source.location,source.expected.evidence,offset)
  override suspend fun openCreateObserved(request:ObservedPathCreateRequest,retain:suspend(ObservedPathOutput)->Unit)=ownedWriter(request,null,retain)
  override suspend fun openReplaceOwnedObserved(request:ObservedPathReplaceRequest,retain:suspend(ObservedPathOutput)->Unit)=
   ownedWriter(ObservedPathCreateRequest(request.parent,request.source.expected.rawName,request.operationId,request.source.interpretation,request.maxDirectoryEntries,request.maxPayloadBytes,request.afterOwnDirectoryRead),request.source,retain)
  private suspend fun ownedWriter(request:ObservedPathCreateRequest,replacing:ObservedPathSource?,retain:suspend(ObservedPathOutput)->Unit):Outcome<ObservedPathStreamWriter>{
   if(!enableOwnedWriters)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Owned writer not selected by fixture"))
   val slot=ownedIo.reserve(OwnedIoOperation.WRITER_PREFLIGHT).ok();ownedWriterOpens++
   val location=Location.Remote(endpoint,AbsolutePath((request.parent.location as Location.Remote).path.value.trimEnd('/')+"/"+request.rawName))
   var phase=ObservedReadState.OPEN;var failure:Failure?=null
   ownedIo.attach(slot){OwnedIoCustodyFact(slot.id,id,OwnedIoOperation.WRITER_PREFLIGHT,request.operationId,null,replacing,request.parent,location,phase,failure)}
   val writer=object:ObservedPathStreamWriter{
    var channel:java.nio.channels.FileChannel?=null;var joined=false;var attempted=false;var count=0L;var aborted=false
    suspend fun start(){
     check(!aborted)
     if(channel!=null)return
     replacing?.let{inspectObservedFile(it,false).ok()}
     val raw=java.nio.channels.FileChannel.open(path(location),*(if(replacing==null)arrayOf(StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)else arrayOf(StandardOpenOption.WRITE)))
     channel=raw;ownedChannels+=raw
     retain(ObservedPathOutput(id,request.operationId,location,interpretation=request.interpretation))
     if(replacing!=null)raw.truncate(0)
    }
    override suspend fun write(buffer:ByteArray,offset:Int,length:Int){
     require(length.toLong()<=request.maxPayloadBytes-count);start()
     withContext(NonCancellable){ownedWriteGate?.invoke();val bytes=java.nio.ByteBuffer.wrap(buffer,offset,length);while(bytes.hasRemaining())check(channel!!.write(bytes)>0);count+=length}
    }
    override suspend fun finish():ObservedPathMutationReceipt{
     ownedFinishFailure?.takeIf{!it.second}?.let{throw SftpIoException(Failure(it.first,"DO NOT EXPOSE protocol response"))}
     start();channel!!.force(true)
     ownedFinishFailure?.takeIf{it.second}?.let{throw SftpIoException(Failure(it.first,"DO NOT EXPOSE protocol response"))}
     val file=entry(disk.inspect(local(location)).ok());val parent=entry(disk.inspect(local(request.parent.location)).ok())
     return ObservedPathMutationReceipt(ObservedPathResult(ObservedPathSource(location,PathObservation.from(file),request.interpretation),ObservedPathDirectory(parent.location,PathObservation.from(parent)),listOf(ObservedPathCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_EFFECT)))
    }
    override fun abort(){aborted=true}
    override suspend fun closeAndJoin(){
     if(joined)return;check(!attempted);attempted=true;ownedWriterCloses++
     if(ownedWriterCloseFails){phase=ObservedReadState.CLOSE_FAILED;failure=Failure(FailureCode.IO,"Injected actual writer close failure");throw java.io.IOException("Injected actual writer close failure")}
     channel?.close();joined=true;phase=ObservedReadState.CLOSED;ownedIo.closed(slot)
    }
   }
   withContext(NonCancellable){ownedWriterOpenGate?.invoke()}
   return Outcome.Success(writer)
  }
  override suspend fun openReadOwnedObserved(request:ObservedReadRequest,retain:(OwnedObservedRead)->Unit):Outcome<Unit>{
   if(!enableOwnedRead)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Owned read not selected by fixture"))
   val raw=path(request.source.location)
   val slot=ownedIo.reserve(OwnedIoOperation.READ).ok()
   val owner=object:OwnedObservedReadOwner(request,id,ownedIo,slot){
    var channel:java.nio.channels.FileChannel?=null;var closeAttempted=false;var closeUnknown=false
    override suspend fun acquire():DirectoryEntry{
     channel=java.nio.channels.FileChannel.open(raw,StandardOpenOption.READ).also{ownedChannels+=it};ownedAcquisitions++
     ownedAcquireGate?.invoke();return entry(disk.inspect(local(request.source.location)).ok())
    }
    override suspend fun readActual(buffer:ByteArray,length:Int)=channel!!.read(java.nio.ByteBuffer.wrap(buffer,0,length))
    override suspend fun inspectAfter()=entry(disk.inspect(local(request.source.location)).ok())
    private fun closeActual(){
     if(closeAttempted){if(closeUnknown)throw java.io.IOException("Sticky fixture close failure");return}
     closeAttempted=true;ownedCloseAttempts++
     if(ownedCloseFails){closeUnknown=true;throw java.io.IOException("Injected actual channel close failure")}
     channel?.close()
    }
    override fun abortActual(){ownedAborted.complete(Unit);closeActual()}
    override suspend fun closeActualAndJoin()=closeActual()
   }
   return owner.open(retain)
  }
  override fun accepts(location:Location)=location is Location.Remote&&location.endpoint==endpoint
  fun path(location:Location):Path {check(accepts(location));val raw=(location as Location.Remote).path.value;require(raw.split('/').none{it in setOf(".","..")});return root.resolve(raw.removePrefix("/"))}
  fun local(location:Location)=disk.location(path(location))
  fun remote(path:Path)=Location.Remote(endpoint,AbsolutePath("/"+root.relativize(path).toString()))
  fun entry(value:DirectoryEntry)=value.copy(location=remote(disk.path(value.location)))
  override suspend fun inspect(location:Location):Outcome<DirectoryEntry>{inspected++;inspectGate?.invoke();check(!closed);inspectFailure?.let{return Outcome.Failed(Failure(it,"Injected root refusal"))};return when(val value=disk.inspect(local(location))){is Outcome.Failed->value;is Outcome.Success->Outcome.Success(entry(value.value))}}
  override suspend fun capabilities(location:Location)=disk.capabilities(local(location))
  override suspend fun parent(location:Location)=Outcome.Success(if(path(location)==root)ParentNavigation.Boundary(BoundaryKind.ENDPOINT_ROOT,"Actual-disk fixture scope")else ParentNavigation.Available(remote(path(location).parent)))
  override suspend fun list(location:Location,emit:suspend(ListingEvent)->Unit)=disk.list(local(location)){event->emit(if(event is ListingEvent.Entries)ListingEvent.Entries(event.entries.map(::entry))else event)}
  override suspend fun openRead(location:Location,expected:ObjectEvidence?,offset:Long):Outcome<ContentReader>{
   val opened=disk.openRead(local(location),expected,offset);if(opened is Outcome.Failed)return opened
   val held=(opened as Outcome.Success).value
   val reader=object:ContentReader{
    override suspend fun read(buffer:ByteArray,offset:Int,length:Int):Int{readGate?.invoke();check(!closed);return held.read(buffer,offset,length)}
    override fun close(){held.close();synchronized(readers){readers.remove(this)}}
   };synchronized(readers){readers+=reader};return Outcome.Success(reader)
  }
  override suspend fun stage(parent:Location,operationId:String):Outcome<StagedObject>{
   val actual=disk.stage(local(parent),operationId).ok();val stage=actual.copy(backendId=id,location=remote(disk.path(actual.location)))
   stages[stage]=actual;stageGate?.invoke(stage);return Outcome.Success(stage)
  }
  override suspend fun openWrite(stage:StagedObject,resume:ResumePoint?):Outcome<ContentWriter>{
   writerCalls++;check(!closed);val actual=stages[stage]?:return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original stage instance required"))
   val raw=disk.openWrite(actual,resume).ok();val writer=object:ContentWriter{
    override suspend fun write(buffer:ByteArray,offset:Int,length:Int){check(!closed);raw.write(buffer,offset,length)}
    override suspend fun checkpoint()=raw.checkpoint()
    override fun close(){raw.close();synchronized(writers){writers.remove(this)}}
   };synchronized(writers){writers+=writer};return Outcome.Success(writer)
  }
  override suspend fun create(parent:Location,rawName:String,kind:CreationKind):Outcome<DirectoryEntry> = when(val value=disk.create(local(parent),rawName,kind)){is Outcome.Failed->value;is Outcome.Success->Outcome.Success(entry(value.value))}
  override fun close(){closes++;closed=true;synchronized(readers){readers.toList()}.forEach{it.close()};synchronized(writers){writers.toList()}.forEach{it.close()};if(closeFails)throw java.io.IOException("Injected close failure; never expose this detail")}
 }
 private class Fixture(ownedMutationRouting:Boolean=false) {
  val parent=Files.createTempDirectory("runtime-routes-");val diskRoot=Files.createDirectory(parent.resolve("data"));val keys=Keys()
  private val priorOpenings=Connections.inspectOpenings().map{it.id}.toSet()
  val store=Connections.open(parent.resolve("profiles"),keys).ok()
  private val openingId=Connections.inspectOpenings().single{it.id !in priorOpenings}.id
  var nextRoot=diskRoot;var setup:(DiskRemote)->Unit={};val clients=mutableListOf<DiskRemote>();val factories=AtomicInteger()
  val remotes=RuntimeRemotes(store,RemoteBackendFactory{p->factories.incrementAndGet();val client=DiskRemote(p.endpoint,nextRoot);setup(client);clients+=client;OwnedRemoteBackend(client){client.close()}},ownedMutationRouting=ownedMutationRouting)
  val extraRemotes=mutableListOf<RuntimeRemotes>()
  val files=BackendFileWorkspace(BackendRegistry(remotes.backends))
  suspend fun profile(protocol:RemoteProtocol=RemoteProtocol.HTTPS_WEBDAV):SavedConnection {
   val pinBytes=java.io.ByteArrayOutputStream();java.io.DataOutputStream(pinBytes).apply{writeInt(11);write("ssh-ed25519".toByteArray());writeInt(32);write(ByteArray(32))}
   val pin="ssh-ed25519 "+java.util.Base64.getEncoder().encodeToString(pinBytes.toByteArray())
   val spec=ConnectionSpec(protocol,"example.invalid",if(protocol==RemoteProtocol.SFTP)22 else if(protocol==RemoteProtocol.SMB3)445 else 443,if(protocol==RemoteProtocol.SMB3)"files"else null,sshPins=if(protocol==RemoteProtocol.SFTP)listOf(pin)else emptyList())
   val p=store.create(spec,TrustApproval.EXPLICIT_CALLER_APPROVAL).ok();return ConnectionCredentials("private-account",charArrayOf('p')).use{store.replaceCredentials(p.id,p.revision,it).ok()}
  }
  fun root(p:SavedConnection)=Location.Remote(RemoteEndpoint(p.context.endpointId,p.spec.protocol,p.spec.host,p.spec.port,p.spec.share),AbsolutePath("/"))
  suspend fun done(){
   var routeHeld=false
   for(actual in listOf(remotes)+extraRemotes)try{actual.shutdown()}catch(_:RemoteRouteException){routeHeld=true}
   // Exact injected private-file delegates only. This never upgrades route/store custody.
   clients.filter{!it.closed}.forEach{it.closeFails=false;it.close()}
   clients.forEach{c->c.ownedChannels.forEach{it.close()}}
   try{store.close()}catch(error:ConnectionException){
    assertEquals(ConnectionCode.CONFLICT,error.code);assertTrue(routeHeld)
    assertTrue(Connections.inspectOpenings().any{it.id==openingId&&it.serviceLeases==1})
    retainedAttention+=this
    return // preserve the actual store/root/route; no unlink or force-close acknowledgement
   }
   assertFalse("Held remote children must prohibit service close",routeHeld)
   Files.walk(parent).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}
  }
 }
 private suspend fun fixture(ownedMutationRouting:Boolean=false,block:suspend CoroutineScope.(Fixture)->Unit)=coroutineScope{val f=Fixture(ownedMutationRouting);try{withTimeout(15000){block(f)}}finally{f.done()}}
 private fun <T> Outcome<T>.failed(code:FailureCode){assertTrue(this is Outcome.Failed);assertEquals(code,(this as Outcome.Failed).failure.code)}
 private suspend fun read(reader:ContentReader):String=reader.use{val bytes=ByteArray(256);val count=it.read(bytes);check(count>0);String(bytes,0,count)}

 private suspend fun chosenParent(f:Fixture,p:SavedConnection):ObservedPathDirectory {
  val row=f.files.inspect(f.root(p)).ok();return ObservedPathDirectory(row.location,PathObservation.from(row))
 }
 private class RefuseRetirement: kotlin.coroutines.AbstractCoroutineContextElement(Key),NegativeRetirementContext {
  companion object Key:kotlin.coroutines.CoroutineContext.Key<RefuseRetirement>
 }
 @Test fun outerNegativeRefusesBeforeRemoteHolderCancellationOrClose()=runBlocking {fixture {f->
  val profile=f.profile();val handle=f.remotes.connect(profile.context).ok();val client=f.clients.single()
  withContext(RefuseRetirement()){
   assertEquals(FailureCode.CONFLICT,(f.remotes.disconnect(handle) as Outcome.Failed).failure.code)
   try{f.remotes.shutdown();fail("Outer owner denial") }catch(error:RemoteRouteException){assertEquals(FailureCode.CONFLICT,error.code)}
  }
  assertFalse(client.closed);assertEquals(0,client.closes)
  assertEquals(RemoteRoutePhase.ACTIVE,f.remotes.states.value.getValue(handle).phase)
  f.remotes.disconnect(handle).ok();assertEquals(1,client.closes)
 }}
 @Test fun ordinaryServiceActionCanDisconnectResourceWithoutClosingItsApplicationOwner()=runBlocking {fixture {f->
  val profile=f.profile();val handle=f.remotes.connect(profile.context).ok();val client=f.clients.single()
  val assembly=RuntimeAssembly({f.parent.resolve("outer-runtime")},{listOf(DiskBackend())},{FileJobJournal(it.resolve("host"))},keys=Keys())
  val owner=ApplicationRuntimeOwner(assembly)
  try{
   val runtime=owner.open().ok()
   runtime.withServices{f.remotes.disconnect(handle).ok()}
   assertEquals(1,client.closes);assertEquals(RuntimePhase.OPEN,owner.state.value.phase)
  }finally{owner.shutdown().ok()}
 }}
 @Test fun concreteCanonicalFactoriesUseJoinedEmptyOwnerRetirementWithoutNetwork()=runBlocking {fixture {f->
  for(protocol in RemoteProtocol.entries){
   val profile=f.profile(protocol);val actual=f.store.prepare(profile.id).ok()
   try{
    val owned=when(protocol){
     RemoteProtocol.SFTP->OwnedRemoteBackend.canonical(SftpStorageBackend.configuredCanonical(listOf(actual.sftp!!)))
     RemoteProtocol.SMB3->OwnedRemoteBackend.canonical(SmbStorageBackend.configuredCanonical(listOf(actual.smb!!)))
     RemoteProtocol.HTTPS_WEBDAV->OwnedRemoteBackend.canonical(WebDavStorageBackend.configuredCanonical(listOf(actual.webDav!!)))
    }
    try{owned.close();fail("Canonical signal/legacy close cannot stand in for join") }catch(_:IllegalStateException){}
    owned.closeAndJoin().ok();owned.closeAndJoin().ok()
    assertTrue((owned.backend as OwnedIoInspection).inspectOwnedIo(1).ok().entries.isEmpty())
   }finally{actual.close()}
  }
 }}
 @Test fun productionMutationGateRefusesBeforeWriterOpeningOrAttemptRegistration()=runBlocking{fixture{f->
  f.setup={it.enableOwnedWriters=true};val p=f.profile();val route=f.remotes.connect(p.context).ok()
  val port=f.remotes.backends.single{it.accepts(f.root(p))}
  val request=ObservedPathCreateRequest(chosenParent(f,p),"out","closed-gate",ObservedPathInterpretation.REPORTED_REGULAR_FILE,128,128)
  assertTrue(port.observedPathCapabilities().isEmpty())
  port.openCreateObserved(request){error("No result before admission")}.failed(FailureCode.UNSUPPORTED)
  assertEquals(0,f.clients.single().ownedWriterOpens);assertTrue(f.remotes.states.value.getValue(route).attempts.isEmpty())
  assertFalse(Files.exists(f.diskRoot.resolve("out")))
 }}
 @Test fun ownedWriterPinsActualHolderAndCreatesOnlyOnExplicitWriteWithRealReadback()=runBlocking{fixture(true){f->
  f.setup={it.enableOwnedWriters=true};val p=f.profile();val route=f.remotes.connect(p.context).ok();val actual=f.clients.single()
  val port=f.remotes.backends.single{it.accepts(f.root(p))};val request=ObservedPathCreateRequest(chosenParent(f,p),"out","owned-create",ObservedPathInterpretation.REPORTED_REGULAR_FILE,128,128)
  var output:ObservedPathOutput?=null
  val writer=port.openCreateObserved(request){output=it;assertEquals(it.location,f.remotes.states.value.getValue(route).attempts.single().actual)}.ok()
  assertEquals(1,f.remotes.states.value.getValue(route).streams);assertFalse(Files.exists(f.diskRoot.resolve("out")));assertNull(output)
  writer.write("actual bytes".toByteArray());val receipt=writer.finish();writer.closeAndJoin()
  assertEquals(output!!.location,receipt.result.actual!!.location);assertEquals(0,f.remotes.states.value.getValue(route).streams)
  val row=port.inspectObservedFile(receipt.result.actual!!).ok()
  assertEquals("actual bytes",read(port.openReadObserved(ObservedPathSource(row.location,PathObservation.from(row))).ok()))
  assertEquals(1,actual.ownedWriterCloses);assertTrue(actual.ownedIo.inspectOwnedIo().ok().entries.isEmpty())
  // Exact effect custody remains; no implicit durable adoption/disposal is implemented.
  assertEquals(output!!.location,f.remotes.states.value.getValue(route).attempts.single().actual)
 }}
 @Test fun ownedReplacementStaysNontruncatingUntilWriteAndContinuesOriginalHolderAfterProfileEdit()=runBlocking{fixture(true){f->
  Files.writeString(f.diskRoot.resolve("target"),"original target")
  f.setup={it.enableOwnedWriters=true};val p=f.profile();val route=f.remotes.connect(p.context).ok()
  val port=f.remotes.backends.single{it.accepts(f.root(p))};val location=Location.Remote(f.root(p).endpoint,AbsolutePath("/target"));val row=f.files.inspect(location).ok()
  val writer=port.openReplaceOwnedObserved(ObservedPathReplaceRequest(ObservedPathSource(location,PathObservation.from(row)),chosenParent(f,p),"owned-replace",128,128)){}.ok()
  assertEquals("original target",Files.readString(f.diskRoot.resolve("target")))
  ConnectionCredentials("new-account",charArrayOf('n')).use{f.store.replaceCredentials(p.id,p.revision,it).ok()};f.remotes.refreshContexts()
  assertEquals(RemoteRoutePhase.NO_NEW_CALLS,f.remotes.states.value.getValue(route).phase)
  writer.write("new".toByteArray());writer.finish();writer.closeAndJoin()
  assertEquals("new",Files.readString(f.diskRoot.resolve("target")));assertEquals(1,f.clients.size)
  assertEquals(0,f.remotes.states.value.getValue(route).streams)
 }}
 @Test fun cancelledOwnedWriterOpeningCapturesLateWriterAndJoinsBeforeReturningCancellation()=runBlocking{fixture(true){f->
  val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
  f.setup={it.enableOwnedWriters=true;it.ownedWriterOpenGate={entered.complete(Unit);release.await()}}
  val p=f.profile();val route=f.remotes.connect(p.context).ok();val port=f.remotes.backends.single{it.accepts(f.root(p))}
  val request=ObservedPathCreateRequest(chosenParent(f,p),"late","late-open",ObservedPathInterpretation.REPORTED_REGULAR_FILE,128,128)
  val opening=launch{port.openCreateObserved(request){error("No write")}}
  entered.await();opening.cancel();assertFalse(opening.isCompleted);assertEquals(1,f.clients.single().ownedIo.inspectOwnedIo().ok().entries.size)
  release.complete(Unit);opening.join();assertTrue(opening.isCancelled)
  assertEquals(1,f.clients.single().ownedWriterCloses);assertTrue(f.clients.single().ownedIo.inspectOwnedIo().ok().entries.isEmpty())
  assertEquals(0,f.remotes.states.value.getValue(route).streams);assertFalse(Files.exists(f.diskRoot.resolve("late")))
 }}
 @Test fun ownedWriterCloseFailureCannotBecomeLaterDelegateNoOpOrReplacementRoute()=runBlocking{fixture(true){f->
  f.setup={it.enableOwnedWriters=true;it.ownedWriterCloseFails=true};val p=f.profile();val route=f.remotes.connect(p.context).ok()
  val port=f.remotes.backends.single{it.accepts(f.root(p))};val request=ObservedPathCreateRequest(chosenParent(f,p),"held","held-writer",ObservedPathInterpretation.REPORTED_REGULAR_FILE,128,128)
  val writer=port.openCreateObserved(request){}.ok();writer.write("partial".toByteArray())
  repeat(2){try{writer.closeAndJoin();fail("Unconfirmed close accepted")}catch(error:RemoteRouteException){assertEquals(FailureCode.IO,error.code)}}
  val actual=f.clients.single();actual.ownedWriterCloseFails=false
  try{writer.closeAndJoin();fail("Later no-op close upgraded custody")}catch(_:RemoteRouteException){}
  assertEquals(1,actual.ownedWriterCloses);assertTrue(actual.ownedChannels.single().isOpen)
  assertEquals(1,f.remotes.states.value.getValue(route).streams);assertEquals(RemoteRoutePhase.CLOSE_FAILED,f.remotes.states.value.getValue(route).phase)
  f.remotes.connect(p.context).failed(FailureCode.CONFLICT)
 }}
 @Test fun ownedWriterKnownOutputSurvivesRejectedConsumerCallbackWithoutReplayOrCleanup()=runBlocking{fixture(true){f->
  f.setup={it.enableOwnedWriters=true};val p=f.profile();val route=f.remotes.connect(p.context).ok();val port=f.remotes.backends.single{it.accepts(f.root(p))}
  val parent=chosenParent(f,p);val request=ObservedPathCreateRequest(parent,"callback","callback-held",ObservedPathInterpretation.REPORTED_REGULAR_FILE,128,128)
  var actual:ObservedPathOutput?=null
  val writer=port.openCreateObserved(request){actual=it;throw java.io.IOException("Injected actual consumer journal failure")}.ok()
  try{writer.write("not replayed".toByteArray());fail("Rejected custody callback cannot report write success")}catch(_:RemoteRouteException){}
  val known=checkNotNull(actual);assertEquals("callback-held",known.operationId);assertEquals(port.id,known.backendId)
  val attempt=f.remotes.states.value.getValue(route).attempts.single();assertEquals(known.location,attempt.actual);assertEquals(parent.location,attempt.requestedParent)
  writer.closeAndJoin();assertTrue(Files.exists(f.diskRoot.resolve("callback")));assertEquals(0,Files.size(f.diskRoot.resolve("callback")))
  try{writer.write("no replay".toByteArray());fail("Closed writer accepted replay")}catch(_:RemoteRouteException){}
  assertEquals(0,Files.size(f.diskRoot.resolve("callback")));assertEquals(1,f.clients.single().ownedWriterCloses)
 }}
 @Test fun observedWriterPreservesTypedRefusalAndAcknowledgedEffectAmbiguityWithoutLibraryText()=runBlocking{
  for((code,effect) in listOf(FailureCode.CHANGED to false,FailureCode.UNSUPPORTED to false,FailureCode.AMBIGUOUS_OUTCOME to true))fixture(true){f->
   f.setup={it.enableOwnedWriters=true;it.ownedFinishFailure=code to effect}
   val p=f.profile();val route=f.remotes.connect(p.context).ok();val port=f.remotes.backends.single{it.accepts(f.root(p))}
   val request=ObservedPathCreateRequest(chosenParent(f,p),"classified","typed-error",ObservedPathInterpretation.REPORTED_REGULAR_FILE,128,128)
   var output:ObservedPathOutput?=null;val writer=port.openCreateObserved(request){output=it}.ok()
   try{writer.finish();fail("Typed backend failure cannot succeed")}catch(error:RemoteRouteException){
    assertEquals(code,error.code);assertFalse(error.message!!.contains("DO NOT EXPOSE"));assertNull(error.cause)
   }
   assertEquals(effect,Files.exists(f.diskRoot.resolve("classified")))
   assertEquals(output?.location,f.remotes.states.value.getValue(route).attempts.single().actual)
   if(effect){assertNotNull(output);assertEquals(0,Files.size(f.diskRoot.resolve("classified")))}else assertNull(output)
   writer.closeAndJoin();assertEquals(1,f.clients.single().ownedWriterCloses)
  }
 }
 @Test fun disconnectAbortsOwnedWriterAndJoinsDelayedActualWriteWithoutCancellingCallerWorker()=runBlocking{fixture(true){f->
  val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
  f.setup={it.enableOwnedWriters=true;it.ownedWriteGate={entered.complete(Unit);release.await()}}
  val p=f.profile();val route=f.remotes.connect(p.context).ok();val port=f.remotes.backends.single{it.accepts(f.root(p))}
  val request=ObservedPathCreateRequest(chosenParent(f,p),"during","disconnect-write",ObservedPathInterpretation.REPORTED_REGULAR_FILE,128,128)
  val writer=port.openCreateObserved(request){}.ok();var alive=false
  val work=async{try{writer.write("late bytes".toByteArray());error("Write should be disconnected")}catch(error:RemoteRouteException){assertEquals(FailureCode.DISCONNECTED,error.code)};currentCoroutineContext().ensureActive();alive=true}
  entered.await();val closing=async{f.remotes.disconnect(route)};delay(20);assertFalse(closing.isCompleted)
  release.complete(Unit);work.await();closing.await().ok();assertTrue(alive)
  assertEquals("late bytes",Files.readString(f.diskRoot.resolve("during")));assertEquals(0,f.remotes.states.value.getValue(route).streams)
  assertEquals(RemoteRoutePhase.CLOSED_HELD,f.remotes.states.value.getValue(route).phase)
 }}

 @Test fun actualOwnedIoReservationsPinOriginalClosedHolderUntilKnownRetirementWithoutCloseReplay()=runBlocking{fixture{f->
  val profile=f.profile();val handle=f.remotes.connect(profile.context).ok();val first=f.clients.single()
  val reservation=first.ownedIo.reserve(OwnedIoOperation.READ).ok()
  val port=f.remotes.backends.single{it.accepts(f.root(profile))} as OwnedIoInspection
  assertEquals(reservation.id,port.inspectOwnedIo().ok().entries.single().owner)
  f.remotes.disconnect(handle).failed(FailureCode.AMBIGUOUS_OUTCOME)
  assertEquals(RemoteRoutePhase.CLOSED_HELD,f.remotes.states.value.getValue(handle).phase)
  assertEquals(reservation.id,port.inspectOwnedIo().ok().entries.single().owner)
  f.remotes.connect(profile.context).failed(FailureCode.CONFLICT);assertEquals(1,first.closes)
  // This reservation never allocated a descriptor; its actual registry confirms safe release.
  first.ownedIo.closed(reservation);f.remotes.disconnect(handle).ok();assertEquals(1,first.closes)
  assertTrue(port.inspectOwnedIo().ok().entries.isEmpty())
  val next=f.remotes.connect(profile.context).ok();assertNotEquals(handle,next)
  val second=f.clients.last();val nextReservation=second.ownedIo.reserve(OwnedIoOperation.READ).ok()
  assertEquals(nextReservation.id,port.inspectOwnedIo().ok().entries.single().owner)
  assertNotEquals(reservation.id,nextReservation.id);second.ownedIo.closed(nextReservation)
 }}

 @Test fun failedOwnedInspectionCannotBeUpgradedByLaterBackendCloseNoOpOrEmptySnapshot()=runBlocking{fixture{f->
  val profile=f.profile();val handle=f.remotes.connect(profile.context).ok();val actual=f.clients.single()
  actual.inspectionFails=true;f.remotes.disconnect(handle).failed(FailureCode.IO)
  assertEquals(RemoteRoutePhase.CLOSE_FAILED,f.remotes.states.value.getValue(handle).phase)
  actual.inspectionFails=false;f.remotes.disconnect(handle).failed(FailureCode.IO)
  assertEquals(1,actual.closes);f.remotes.connect(profile.context).failed(FailureCode.CONFLICT)
  val port=f.remotes.backends.single{it.accepts(f.root(profile))} as OwnedIoInspection
  assertTrue(port.inspectOwnedIo().ok().entries.isEmpty())
  assertEquals(RemoteRoutePhase.CLOSE_FAILED,f.remotes.states.value.getValue(handle).phase)
 }}

 @Test fun ownedReadCapturesBeforeActualFileOpenAndRetainsOriginalStreamAcrossProfileEdit()=runBlocking{fixture{f->
  Files.writeString(f.diskRoot.resolve("chosen"),"actual bound stream")
  f.setup={it.enableOwnedRead=true};val profile=f.profile();val handle=f.remotes.connect(profile.context).ok();val actual=f.clients.single()
  val location=Location.Remote(f.root(profile).endpoint,AbsolutePath("/chosen"));val row=f.files.inspect(location).ok()
  val request=ObservedReadRequest(ObservedPathSource(location,PathObservation.from(row)),java.time.Instant.EPOCH,128)
  var captured:OwnedObservedRead?=null
  f.files.openReadObserved(request){captured=it;assertEquals(0,actual.ownedAcquisitions);assertEquals(ObservedReadState.OPENING,it.snapshot().state)}.ok()
  val lease=checkNotNull(captured);assertEquals(1,actual.ownedAcquisitions)
  assertEquals(lease.id,(f.remotes.backends.single{it.accepts(location)} as OwnedIoInspection).inspectOwnedIo().ok().entries.single().read!!.id)
  ConnectionCredentials("changed-user",charArrayOf('n')).use{f.store.replaceCredentials(profile.id,profile.revision,it).ok()};f.remotes.refreshContexts()
  assertEquals(RemoteRoutePhase.NO_NEW_CALLS,f.remotes.states.value.getValue(handle).phase)
  val bytes=ByteArray(64);val count=lease.read(bytes);assertEquals("actual bound stream",String(bytes,0,count));assertEquals(-1,lease.read(bytes))
  val receipt=lease.finish().ok();assertEquals(request,receipt.request);assertEquals(lease.id,receipt.id);assertTrue(receipt.eofObserved)
  lease.closeAndJoin().ok();assertEquals(0,f.remotes.states.value.getValue(handle).streams)
  assertTrue(actual.ownedIo.inspectOwnedIo().ok().entries.isEmpty());assertEquals(1,actual.ownedCloseAttempts)
 }}

 @Test fun cancelledOwnedOpeningJoinsActualLateAcquisitionAndNeverRebindsItsLease()=runBlocking{fixture{f->
  Files.writeString(f.diskRoot.resolve("chosen"),"actual delayed open")
  val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
  f.setup={it.enableOwnedRead=true;it.ownedAcquireGate={entered.complete(Unit);release.await()}}
  val profile=f.profile();val handle=f.remotes.connect(profile.context).ok();val actual=f.clients.single()
  val location=Location.Remote(f.root(profile).endpoint,AbsolutePath("/chosen"));val row=f.files.inspect(location).ok()
  var captured:OwnedObservedRead?=null
  val opening=launch{f.files.openReadObserved(ObservedReadRequest(ObservedPathSource(location,PathObservation.from(row)),java.time.Instant.EPOCH,128)){captured=it}}
  entered.await();opening.cancel();actual.ownedAborted.await();assertFalse(opening.isCompleted)
  assertNotNull(captured);assertEquals(1,f.remotes.states.value.getValue(handle).streams)
  release.complete(Unit);opening.join();assertTrue(opening.isCancelled)
  assertEquals(ObservedReadState.CLOSED,captured!!.snapshot().state)
  assertTrue(actual.ownedIo.inspectOwnedIo().ok().entries.isEmpty());assertEquals(0,f.remotes.states.value.getValue(handle).streams)
 }}

 @Test fun failedOwnedReadCloseRetainsActualLeaseAndCannotBecomeLaterNoOpSuccess()=runBlocking{fixture{f->
  Files.writeString(f.diskRoot.resolve("chosen"),"actual retained file")
  f.setup={it.enableOwnedRead=true;it.ownedCloseFails=true};val profile=f.profile();val handle=f.remotes.connect(profile.context).ok();val actual=f.clients.single()
  val location=Location.Remote(f.root(profile).endpoint,AbsolutePath("/chosen"));val row=f.files.inspect(location).ok()
  var lease:OwnedObservedRead?=null
  f.files.openReadObserved(ObservedReadRequest(ObservedPathSource(location,PathObservation.from(row)),java.time.Instant.EPOCH,128)){lease=it}.ok()
  lease!!.closeAndJoin().failed(FailureCode.IO);assertTrue(actual.ownedChannels.single().isOpen)
  val port=f.remotes.backends.single{it.accepts(location)} as OwnedIoInspection
  assertEquals(lease!!.id,port.inspectOwnedIo().ok().entries.single().read!!.id)
  assertEquals(RemoteRoutePhase.CLOSE_FAILED,f.remotes.states.value.getValue(handle).phase)
  actual.ownedCloseFails=false;lease!!.closeAndJoin().failed(FailureCode.IO);assertEquals(1,actual.ownedCloseAttempts)
  f.remotes.disconnect(handle).failed(FailureCode.IO);f.remotes.connect(profile.context).failed(FailureCode.CONFLICT)
  assertEquals(1,f.remotes.states.value.getValue(handle).streams)
 }}

 @Test fun exactRootOpeningCannotAdoptReconnectedHolderOrForeignHandle()=runBlocking{fixture{f->
  val profile=f.profile();val first=f.remotes.connect(profile.context).ok()
  val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
  val opening=async{f.remotes.withExactRoot(first){root->entered.complete(Unit);release.await();Outcome.Success(root.location)}}
  entered.await();f.remotes.disconnect(first).ok()
  val factories=f.factories.get();f.remotes.connect(profile.context).failed(FailureCode.CONFLICT);assertEquals(factories,f.factories.get())
  release.complete(Unit);assertEquals(f.root(profile),opening.await().ok())
  val second=f.remotes.connect(profile.context).ok();val inspected=f.clients.last().inspected
  f.remotes.withExactRoot<Unit>(first){error("Retired handle must not invoke action")}.failed(FailureCode.NOT_FOUND)
  f.remotes.withExactRoot<Unit>(RemoteRouteHandle(java.util.UUID.randomUUID().toString())){error("Foreign handle must not invoke action")}.failed(FailureCode.NOT_FOUND)
  assertEquals(inspected,f.clients.last().inspected);assertNotEquals(first,second)
 }}
 @Test fun chosenRootReplacementRefusesBeforeActionWithoutRefreshingItsIdentity()=runBlocking{fixture{f->
  val profile=f.profile();val route=f.remotes.connect(profile.context).ok();val original=f.remotes.states.value.getValue(route).root!!
  Files.move(f.diskRoot,f.parent.resolve("original-root"));Files.createDirectory(f.diskRoot)
  f.remotes.withExactRoot<Unit>(route){error("Replacement must not be opened")}.failed(FailureCode.CHANGED)
  assertEquals(original,f.remotes.states.value.getValue(route).root)
 }}
 @Test fun actualExactRootCreatesControllerTabWithOriginalDirectoryIdentity()=runBlocking{fixture{f->
  Files.writeString(f.diskRoot.resolve("雪%25"),"real bytes");val profile=f.profile();val route=f.remotes.connect(profile.context).ok()
  val controller=dev.muntedcrocodile.filexplorer.workspace.WorkspaceController.open(f.files,dev.muntedcrocodile.filexplorer.workspace.FileWorkspaceStore(f.parent.resolve("workspace"))).ok()
  try {
   val tab=f.remotes.withExactRoot(route){root->controller.openTab(root.location,root.evidence.objectToken?.let{DirectoryIdentity(root.location,it)})}.ok()
   val actual=controller.state.value.tabs.single{it.state.id==tab}
   assertEquals(f.root(profile),actual.state.navigation.current);assertEquals(listOf("雪%25"),actual.listing.entries.map{it.rawName})
   assertEquals(f.remotes.states.value.getValue(route).root!!.evidence.objectToken,actual.listing.directoryIdentity!!.objectToken)
   val wrong=DirectoryIdentity(f.root(profile),"not-the-selected-directory")
   controller.openTab(f.root(profile),wrong).failed(FailureCode.CHANGED);assertEquals(1,controller.state.value.tabs.size)
  } finally {controller.shutdown()}
 }}

 @Test fun allThreeProtocolPortsUseActualDiskBytesAndStableExactRevisionContext()=runBlocking{fixture{f->
  Files.writeString(f.diskRoot.resolve(".雪%20"),"actual disk payload")
  assertEquals(0,f.factories.get());assertTrue(f.remotes.states.value.isEmpty());assertTrue(f.remotes.availability is CapabilitySupport.Unavailable)
  for(protocol in RemoteProtocol.entries){
   val p=f.profile(protocol);val root=f.root(p);f.files.inspect(root).failed(FailureCode.DISCONNECTED);val route=f.remotes.connect(p.context).ok()
   assertEquals(root,f.remotes.states.value.getValue(route).root!!.location);assertEquals(RemoteRoutePhase.ACTIVE,f.remotes.states.value.getValue(route).phase)
   val rows=mutableListOf<DirectoryEntry>();f.files.list(root){if(it is ListingEvent.Entries)rows+=it.entries}.ok();assertEquals(listOf(".雪%20"),rows.map{it.rawName})
   assertEquals(p.context.endpointId,(rows.single().location as Location.Remote).endpoint.id);assertEquals("actual disk payload",read(f.files.openRead(rows.single().location,rows.single().evidence).ok()))
   assertTrue(f.files.parent(root).ok() is ParentNavigation.Boundary);f.remotes.disconnect(route).ok();assertTrue(f.remotes.states.value.isEmpty())
  };assertEquals(3,f.factories.get())
 }}
 @Test fun unqualifiedTamperedAndOtherRevisionEndpointsRefuseBeforeChildCalls()=runBlocking{fixture{f->
  val p=f.profile();val root=f.root(p);f.remotes.connect(p.context).ok();val child=f.clients.single();val calls=child.inspected
  f.files.inspect(root.copy(endpoint=root.endpoint.copy(id=EndpointId(p.id)))).failed(FailureCode.UNSUPPORTED)
  f.files.inspect(root.copy(endpoint=root.endpoint.copy(port=8443))).failed(FailureCode.DISCONNECTED)
  f.files.inspect(root.copy(endpoint=root.endpoint.copy(id=ConnectionAccountContext(p.id,p.revision+1).endpointId))).failed(FailureCode.DISCONNECTED)
  assertEquals(calls,child.inspected);assertEquals(1,f.factories.get())
 }}
 @Test fun probingRouteIsNotVisibleThroughSharedFacadeAndChangedRevisionNeverActivates()=runBlocking{fixture{f->
  val p=f.profile();val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();f.setup={it.inspectGate={entered.complete(Unit);release.await()}}
  val connecting=async{f.remotes.connect(p.context)};entered.await();assertEquals(RemoteRoutePhase.PROBING,f.remotes.states.value.values.single().phase)
  f.files.inspect(f.root(p)).failed(FailureCode.DISCONNECTED);assertEquals(1,f.clients.single().inspected)
  ConnectionCredentials("replacement",charArrayOf('q')).use{f.store.replaceCredentials(p.id,p.revision,it).ok()};release.complete(Unit)
  connecting.await().failed(FailureCode.CHANGED);assertTrue(f.clients.single().closed);assertTrue(f.remotes.states.value.isEmpty())
 }}
 @Test fun sourceChangeChecksRemainExactAcrossExplicitReconnectSameRevision()=runBlocking{fixture{f->
  val path=Files.writeString(f.diskRoot.resolve("file"),"original");val p=f.profile();val root=f.root(p);val first=f.remotes.connect(p.context).ok();val location=root.copy(path=AbsolutePath("/file"));val expected=f.files.inspect(location).ok().evidence
  f.remotes.disconnect(first).ok();f.files.inspect(location).failed(FailureCode.DISCONNECTED);Files.writeString(path,"changed actual bytes")
  val second=f.remotes.connect(p.context).ok();assertNotEquals(first,second);assertEquals(root,f.remotes.states.value.getValue(second).root!!.location)
  f.files.openRead(location,expected).failed(FailureCode.CHANGED)
  assertEquals("changed actual bytes",read(f.files.openRead(location,f.files.inspect(location).ok().evidence).ok()))
 }}
 @Test fun accountEditStopsNewCallsButAlreadyAcquiredReaderStaysOnOriginalHolder()=runBlocking{fixture{f->
  Files.writeString(f.diskRoot.resolve("file"),"original account bytes");val p=f.profile();val route=f.remotes.connect(p.context).ok();val location=f.root(p).copy(path=AbsolutePath("/file"));val reader=f.files.openRead(location,f.files.inspect(location).ok().evidence).ok()
  val next=ConnectionCredentials("new-account",charArrayOf('q')).use{f.store.replaceCredentials(p.id,p.revision,it).ok()};f.remotes.refreshContexts()
  assertEquals(RemoteRoutePhase.NO_NEW_CALLS,f.remotes.states.value.getValue(route).phase);f.files.inspect(location).failed(FailureCode.DISCONNECTED)
  val other=Files.createDirectory(f.parent.resolve("other account"));Files.writeString(other.resolve("file"),"different account bytes");f.nextRoot=other
  val newRoute=f.remotes.connect(next.context).ok();assertNotEquals(f.root(p).endpoint.id,f.root(next).endpoint.id)
  assertEquals("original account bytes",read(reader));assertEquals("different account bytes",read(f.files.openRead(f.root(next).copy(path=AbsolutePath("/file")),null).ok()))
  assertEquals(0,f.remotes.states.value.getValue(route).streams);f.remotes.disconnect(route).ok();f.remotes.disconnect(newRoute).ok()
 }}
 @Test fun disconnectCancelsAndJoinsBlockedReaderAndClosesActualDiskHandle()=runBlocking{fixture{f->
  Files.writeString(f.diskRoot.resolve("file"),"bytes");val p=f.profile();val entered=CompletableDeferred<Unit>();f.setup={it.readGate={entered.complete(Unit);awaitCancellation()}}
  val route=f.remotes.connect(p.context).ok();val reader=f.files.openRead(f.root(p).copy(path=AbsolutePath("/file")),null).ok();val job=async{runCatching{reader.read(ByteArray(8))}};entered.await()
  f.remotes.disconnect(route).ok();assertEquals(FailureCode.DISCONNECTED,(job.await().exceptionOrNull() as RemoteRouteException).code);assertFalse(job.isCancelled);assertTrue(f.clients.single().readers.isEmpty());assertTrue(f.remotes.states.value.isEmpty())
  try{reader.read(ByteArray(8));fail("Closed holder read accepted")}catch(e:RemoteRouteException){assertEquals(FailureCode.DISCONNECTED,e.code)}
 }}
 @Test fun originalStageInstanceCannotResolveIntoReconnectedSameContext()=runBlocking{fixture{f->
  val p=f.profile(RemoteProtocol.SFTP);val root=f.root(p);val route=f.remotes.connect(p.context).ok();val port=f.remotes.backends.single{it.accepts(root)};val stage=port.stage(root,"stage-owner").ok()
  val path=f.clients.single().path(stage.location);assertTrue(Files.exists(path));port.openWrite(stage.copy(),null).failed(FailureCode.UNSUPPORTED)
  assertEquals(0,f.clients.single().writerCalls);f.remotes.disconnect(route).ok();assertEquals(RemoteRoutePhase.CLOSED_HELD,f.remotes.states.value.getValue(route).phase)
  f.remotes.connect(p.context).ok();port.openWrite(stage,null).failed(FailureCode.DISCONNECTED);assertEquals(0,f.clients.last().writerCalls);assertTrue(Files.exists(path))
  assertEquals(stage.location,f.remotes.states.value.getValue(route).attempts.single().actual)
  try{f.remotes.shutdown();fail("Unreconciled partial discarded")}catch(_:RemoteRouteException){}
 }}
 @Test fun stageWriterUsesExactOriginalBackendAndRealBytesNeverInventsPublicationDurability()=runBlocking{fixture{f->
  val p=f.profile(RemoteProtocol.SMB3);val root=f.root(p);val route=f.remotes.connect(p.context).ok();val port=f.remotes.backends.single{it.accepts(root)};val stage=port.stage(root,"write-owner").ok()
  port.openWrite(stage,null).ok().use{it.write("actual written bytes".toByteArray());it.checkpoint()}
  assertEquals("actual written bytes",Files.readString(f.clients.single().path(stage.location)));port.openWrite(stage,null).failed(FailureCode.UNSUPPORTED)
  assertEquals(RemoteAttemptPhase.RETAINED_PARTIAL,f.remotes.states.value.getValue(route).attempts.single().phase)
  val rootEntry=f.files.inspect(root).ok();val binding=DirectoryBinding(DirectoryIdentity(root,rootEntry.evidence.objectToken!!))
  port.stage(binding,"bound-output",MutationGuarantee.CHECKED).failed(FailureCode.UNSUPPORTED);assertTrue(port.observedPathCapabilities().isEmpty())
 }}
 @Test fun cancelledStageAttemptKeepsUnknownEffectAndParentWithoutGuessingRandomAddress()=runBlocking{fixture{f->
  val p=f.profile(RemoteProtocol.SFTP);val entered=CompletableDeferred<Unit>();f.setup={it.stageGate={entered.complete(Unit);awaitCancellation()}}
  val route=f.remotes.connect(p.context).ok();val root=f.root(p);val port=f.remotes.backends.single{it.accepts(root)};val job=launch{port.stage(root,"cancel-stage")};entered.await();job.cancelAndJoin()
  val attempt=f.remotes.states.value.getValue(route).attempts.single();assertEquals(RemoteAttemptPhase.UNKNOWN_REMOTE_EFFECT,attempt.phase);assertNull(attempt.actual);assertEquals(root,attempt.requested);assertEquals("cancel-stage",attempt.operationId)
  assertEquals(1,Files.list(f.diskRoot).use{it.count()});f.remotes.disconnect(route).ok();assertEquals(RemoteRoutePhase.CLOSED_HELD,f.remotes.states.value.getValue(route).phase)
 }}
 @Test fun firstCloseFailureIsStickyAndCannotBeErasedByLaterNoOpClose()=runBlocking{fixture{f->
  val p=f.profile();f.setup={it.closeFails=true};val route=f.remotes.connect(p.context).ok()
  f.remotes.disconnect(route).failed(FailureCode.IO);assertEquals(RemoteRoutePhase.CLOSE_FAILED,f.remotes.states.value.getValue(route).phase);assertEquals(1,f.clients.single().closes)
  f.clients.single().closeFails=false;f.remotes.disconnect(route).failed(FailureCode.IO);f.remotes.connect(p.context).failed(FailureCode.CONFLICT);assertEquals(1,f.clients.single().closes)
  try{f.remotes.shutdown();fail("Failed closure released")}catch(_:RemoteRouteException){}
 }}
 @Test fun failedProbeClosesAcquiredClientAndStalePrepareDoesNotConstructClient()=runBlocking{fixture{f->
  val p=f.profile();f.setup={it.inspectFailure=FailureCode.DENIED};f.remotes.connect(p.context).failed(FailureCode.DENIED);assertEquals(1,f.clients.single().closes);assertTrue(f.remotes.states.value.isEmpty())
  val updated=ConnectionCredentials("new",charArrayOf('q')).use{f.store.replaceCredentials(p.id,p.revision,it).ok()};f.remotes.connect(p.context).failed(FailureCode.CHANGED);assertEquals(1,f.factories.get())
  f.setup={};f.remotes.connect(updated.context).ok()
 }}
 @Test fun repeatedCleanReconnectDoesNotExhaustHolderCapacity()=runBlocking{fixture{f->
  val p=f.profile();repeat(40){val h=f.remotes.connect(p.context).ok();f.remotes.disconnect(h).ok()};assertTrue(f.remotes.states.value.isEmpty());assertEquals(40,f.clients.size)
 }}
 @Test fun concurrentSameContextConnectIsReservedBeforeBackendConstructionCompletes()=runBlocking{fixture{f->
  val p=f.profile();val entered=CompletableDeferred<Unit>();val release=java.util.concurrent.CountDownLatch(1)
  f.setup={entered.complete(Unit);check(release.await(5,java.util.concurrent.TimeUnit.SECONDS))}
  val first=async{f.remotes.connect(p.context)}
  try{entered.await();f.remotes.connect(p.context).failed(FailureCode.CONFLICT);assertEquals(1,f.factories.get())}finally{release.countDown()}
  first.await().ok();assertEquals(1,f.remotes.states.value.size)
 }}
 @Test fun disconnectDuringPrivateProbeJoinsOnlyScopedCallWithoutKillingCaller()=runBlocking{fixture{f->
  val p=f.profile();val entered=CompletableDeferred<Unit>();f.setup={it.inspectGate={entered.complete(Unit);awaitCancellation()}}
  val connect=async{f.remotes.connect(p.context)};entered.await();val route=f.remotes.states.value.keys.single()
  f.remotes.disconnect(route).ok();connect.await().failed(FailureCode.DISCONNECTED);assertFalse(connect.isCancelled);assertTrue(f.remotes.states.value.isEmpty())
 }}
 private class Delivery:CoroutineDispatcher(){val queue=LinkedBlockingQueue<Runnable>();override fun dispatch(context:kotlin.coroutines.CoroutineContext,block:Runnable){queue.put(block)};fun next()=queue.poll(5,java.util.concurrent.TimeUnit.SECONDS)?:error("Caller dispatch did not arrive")}
 @Test fun cancelledActiveConnectReturnIsDiscoverableAndRetainsActualRootObservation()=runBlocking{fixture{f->
  val p=f.profile();val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();f.setup={it.inspectGate={entered.complete(Unit);release.await()}}
  val dispatcher=Delivery();val caller=launch(dispatcher){f.remotes.connect(p.context);error("Return should be discarded")}
  dispatcher.next().run();entered.await();release.complete(Unit);val response=dispatcher.next();caller.cancel();response.run();while(!caller.isCompleted)dispatcher.next().run();caller.join()
  val owned=f.remotes.states.value.values.single();assertEquals(RemoteRoutePhase.ACTIVE,owned.phase);assertEquals(f.root(p),owned.root!!.location);assertFalse(f.clients.single().closed);f.remotes.disconnect(owned.handle).ok()
 }}
 @Test fun callbackCancellationRemainsOriginalAndNeverBecomesDisconnectedFailure()=runBlocking{fixture{f->
  Files.writeString(f.diskRoot.resolve("file"),"bytes");val p=f.profile();val route=f.remotes.connect(p.context).ok();val cancelled=CancellationException("Caller callback cancellation")
  try{f.files.list(f.root(p)){throw cancelled};fail("Callback cancellation swallowed")}catch(e:CancellationException){
   var cause:Throwable?=e;var original=false;repeat(16){if(cause===cancelled)original=true;cause=cause?.cause};assertTrue(original)
  }
  assertTrue(currentCoroutineContext().isActive);assertEquals(RemoteRoutePhase.ACTIVE,f.remotes.states.value.getValue(route).phase);assertEquals(0,f.remotes.states.value.getValue(route).calls)
 }}
 @Test fun discardedOuterReaderReturnRetainsActualOwnedStreamUntilExplicitDisconnect()=runBlocking{fixture{f->
  Files.writeString(f.diskRoot.resolve("file"),"bytes");val p=f.profile();val route=f.remotes.connect(p.context).ok();val ready=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();val dispatcher=Delivery()
  val caller=launch(dispatcher){withContext(Dispatchers.IO){val reader=f.files.openRead(f.root(p).copy(path=AbsolutePath("/file")),null).ok();ready.complete(Unit);release.await();reader};error("Return should be discarded")}
  dispatcher.next().run();ready.await();release.complete(Unit);val reply=dispatcher.next();caller.cancel();reply.run();caller.join()
  assertEquals(1,f.remotes.states.value.getValue(route).streams);assertEquals(1,f.clients.single().readers.size)
  f.remotes.disconnect(route).ok();assertTrue(f.clients.single().readers.isEmpty());assertTrue(f.remotes.states.value.isEmpty())
 }}
 @Test fun actualHolderExistsBeforeFactoryAndLateBackendClosesOnlyOriginal()=runBlocking{fixture{f->
  val p=f.profile();val entered=CompletableDeferred<Unit>();val release=java.util.concurrent.CountDownLatch(1)
  f.setup={entered.complete(Unit);check(release.await(5,java.util.concurrent.TimeUnit.SECONDS))}
  val connecting=async{f.remotes.connect(p.context)}
  try{
   entered.await();val original=f.remotes.states.value.values.single();assertEquals(RemoteRoutePhase.PROBING,original.phase);assertNull(original.root)
   val disconnecting=async{f.remotes.disconnect(original.handle)}
   f.remotes.states.first{it[original.handle]?.phase==RemoteRoutePhase.CLOSING}
   assertFalse(disconnecting.isCompleted);release.countDown()
   disconnecting.await().ok();connecting.await().failed(FailureCode.DISCONNECTED)
   assertEquals(1,f.clients.single().closes);assertTrue(f.remotes.states.value.isEmpty())
  }finally{release.countDown()}
 }}
 @Test fun cancelledFactoryAwaitRetainsDiscoverableCustodyWithoutSelfJoin()=runBlocking{fixture{f->
  val p=f.profile();val entered=CompletableDeferred<Unit>();val release=java.util.concurrent.CountDownLatch(1)
  f.setup={entered.complete(Unit);check(release.await(5,java.util.concurrent.TimeUnit.SECONDS))}
  val connecting=async{f.remotes.connect(p.context)}
  try{
   entered.await();connecting.cancel()
   f.remotes.states.first{it.values.singleOrNull()?.phase==RemoteRoutePhase.CLOSING}
   assertFalse(connecting.isCompleted);f.remotes.connect(p.context).failed(FailureCode.CONFLICT)
   release.countDown();connecting.join();assertEquals(1,f.clients.single().closes);assertTrue(f.remotes.states.value.isEmpty())
  }finally{release.countDown()}
 }}
 @Test fun lateBackendFirstCloseFailureCannotUpgradeOrRetry()=runBlocking{fixture{f->
  val p=f.profile();val entered=CompletableDeferred<Unit>();val release=java.util.concurrent.CountDownLatch(1)
  f.setup={it.closeFails=true;entered.complete(Unit);check(release.await(5,java.util.concurrent.TimeUnit.SECONDS))}
  val connecting=async{f.remotes.connect(p.context)}
  try{
   entered.await();val handle=f.remotes.states.value.keys.single();val disconnecting=async{f.remotes.disconnect(handle)}
   f.remotes.states.first{it[handle]?.phase==RemoteRoutePhase.CLOSING};release.countDown()
   disconnecting.await().failed(FailureCode.IO);connecting.await().failed(FailureCode.DISCONNECTED)
   f.clients.single().closeFails=false;f.remotes.disconnect(handle).failed(FailureCode.IO)
   assertEquals(1,f.clients.single().closes);assertEquals(RemoteRoutePhase.CLOSE_FAILED,f.remotes.states.value.getValue(handle).phase)
  }finally{release.countDown()}
 }}
 @Test fun optionalFactoryReceivesActualIssuerBeforeProbeAndForeignFactsCannotAuthorize()=runBlocking{fixture{f->
  val p=f.profile(RemoteProtocol.SFTP);lateinit var permit:SshRoutePermit;lateinit var authority:SshRouteAuthority
  val selected=RuntimeRemotes(f.store,RemoteBackendFactory{error("No legacy fallback")},WitnessedSftpBackendFactory{prepared,route,issuer->
   permit=route;authority=issuer
   assertEquals(SshRouteAdmissionPhase.PROBING,issuer.resolveRoute(route).ok().phase)
   issuer.verifyProfile(route,prepared.sftp!!).ok()
   val client=DiskRemote(prepared.endpoint,f.diskRoot);f.clients+=client;OwnedRemoteBackend(client){client.close()}
  }).also{f.extraRemotes+=it}
  try{
   selected.connect(p.context).ok();assertEquals(SshRouteAdmissionPhase.ACTIVE,authority.resolveRoute(permit).ok().phase)
   authority.resolveRoute(object:SshRoutePermit{}).failed(FailureCode.DENIED)
   f.remotes.sshAuthority.resolveRoute(permit).failed(FailureCode.DENIED)
   val use=authority.reserveNewUse(permit).ok()
   authority.completeUse(use,SshUseDisposition.LOCAL_RETIRED).failed(FailureCode.AMBIGUOUS_OUTCOME)
   authority.checkStartup(use).failed(FailureCode.DENIED) // no actual registered socket capability
   authority.completeUse(use,SshUseDisposition.LOCAL_NO_SEND).ok()
   val pressure=List(64){authority.reserveNewUse(permit).ok()}
   authority.reserveNewUse(permit).failed(FailureCode.UNSUPPORTED)
   pressure.forEach{authority.completeUse(it,SshUseDisposition.LOCAL_NO_SEND).ok()}
   ConnectionCredentials("new",charArrayOf('q')).use{f.store.replaceCredentials(p.id,p.revision,it).ok()}
   assertEquals(SshRouteAdmissionPhase.NO_NEW_CALLS,authority.resolveRoute(permit).ok().phase)
   authority.reserveNewUse(permit).failed(FailureCode.DISCONNECTED)
  }finally{selected.shutdown()}
 }}
 @Test fun actualClaimWatchLossIsStickyForNewMappedAdmission()=runBlocking{fixture{f->
  val p=f.profile(RemoteProtocol.SFTP);lateinit var permit:SshRoutePermit
  val selected=RuntimeRemotes(f.store,RemoteBackendFactory{error("No fallback")},WitnessedSftpBackendFactory{prepared,route,_->
   permit=route;val client=DiskRemote(prepared.endpoint,f.diskRoot);f.clients+=client;OwnedRemoteBackend(client){client.close()}
  }).also{f.extraRemotes+=it}
  try{
   selected.connect(p.context).ok();selected.sshAuthority.resolveRoute(permit).ok()
   repeat(65){val actual=f.store.prepare(p.context).ok();val claim=f.store.claimPrepared(actual).ok();f.store.releasePreparedClaim(claim).ok();actual.close()}
   selected.sshAuthority.resolveRoute(permit).failed(FailureCode.CHANGED)
   selected.sshAuthority.reserveNewUse(permit).failed(FailureCode.CHANGED)
   selected.sshAuthority.resolveRoute(permit).failed(FailureCode.CHANGED)
  }finally{selected.shutdown()}
 }}
 @Test fun failedFactoryKeepsUnknownCustodyWithoutRetryOrCloseSuccess()=runBlocking{fixture{f->
  val p=f.profile();var attempts=0;val selected=RuntimeRemotes(f.store,RemoteBackendFactory{attempts++;throw java.io.IOException("Scripted after possible startup")}).also{f.extraRemotes+=it}
  selected.connect(p.context).failed(FailureCode.AMBIGUOUS_OUTCOME)
  val held=selected.states.value.values.single();assertEquals(RemoteRoutePhase.CLOSED_HELD,held.phase);assertEquals(FailureCode.AMBIGUOUS_OUTCOME,held.failure?.code)
  selected.disconnect(held.handle).failed(FailureCode.AMBIGUOUS_OUTCOME);assertEquals(1,attempts)
  try{selected.shutdown();fail("Unknown startup custody cannot release owner")}catch(_:RemoteRouteException){}
 }}
 @Test fun actualRuntimeCompositionRegistersNoNetworkOrSecretAcquisitionAndClosesRemotesBeforeStore()=runBlocking{
  val parent=Files.createTempDirectory("runtime-route-composition-");val keys=Keys();val disk=DiskBackend();val closed=mutableListOf<String>()
  val owner=ApplicationRuntimeOwner(RuntimeAssembly({parent.resolve("runtime")},{listOf(disk)},{FileJobJournal(it.resolve("host"))},keys,beforeClose={closed+=it}))
  try{
   val runtime=owner.open().ok();runtime.withServices{assertNotNull(remotes);assertTrue(remotes!!.states.value.isEmpty());assertTrue(remoteBackends is CapabilitySupport.Unavailable)
    val bare=Location.Remote(RemoteEndpoint(EndpointId("unqualified"),RemoteProtocol.SFTP,"example.invalid",22),AbsolutePath("/"));files.inspect(bare).failed(FailureCode.UNSUPPORTED)}
   assertEquals(0,keys.acquired);assertEquals(0,disk.inspections);owner.shutdown().ok();assertTrue(closed.indexOf("jobs")<closed.indexOf("remotes"));assertTrue(closed.indexOf("remotes")<closed.indexOf("connections"));assertTrue(closed.indexOf("connections")<closed.indexOf("root"))
   val reopened=owner.open().ok();reopened.withServices{assertTrue(remotes!!.states.value.isEmpty())};owner.shutdown().ok()
  }finally{owner.shutdown();Files.walk(parent).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
 }
}
