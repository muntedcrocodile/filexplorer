package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/** Real Native routes/bytes/facade. Catalog fixture objects model private issuance
 * only; no durable engine ordering, App cohort or Android execution is asserted. */
class NativeUserLocalBackendTest{
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.message)}
 private fun Path.loc()=Location.Local(AbsolutePath(toString()))
 private class F(val root:Path,val gate:PrivateIoGate,val member:PrivateIoMember,val owner:PrivateIoFile,val context:LocalStrictEvidenceContext,
    val session:ManagedContentCatalogSession,val catalog:Any,val routes:LocalPrivateReadRouter,val backend:StorageBackend,val io:NativeLocalIo){
  val files=BackendFileWorkspace(BackendRegistry(listOf(backend)))
  val public=root.resolve("public")
 }
 private suspend fun fixture(action:suspend(F)->Unit){
  val root=Files.createTempDirectory("native-composite-");val private=Files.createDirectory(root.resolve("private"));Files.createDirectory(root.resolve("public"))
  val gate=PrivateIoGate.open{};val member=gate.enrollRoot(private){};val owner=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){}
  val actualJournal=Any();val catalog=Any();val context=gate.initializeEvidence{}
  val session=ManagedContentCatalogSession.open(member,member.bindStore(owner,actualJournal),actualJournal,catalog,context){}
  val routes=LocalPrivateReadRouter.create(gate,context);routes.register(session)
  var retained:NativeLocalIo?=null
  val backend=LocalStorageBackend.configuredNativeUserAndPrivate(gate,context,routes){retained=it}
  val f=F(root,gate,member,owner,context,session,catalog,routes,backend,retained!!)
  try{action(f)}finally{
   f.io.closeAndJoin().ok();gate.closeAndJoin().ok()
   Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::delete)}
  }
 }
 @Test fun realFacadeListingParentMetadataAndStrongBytesWithUnsupportedEffects()=runBlocking{fixture{f->
  val raw=listOf(".hidden","界-😀","literal%2Fname");for(name in raw)Files.write(f.public.resolve(name),"actual:$name".toByteArray())
  val events=ArrayList<ListingEvent>();f.files.list(f.public.loc()){events+=it}.ok()
  assertEquals(raw.toSet(),events.filterIsInstance<ListingEvent.Entries>().flatMap{it.entries}.map{it.rawName}.toSet())
  assertTrue(events.none{it is ListingEvent.Incomplete});assertTrue(events.last() is ListingEvent.Totals)
  val path=f.public.resolve("界-😀");val entry=f.files.inspect(path.loc()).ok()
  assertEquals(ParentNavigation.Available(f.public.loc()),f.files.parent(path.loc()).ok())
  assertEquals(CapabilitySupport.Supported,f.files.capabilities(path.loc()).ok()[Capability.READ])
  assertTrue(f.files.capabilities(path.loc()).ok()[Capability.WRITE] is CapabilitySupport.Unavailable)
  var reader:OwnedStrictRead?=null
  f.files.openReadStrict(StrictReadRequest(SourceObject(entry.location,entry.evidence),100)){reader=it}.ok()
  val bytes=ByteArray(100);val n=reader!!.read(bytes);assertArrayEquals("actual:界-😀".toByteArray(),bytes.copyOf(n));assertEquals(-1,reader!!.read(bytes))
  assertTrue(reader!!.finish().ok().eofObserved);reader!!.closeAndJoin().ok()
  val generic=f.files.openRead(entry.location,entry.evidence).ok();assertTrue(generic is AsyncContentClose);(generic as AsyncContentClose).closeAndJoin().ok()
  assertTrue(f.backend.create(f.public.loc(),"never",CreationKind.EMPTY_FILE) is Outcome.Failed);assertFalse(Files.exists(f.public.resolve("never")))
  assertTrue(f.io.inspectOwnedIo().ok().entries.isEmpty());assertEquals(PrivateIoGatePhase.DENY_ALL,f.gate.snapshot().phase)
 }}
 @Test fun privateAndGenericReadersShareActualRead32AndMetadataUsesSameOtherRegistry()=runBlocking{fixture{f->
  val p=f.session.beginProducing(f.catalog,Any(),"input",100){};p.write(byteArrayOf(4,5,6));val sealed=p.seal()
  val ticket=Any();val consumer=f.session.claimSingleConsumer(f.catalog,ticket,p,10000){}
  val privateReaders=ArrayList<OwnedStrictRead>();var generic:OwnedStrictRead?=null;var cursor:NativeLocalDirectory?=null
  try{
   repeat(31){val permit=consumer.readIntent(f.catalog,ticket,Any(),4)
    f.files.openReadPrivateStrict(StrictReadRequest(sealed.source,4),permit){privateReaders+=it}.ok()}
   Files.write(f.public.resolve("file"),byteArrayOf(9));val e=f.files.inspect(f.public.resolve("file").loc()).ok()
   val request=StrictReadRequest(SourceObject(e.location,e.evidence),2)
   f.files.openReadStrict(request){generic=it}.ok()
   assertTrue(f.files.openReadStrict(request){fail()} is Outcome.Failed)
   val extra=consumer.readIntent(f.catalog,ticket,Any(),4)
   assertTrue(f.files.openReadPrivateStrict(StrictReadRequest(sealed.source,4),extra){fail()} is Outcome.Failed)
   f.io.openDirectory(f.public.loc(),NativeLocalDirectoryBounds(deadlineNanos=System.nanoTime()+60000000000)){cursor=it}.ok()
   val snapshot=f.io.inspectOwnedIo().ok();assertEquals(33,snapshot.entries.size)
   assertEquals(32,snapshot.entries.count{it.operation==OwnedIoOperation.READ});assertEquals(1,snapshot.entries.count{it.operation==OwnedIoOperation.OTHER})
   val other=snapshot.entries.single{it.operation==OwnedIoOperation.OTHER};assertNull(other.read);assertNull(other.source);assertNull(other.strictRead)
   val data=ByteArray(4);assertEquals(3,privateReaders.first().read(data));assertArrayEquals(byteArrayOf(4,5,6),data.copyOf(3));assertEquals(1,generic!!.read(data));assertEquals(9,data[0].toInt())
   // Generic/copy facts alone do not authorize a private content read or metadata.
   assertTrue(f.files.openReadStrict(StrictReadRequest(sealed.source,4)){fail()} is Outcome.Failed)
   assertTrue(f.files.inspect(sealed.source.location) is Outcome.Failed)
  }finally{
   cursor?.closeAndJoin()?.ok();generic?.closeAndJoin()?.ok()
   for(r in privateReaders)consumer.settleRead(r).ok()
   consumer.freezeAndJoin().ok();p.freezeAndJoin().ok()
  }
  assertTrue(f.io.inspectOwnedIo().ok().entries.isEmpty())
 }}
 @Test fun callbackCancellationClosesActualListingCursorAndRetainsEarlierRows()=runBlocking{fixture{f->
  repeat(200){Files.write(f.public.resolve("file$it"),byteArrayOf(1))}
  val cancel=java.util.concurrent.CancellationException("Exact listing consumer cancelled");val seen=ArrayList<DirectoryEntry>()
  try{f.files.list(f.public.loc()){event->if(event is ListingEvent.Entries){seen+=event.entries;throw cancel}};fail()}
  catch(actual:CancellationException){assertTrue(generateSequence<Throwable>(actual){it.cause}.any{it===cancel})}
  assertEquals(128,seen.size);assertEquals(128,seen.map{it.location}.toSet().size)
  assertTrue(f.io.inspectOpenings().isEmpty());assertTrue(f.io.inspectOwnedIo().ok().entries.isEmpty())
  val other=ArrayList<ListingEvent>();f.files.list(f.public.loc()){other+=it}.ok()
  assertEquals(200,other.filterIsInstance<ListingEvent.Entries>().sumOf{it.entries.size})
 }}
 @Test fun originalFrozenRouterAndIoCannotBeReplacedOrReboundFromEqualFacts()=runBlocking{fixture{f->
  try{f.routes.register(f.session);fail()}catch(_:IllegalStateException){}
  try{LocalStorageBackend.configuredNativeUserAndPrivate(f.gate,f.context,f.routes){fail()};fail()}catch(_:IllegalStateException){}
  val fake=LocalStrictEvidenceContext(f.gate,f.context.bootId)
  try{NativeLocalIo.create(f.gate,fake){};fail()}catch(_:IllegalStateException){}
  assertFalse(LocalStorageBackend().supportsOwnedStrictRead());assertTrue(f.backend.supportsOwnedStrictRead())
  assertTrue(f.backend.observedPathCapabilities().isEmpty());assertFalse(f.backend.supportsOwnedStrictRead()&&!f.backend.supportsPrivateOwnedStrictRead())
 }}
 @Test fun rootIoJoinsSamePrivateGenericAndDirectoryOwnersBeforeRetirement()=runBlocking{fixture{f->
  val p=f.session.beginProducing(f.catalog,Any(),"input",10){};p.write(byteArrayOf(1,2));val seal=p.seal()
  val ticket=Any();val consumer=f.session.claimSingleConsumer(f.catalog,ticket,p,10){}
  var private:OwnedStrictRead?=null;var generic:OwnedStrictRead?=null;var directory:NativeLocalDirectory?=null
  f.files.openReadPrivateStrict(StrictReadRequest(seal.source,3),consumer.readIntent(f.catalog,ticket,Any(),3)){private=it}.ok()
  Files.write(f.public.resolve("file"),byteArrayOf(7));val entry=f.files.inspect(f.public.resolve("file").loc()).ok()
  f.files.openReadStrict(StrictReadRequest(SourceObject(entry.location,entry.evidence),2)){generic=it}.ok()
  f.io.openDirectory(f.public.loc(),NativeLocalDirectoryBounds(deadlineNanos=System.nanoTime()+60000000000)){directory=it}.ok()
  f.io.closeAndJoin().ok()
  assertEquals(StrictReadState.CLOSED,private!!.snapshot().state);assertEquals(StrictReadState.CLOSED,generic!!.snapshot().state)
  assertTrue(directory!!.snapshot().closed);assertTrue(f.io.inspectOwnedIo().ok().entries.isEmpty())
  assertEquals(FailureCode.DISCONNECTED,(f.files.inspect(f.public.loc()) as Outcome.Failed).failure.code)
  assertTrue(f.files.openReadStrict(StrictReadRequest(SourceObject(entry.location,entry.evidence),2)){fail()} is Outcome.Failed)
  // Original producer still requires SAME actual holder acknowledgement, separately.
  consumer.settleRead(private!!).ok();consumer.freezeAndJoin().ok();p.freezeAndJoin().ok()
 }}
 @Test fun capturedMetadataOpeningsAndRealPrivateReadsUseTheSameTotal64()=runBlocking{fixture{f->
  val p=f.session.beginProducing(f.catalog,Any(),"input",10){};p.write(byteArrayOf(1));val seal=p.seal()
  val ticket=Any();val consumer=f.session.claimSingleConsumer(f.catalog,ticket,p,1000){}
  val readers=ArrayList<OwnedStrictRead>();val entered=java.util.concurrent.CountDownLatch(32);val release=java.util.concurrent.CountDownLatch(1)
  val openings=ArrayList<Deferred<Outcome<Unit>>>()
  try{
   repeat(32){val grant=consumer.readIntent(f.catalog,ticket,Any(),2);f.files.openReadPrivateStrict(StrictReadRequest(seal.source,2),grant){readers+=it}.ok()}
   repeat(32){openings+=async(Dispatchers.IO){f.io.openDirectory(f.public.loc(),NativeLocalDirectoryBounds(deadlineNanos=System.nanoTime()+60000000000)){actual->
    entered.countDown();check(release.await(10,java.util.concurrent.TimeUnit.SECONDS))
    // Real captured holder closes BEFORE its actual acquisition. This is metadata
    // admission/custody proof, not a claim that 64 Native directory FDs were open.
    runBlocking{actual.closeAndJoin().ok()}
   }}}
   assertTrue(entered.await(10,java.util.concurrent.TimeUnit.SECONDS));val snapshot=f.io.inspectOwnedIo(100).ok()
   assertEquals(64,snapshot.entries.size);assertEquals(32,snapshot.entries.count{it.operation==OwnedIoOperation.OTHER})
   assertTrue(f.files.inspect(f.public.loc()) is Outcome.Failed)
   assertTrue(f.io.openDirectory(f.public.loc(),NativeLocalDirectoryBounds(deadlineNanos=System.nanoTime()+60000000000)){fail()} is Outcome.Failed)
   assertEquals(1,readers.first().read(ByteArray(2)))
  }finally{
   release.countDown();for(opening in openings)assertTrue(opening.await() is Outcome.Failed)
   for(reader in readers)consumer.settleRead(reader).ok();consumer.freezeAndJoin().ok();p.freezeAndJoin().ok()
  }
  assertTrue(f.io.inspectOwnedIo().ok().entries.isEmpty())
 }}
}
