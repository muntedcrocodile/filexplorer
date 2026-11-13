package dev.muntedcrocodile.filexplorer.storage
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
/** Actual native gate/reader/facade. Opaque catalog fixture models the private
 * postcommit call site ONLY, never production schema13 or job-scope join proof. */
class ManagedTreeCatalogTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.message)}
 private suspend fun fixture(empty:Boolean=false,action:suspend(ManagedTreeCatalogSession,Any,PrivateArchiveTreeProducer,PrivateArchiveTreeManifest,PrivateArchiveTreeFile,FileWorkspace,PrivateIoGate)->Unit){
  val root=Files.createTempDirectory("managed-tree-");val gate=PrivateIoGate.open{};val base=gate.enrollRoot(root){}
  val journal=base.child("journal",true){};val tree=base.child("tree-slot",true){}
  val jl=journal.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){};val tl=tree.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){}
  val journalStore=Any();val catalog=Any();val treeStore=Any();val context=gate.initializeEvidence{}
  val managed=ManagedContentCatalogSession.open(journal,journal.bindStore(jl,journalStore),journalStore,catalog,context){}
  val ns=PrivateArchiveTreeNamespace.open(tree,tree.bindStore(tl,treeStore),treeStore,context){}
  val session=ManagedTreeCatalogSession.open(managed,catalog,ns){}
  val routes=LocalPrivateReadRouter.create(gate,context);routes.register(managed);routes.register(ns)
  val files=BackendFileWorkspace(BackendRegistry(listOf(LocalStorageBackend.configuredPrivateOnly(gate,context,routes))))
  val p=ns.begin("output",PrivateArchiveTreeBounds(maxNameBytes=10000,maxTotalBytes=100,deadlineNanos=System.nanoTime()+60000000000)){}
  val d=p.directory(p.root,"界"){};if(empty)p.directory(p.root,"empty"){};val w=p.file(d,".data",3){};w.write(byteArrayOf(1,2,3));val f=w.sealAndClose{};val m=p.sealManifest{}.ok()
  try{action(session,catalog,p,m,f,files,gate)}finally{
   p.freezeAndJoin().ok();gate.closeAndJoin().ok()
   Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::delete)}
  }
 }
 @Test fun actualOriginalJobUsesTwoIntentsAndSharedFacadeReadersNeverGenericOrReplay()=runBlocking{fixture{s,c,p,m,f,files,_->
  val ticket=Any();val consumer=s.claim(c,ticket,p,m,8){}
  repeat(2){
   val grant=consumer.readIntent(c,ticket,f,Any(),4);lateinit var r:OwnedStrictRead
   files.openReadPrivateStrict(grant.request,grant.admission){r=it}.ok()
   val b=ByteArray(4);assertEquals(3,r.read(b));assertArrayEquals(byteArrayOf(1,2,3),b.copyOf(3));assertEquals(-1,r.read(b));assertTrue(r.finish().ok().eofObserved)
   consumer.settleRead(r).ok();assertTrue(files.openReadPrivateStrict(grant.request,grant.admission){} is Outcome.Failed)
   assertTrue(files.openReadStrict(grant.request){} is Outcome.Failed)
   assertTrue(files.openRead(grant.request.source.location,grant.request.source.expected,0) is Outcome.Failed)
  }
  try{consumer.readIntent(c,ticket,f,Any(),1);fail()}catch(_:StorageFailure){}
  try{s.claim(c,Any(),p,m,8){};fail()}catch(_:IllegalStateException){}
  consumer.freezeAndJoin().ok()
 }}
 @Test fun wrongCatalogTicketSourceAndCopiedFactsCannotAcquireAndFreezeJoinsActualReader()=runBlocking{fixture{s,c,p,m,f,files,gate->
  try{s.claim(Any(),Any(),p,m,10){};fail()}catch(_:IllegalArgumentException){}
  val claim=Any();val consumer=s.claim(c,claim,p,m,10){}
  try{consumer.readIntent(c,Any(),f,Any(),4);fail()}catch(_:IllegalArgumentException){}
  val grant=consumer.readIntent(c,claim,f,Any(),4);val before=gate.snapshot().ownedResources
  assertTrue(files.openReadPrivateStrict(grant.request,object:PrivateReadAdmission{}){} is Outcome.Failed)
  assertEquals(before,gate.snapshot().ownedResources)
  lateinit var r:OwnedStrictRead;files.openReadPrivateStrict(grant.request,grant.admission){r=it}.ok();assertEquals(1,r.read(ByteArray(1)))
  consumer.freezeAndJoin().ok();assertEquals(StrictReadState.CLOSED,r.snapshot().state)
  try{consumer.readIntent(c,claim,f,Any(),1);fail()}catch(_:IllegalArgumentException){}
 }}
 @Test fun changedActualFileRefusesInsideCapturedOwnerAndRetainsOriginalRequest()=runBlocking{fixture{s,c,p,m,f,files,gate->
  val claim=Any();val consumer=s.claim(c,claim,p,m,4){};val grant=consumer.readIntent(c,claim,f,Any(),4)
  val source=(grant.request.source.location as Location.Local).navigationPath.value
  Files.write(java.nio.file.Path.of(source),byteArrayOf(9,8,7,6))
  val before=gate.snapshot().ownedResources;lateinit var r:OwnedStrictRead
  assertTrue(files.openReadPrivateStrict(grant.request,grant.admission){r=it} is Outcome.Failed)
  assertEquals(grant.request,r.snapshot().request);assertEquals(0L,r.snapshot().readCalls)
  consumer.settleRead(r).ok();assertEquals(before,gate.snapshot().ownedResources);consumer.freezeAndJoin().ok()
 }}
 @Test fun preclaimInspectionUsesActualTokensAndMetadataButGrantsNoReadAuthority()=runBlocking{fixture{s,c,p,m,f,files,gate->
  val before=gate.snapshot().ownedResources
  assertTrue(s.inspectManifest(Any(),p,m) is Outcome.Failed)
  assertTrue(s.inspectManifest(c,p,m,1) is Outcome.Failed)
  val nodes=s.inspectManifest(c,p,m).ok()
  assertEquals(3,nodes.size);assertEquals(listOf("output","界",".data"),nodes.map{it.entry.rawName})
  assertSame(p.root,nodes[0].directory);assertSame(f,nodes[2].file)
  assertEquals(EntryType.DIRECTORY,nodes[0].entry.metadata.type.valueOrNull())
  val rootPath=(nodes[0].source.location as Location.Local).navigationPath.value
  assertEquals((Files.getAttribute(java.nio.file.Path.of(rootPath),"unix:size") as Number).toLong(),nodes[0].entry.metadata.sizeBytes.valueOrNull())
  assertEquals(nodes[2].entry.evidence,nodes[2].source.expected)
  assertTrue(files.openReadStrict(StrictReadRequest(nodes[2].source,4)){} is Outcome.Failed)
  assertTrue(files.openReadPrivateStrict(StrictReadRequest(nodes[2].source,4),object:PrivateReadAdmission{}){} is Outcome.Failed)
  assertEquals(before,gate.snapshot().ownedResources)
  try{(nodes as MutableList).clear();fail()}catch(_:UnsupportedOperationException){}
  val claim=Any();val consumer=s.claim(c,claim,p,m,4){}
  val grant=consumer.readIntent(c,claim,f,Any(),4);assertEquals(nodes[2].source,grant.request.source)
  lateinit var r:OwnedStrictRead;files.openReadPrivateStrict(grant.request,grant.admission){r=it}.ok()
  assertEquals(3,r.read(ByteArray(4)));consumer.settleRead(r).ok();consumer.freezeAndJoin().ok()
 }}
 @Test fun currentNodeMetadataMatchesOriginalAndEmptyDirectoryAdditionIsChangedNotRefreshed()=runBlocking{fixture(empty=true){s,c,p,m,f,_,gate->
  val plan=s.inspectManifest(c,p,m).ok();val empty=plan.single{it.entry.rawName=="empty"}
  val before=gate.snapshot().ownedResources
  assertEquals(empty.source.expected,s.inspectNode(c,p,m,empty.directory!!).ok().evidence)
  val file=plan.single{it.file===f};assertEquals(file.source.expected,s.inspectNode(c,p,m,f).ok().evidence)
  assertTrue(s.inspectNodeOpenings().isEmpty());assertEquals(before,gate.snapshot().ownedResources)
  Files.write(java.nio.file.Path.of((empty.source.location as Location.Local).navigationPath.value).resolve("extra"),byteArrayOf(9))
  val changed=s.inspectNode(c,p,m,empty.directory!!);assertTrue(changed is Outcome.Failed)
  assertEquals(FailureCode.CHANGED,(changed as Outcome.Failed).failure.code)
  assertEquals(empty.source.expected,s.inspectManifest(c,p,m).ok().single{it.index==empty.index}.source.expected)
  assertTrue(s.inspectNodeOpenings().isEmpty());assertEquals(before,gate.snapshot().ownedResources)
 }}
}
