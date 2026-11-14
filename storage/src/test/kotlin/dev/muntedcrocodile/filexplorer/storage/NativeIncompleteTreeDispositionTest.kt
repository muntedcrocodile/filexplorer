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

/** Real Native lineage/bytes/once-close tests. Controlled catalog caller is NOT
 * evidence of parent journal intent/completion, App coverage or Android execution. */
class NativeIncompleteTreeDispositionTest{
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.message)}
 private class Stop:RuntimeException()
 private class OriginalCancellation(val marker:Any):CancellationException("Original controlled caller cancellation")
 private class Budget{var used=0;var max=10000000;var hook:(()->Unit)?=null;fun charge(n:Int){hook?.invoke();require(n>=0&&n<=max-used);used+=n}}
 private inner class F(val root:Path,val gate:PrivateIoGate,val member:PrivateIoMember,val owner:PrivateIoFile,
  val catalog:Any,val ns:PrivateArchiveTreeNamespace,val session:ManagedTreeCatalogSession){
  val budget=Budget();val tokens=ArrayList<Long>();var healthy=false
  suspend fun partial(extra:Int=0):Pair<NativeTreeSourceWork,NativeIncompleteTreePermit>{
   val work=ns.prepareSourceWork("tree",PrivateArchiveTreeBounds(maxNameBytes=100000,maxTotalBytes=10000,deadlineNanos=System.nanoTime()+60000000000),budget::charge,{},{})
   val original=Stop()
   try{work.run{work.io{p->val dir=p.directory(p.root,"d"){}
    repeat(extra){i->p.file(dir,"f$i",1){}.also{it.write(byteArrayOf(1));it.sealAndClose(budget::charge)}}
    p.file(dir,"partial",10){}.write(byteArrayOf(1,2,3))};throw original};fail()}catch(t:Stop){assertSame(original,t)}
   work.closeAndJoin().ok();return work to work.freezeIncompleteForDisposition{}.ok()
  }
 }
 private fun fixture(action:suspend(F)->Unit)=runBlocking{
  val root=Files.createTempDirectory("incomplete-dispose-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){}
  val owner=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){};val store=Any();val catalog=Any();val binding=member.bindStore(owner,store);val context=gate.initializeEvidence{}
  val managed=ManagedContentCatalogSession.open(member,binding,store,catalog,context){}
  val ns=PrivateArchiveTreeNamespace.open(member,binding,store,context){};val session=ManagedTreeCatalogSession.open(managed,catalog,ns){}
  val f=F(root,gate,member,owner,catalog,ns,session)
  try{action(f)}finally{
   if(f.healthy)gate.closeAndJoin().ok() else{
    assertTrue(gate.closeAndJoin() is Outcome.Failed)
    // External fault-fixture teardown of exact Native slot handles, NOT FD retry,
    // production retirement or permission to clear the original unknown actor.
    for(token in f.tokens+listOf(owner.resource.token,member.resource.token))NativePrivateIo.closeSlot0(token)
    NativePrivateIo.closeGate0(gate.nativeId)
   }
   Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::delete)}
  }
 }
 @Test fun exactTypedAckRetiresAllNodesBeforeSameNamespaceReuse()=fixture{f->
  repeat(2){
   val (work,permit)=f.partial(80);val before=f.budget.used;var actor:NativeIncompleteTreeDisposition?=null
   var regularRetirementRefused=false
   f.budget.hook={if(!Files.exists(f.root.resolve("tree"))){assertTrue(NativePrivateIo.treeRetire0(f.session.native,0)!=0);regularRetirementRefused=true}}
   assertTrue(f.session.disposeIncomplete(Any(),work,permit,Any()){fail("Foreign catalog reached retainer")} is Outcome.Failed)
   f.session.disposeIncomplete(f.catalog,work,permit,Any()){actual->actor=actual;assertSame(actual,work.incompleteDisposition());assertEquals(PrivateDispositionState.OPENING,actual.snapshot().state)}.ok()
   work.verifyIncompleteDisposition(actor!!).ok();actor!!.closeAndJoin().ok();work.closeAndJoin().ok();assertTrue(regularRetirementRefused);f.budget.hook=null
   assertFalse(Files.exists(f.root.resolve("tree")));assertTrue(f.gate.inspectTreeSourceWorks().isEmpty());assertTrue(f.budget.used>before)
   assertTrue(f.session.disposeIncomplete(f.catalog,work,permit,Any()){fail("Replayed actor")} is Outcome.Failed)
  }
  f.healthy=true
 }
 @Test fun changedProofMetadataAndUnexpectedChildRefuseBeforeFirstUnlink()=runBlocking{
  for(change in 0..2)fixture{f->val (work,permit)=f.partial();val file=f.root.resolve("tree/d/partial")
   when(change){0->{Files.move(file,f.root.resolve("original"));Files.write(file,byteArrayOf(9))};1->Files.createLink(f.root.resolve("alias"),file);else->Files.write(f.root.resolve("tree/d/extra"),byteArrayOf(8))}
   var actor:NativeIncompleteTreeDisposition?=null
   assertTrue(f.session.disposeIncomplete(f.catalog,work,permit,Any()){actor=it} is Outcome.Failed)
   assertEquals(PrivateDispositionState.UNKNOWN,actor!!.snapshot().state);assertTrue(work.verifyIncompleteDisposition(actor!!) is Outcome.Failed)
   assertTrue(Files.exists(file));assertTrue(Files.exists(f.root.resolve("tree/d")))
   assertTrue(f.session.disposeIncomplete(f.catalog,work,permit,Any()){fail("Replay")} is Outcome.Failed)
  }
 }
 @Test fun beforeAndAfterActualCloseFaultStayStickyWithoutRetry()=runBlocking{
  for(after in listOf(false,true))fixture{f->val (work,permit)=f.partial();var actor:NativeIncompleteTreeDisposition?=null;var attempts=0
   val result=f.session.disposeIncompleteOwned(f.catalog,work,permit,Any(),{actor=it}){slot->
    attempts++;f.tokens+=slot
    if(actor!!.snapshot().state==PrivateDispositionState.DISPOSING){if(after)NativePrivateIo.closeSlot0(slot);5}else NativePrivateIo.closeSlot0(slot)
   }
   assertTrue(result is Outcome.Failed);assertFalse(Files.exists(f.root.resolve("tree/d/partial")));assertTrue(Files.exists(f.root.resolve("tree/d")))
   val prior=attempts;assertTrue(actor!!.closeAndJoin() is Outcome.Failed);assertTrue(work.closeAndJoin() is Outcome.Failed);assertEquals(prior,attempts)
   assertTrue(work.verifyIncompleteDisposition(actor!!) is Outcome.Failed)
  }
 }
 @Test fun originalBudgetRefusalRetainsBytesAndCannotObtainFreshAttempt()=fixture{f->
  val (work,permit)=f.partial();f.budget.max=f.budget.used;var actor:NativeIncompleteTreeDisposition?=null
  assertTrue(f.session.disposeIncomplete(f.catalog,work,permit,Any()){actor=it} is Outcome.Failed)
  assertArrayEquals(byteArrayOf(1,2,3),Files.readAllBytes(f.root.resolve("tree/d/partial")))
  f.budget.max+=1000000 // Changing a test ledger cannot reset issuer's one-shot attempt.
  assertTrue(f.session.disposeIncomplete(f.catalog,work,permit,Any()){fail("Fresh work")} is Outcome.Failed)
  assertTrue(work.verifyIncompleteDisposition(actor!!) is Outcome.Failed)
 }
 @Test fun cancelledActualTaskJoinsAndRetainsOriginalActorAndBytes()=fixture{f->
  val (work,permit)=f.partial();val entered=CountDownLatch(1);val release=CountDownLatch(1)
  f.budget.hook={entered.countDown();check(release.await(5,TimeUnit.SECONDS))}
  var actor:NativeIncompleteTreeDisposition?=null
  coroutineScope{
   val caller=async(Dispatchers.Default){f.session.disposeIncomplete(f.catalog,work,permit,Any()){actor=it}}
   val originalCancellation=OriginalCancellation(Any())
   try{assertTrue(entered.await(5,TimeUnit.SECONDS));caller.cancel(originalCancellation);actor!!.abort();release.countDown();try{caller.await();fail()}catch(actual:CancellationException){assertSame(originalCancellation,actual)}}finally{release.countDown()}
  }
  assertTrue(actor!!.closeAndJoin() is Outcome.Failed);assertEquals(PrivateDispositionState.UNKNOWN,actor!!.snapshot().state)
  assertArrayEquals(byteArrayOf(1,2,3),Files.readAllBytes(f.root.resolve("tree/d/partial")))
 }
 private class Delivery:CoroutineDispatcher(){val queue=LinkedBlockingQueue<Runnable>();override fun dispatch(context:CoroutineContext,block:Runnable){queue.put(block)};fun next()=checkNotNull(queue.poll(5,TimeUnit.SECONDS)){"Caller return did not arrive"}}
 @Test fun lostSuccessfulReturnKeepsSameDiscoverablePhysicalAck()=fixture{f->
  val (work,permit)=f.partial();val dispatcher=Delivery();val entered=CountDownLatch(1);val release=CountDownLatch(1)
  f.budget.hook={entered.countDown();check(release.await(5,TimeUnit.SECONDS))}
  var actor:NativeIncompleteTreeDisposition?=null
  coroutineScope{
   val caller=async(dispatcher){f.session.disposeIncomplete(f.catalog,work,permit,Any()){actor=it}}
   dispatcher.next().run() // Factory caller is now suspended on actual Native task.
   try{assertTrue(entered.await(5,TimeUnit.SECONDS));release.countDown()
    val resultDelivery=dispatcher.next() // Actual all-node Native effect completed.
    caller.cancel();resultDelivery.run()
    while(!caller.isCompleted)dispatcher.next().run()
    try{caller.await();fail()}catch(_:CancellationException){}
   }finally{release.countDown()}
  }
  assertSame(actor,work.incompleteDisposition());work.verifyIncompleteDisposition(actor!!).ok();assertFalse(Files.exists(f.root.resolve("tree")))
  f.healthy=true
 }
 @Test fun reentrantRetainerCannotCloseThenStartAnUntrackedEffect()=fixture{f->
  val (work,permit)=f.partial();var actor:NativeIncompleteTreeDisposition?=null
  assertTrue(f.session.disposeIncomplete(f.catalog,work,permit,Any()){actual->actor=actual;assertTrue(runBlocking{actual.closeAndJoin()} is Outcome.Failed)} is Outcome.Failed)
  assertSame(actor,work.incompleteDisposition());assertTrue(work.verifyIncompleteDisposition(actor!!) is Outcome.Failed)
  assertArrayEquals(byteArrayOf(1,2,3),Files.readAllBytes(f.root.resolve("tree/d/partial")))
 }
}
