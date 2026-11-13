package dev.muntedcrocodile.filexplorer.storage
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
/** Actual Native tree effects. Fixture catalog objects model private postcommit
 * issuance only; no production durable schema13/JOBscope or kernel-close-fault claim. */
class ManagedTreeDispositionTest{
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.message)}
 private inner class F(val root:Path,val gate:PrivateIoGate,val members:List<PrivateIoMember>,val locks:List<PrivateIoFile>,val session:ManagedTreeCatalogSession,val catalog:Any,val ns:PrivateArchiveTreeNamespace){
  val actors=ArrayList<ManagedTreeDisposition>();val producers=ArrayList<PrivateArchiveTreeProducer>()
  fun produce():Triple<PrivateArchiveTreeProducer,PrivateArchiveTreeManifest,PrivateArchiveTreeFile>{
   val p=ns.begin("output",PrivateArchiveTreeBounds(maxNameBytes=10000,maxTotalBytes=100,deadlineNanos=System.nanoTime()+60000000000)){producers+=it}
   val d=p.directory(p.root,"dir"){};val w=p.file(d,"file",3){};w.write(byteArrayOf(1,2,3));val file=w.sealAndClose{};return Triple(p,p.sealManifest{}.ok(),file)
  }
  suspend fun dispose(p:PrivateArchiveTreeProducer,m:PrivateArchiveTreeManifest)=session.disposeTree(catalog,p,m,Any()){actors+=it}
  suspend fun externalTeardown(){
   for(p in producers)p.freezeAndJoin() // First failures remain logical failures; no upgrade.
   for(a in actors)for(r in a.resources){val n=NativePrivateIo.closeSlot0(r.token);assertTrue(n==0||n==9)}
   for(r in locks.map{it.resource}+members.asReversed().map{it.resource}){val n=NativePrivateIo.closeSlot0(r.token);assertTrue(n==0||n==9)}
   val n=NativePrivateIo.closeGate0(gate.nativeId);assertTrue(n==0||n==9)
   Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::delete)}
  }
 }
 private suspend fun fixture(action:suspend(F)->Unit){
  val root=Files.createTempDirectory("tree-disposition-");val gate=PrivateIoGate.open{};val base=gate.enrollRoot(root){}
  val j=base.child("journal",true){};val t=base.child("slot",true){}
  val jl=j.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){};val tl=t.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){}
  val js=Any();val ts=Any();val catalog=Any();val context=gate.initializeEvidence{}
  val managed=ManagedContentCatalogSession.open(j,j.bindStore(jl,js),js,catalog,context){}
  val ns=PrivateArchiveTreeNamespace.open(t,t.bindStore(tl,ts),ts,context){}
  val session=ManagedTreeCatalogSession.open(managed,catalog,ns){}
  val f=F(root,gate,listOf(base,j,t),listOf(jl,tl),session,catalog,ns)
  try{action(f)}finally{f.externalTeardown()}
 }
 @Test fun originalNeverClaimedTreeDisposesAndReusesOnlyAfterWholeAcknowledgement()=runBlocking{fixture{f->
  var previous:ManagedTreeDisposition?=null
  repeat(3){val(p,m,_)=f.produce();assertTrue(f.dispose(p,m) is Outcome.Failed)
   previous?.let{assertTrue(p.verifyDisposition(it) is Outcome.Failed)}
   f.session.freezeForDisposition(f.catalog,p,m).ok();f.dispose(p,m).ok()
   assertEquals(PrivateArchiveTreeState.DISPOSED,p.state());assertEquals(PrivateDispositionState.DISPOSED,f.actors.last().snapshot().state)
   f.actors.last().closeAndJoin().ok();p.verifyDisposition(f.actors.last()).ok();previous=f.actors.last();assertFalse(Files.exists(f.root.resolve("slot/output")))
   assertTrue(f.dispose(p,m) is Outcome.Failed)}
  Files.newDirectoryStream(f.root.resolve("slot")).use{assertEquals(listOf("owner.lock"),it.map{p->p.fileName.toString()})}
 }}
 @Test fun tenThousandMemberTreeDisposesWithUnchangedPhysicalSlotLimit()=runBlocking{fixture{f->
  val p=f.ns.begin("output",PrivateArchiveTreeBounds(maxNameBytes=2560000,maxTotalBytes=10000,deadlineNanos=System.nanoTime()+60000000000)){f.producers+=it}
  repeat(10000){val w=p.file(p.root,"file$it",1){};w.write(byteArrayOf(7));w.sealAndClose{}}
  val m=p.sealManifest{}.ok();assertEquals(10001,m.entries.size)
  f.session.freezeForDisposition(f.catalog,p,m).ok();f.dispose(p,m).ok()
  assertFalse(Files.exists(f.root.resolve("slot/output")));assertTrue(f.gate.snapshot().ownedResources<10)
  assertEquals(PrivateDispositionState.DISPOSED,f.actors.single().snapshot().state)
 }}
 @Test fun failedClaimCaptureIsNotNeverAdmittedAndCannotDelete()=runBlocking{fixture{f->
  val(p,m,_)=f.produce();val cancel=java.util.concurrent.CancellationException("Controlled claim custody")
  try{f.session.claim(f.catalog,Any(),p,m,4){throw cancel};fail()}catch(actual:java.util.concurrent.CancellationException){assertSame(cancel,actual)}
  assertTrue(f.session.freezeForDisposition(f.catalog,p,m) is Outcome.Failed)
  assertTrue(f.dispose(p,m) is Outcome.Failed);assertTrue(Files.exists(f.root.resolve("slot/output/dir/file")))
 }}
 @Test fun knownManifestAfterTargetCallbackFailureCanFreezeForOriginalPrivateDiscardOnly()=runBlocking{fixture{f->
  val(p,m,_)=f.produce();p.freezeAndJoin().ok()
  assertEquals(PrivateArchiveTreeState.FROZEN,p.state())
  assertEquals(3,f.session.inspectManifest(f.catalog,p,m).ok().size)
  try{f.session.claim(f.catalog,Any(),p,m,4){};fail()}catch(_:IllegalStateException){}
  f.session.freezeForDisposition(f.catalog,p,m).ok();f.dispose(p,m).ok()
  assertEquals(PrivateDispositionState.DISPOSED,f.actors.single().snapshot().state)
 }}
 @Test fun aliasesAndUnexpectedChildrenKeepUnknownWithoutDeletingUnrecordedData()=runBlocking{
  for(alias in listOf(true,false))fixture{f->val(p,m,_)=f.produce()
   if(alias)Files.createLink(f.root.resolve("alias"),f.root.resolve("slot/output/dir/file"))else Files.write(f.root.resolve("slot/output/dir/extra"),byteArrayOf(9))
   f.session.freezeForDisposition(f.catalog,p,m).ok();assertTrue(f.dispose(p,m) is Outcome.Failed)
   assertEquals(PrivateDispositionState.UNKNOWN,f.actors.single().snapshot().state)
   assertTrue(f.actors.single().closeAndJoin() is Outcome.Failed);assertTrue(p.verifyDisposition(f.actors.single()) is Outcome.Failed);assertTrue(f.dispose(p,m) is Outcome.Failed)
   assertArrayEquals(if(alias)byteArrayOf(1,2,3)else byteArrayOf(9),Files.readAllBytes(f.root.resolve(if(alias)"alias" else "slot/output/dir/extra")))
  }
 }
 @Test fun beforeAndAfterDirectoryCloseFaultRemainStickyAfterActualUnlink()=runBlocking{
  for(after in listOf(false,true))fixture{f->val(p,m,_)=f.produce();f.session.freezeForDisposition(f.catalog,p,m).ok();var attempts=0
   val result=f.session.disposeTreeOwned(f.catalog,p,m,Any(),{f.actors+=it}){slot->attempts++;if(after)assertEquals(0,NativePrivateIo.closeSlot0(slot));5}
   assertTrue(result is Outcome.Failed);assertEquals(1,attempts);assertFalse(Files.exists(f.root.resolve("slot/output/dir/file")))
   assertTrue(f.actors.single().closeAndJoin() is Outcome.Failed);assertEquals(1,attempts)
  }
 }
 private class Caller:CoroutineDispatcher(){private val queue=LinkedBlockingQueue<Runnable>();override fun dispatch(context:CoroutineContext,block:Runnable){queue.put(block)};fun next()=queue.poll(5,TimeUnit.SECONDS)?:error("Controlled TREE return absent")}
 @Test fun cancelledReturnKeepsActualFullDispositionReceipt()=runBlocking{fixture{f->
  val(p,m,_)=f.produce();f.session.freezeForDisposition(f.catalog,p,m).ok();val entered=CountDownLatch(1);val release=CountDownLatch(1);var first=true
  val caller=Caller();val task=async(caller){f.session.disposeTreeOwned(f.catalog,p,m,Any(),{f.actors+=it}){slot->if(first){first=false;entered.countDown();check(release.await(5,TimeUnit.SECONDS))};NativePrivateIo.closeSlot0(slot)}}
  try{caller.next().run();assertTrue(entered.await(5,TimeUnit.SECONDS));release.countDown();val delivery=caller.next();task.cancel();delivery.run()
   while(!task.isCompleted)caller.next().run();try{task.await();fail()}catch(_:CancellationException){}
   f.actors.single().closeAndJoin().ok();assertEquals(PrivateDispositionState.DISPOSED,f.actors.single().snapshot().state);assertFalse(Files.exists(f.root.resolve("slot/output")))
  }finally{release.countDown()}
 }}
}
