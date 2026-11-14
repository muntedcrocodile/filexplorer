package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/** Actual isolated Native files/task/metadata proof. No unlink effect is tested or
 * enabled. External temporary fixture teardown never claims production retirement. */
class NativeIncompleteTreeProofTest{
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.message)}
 private class Stop(val marker:Any):RuntimeException()
 private class Budget{var hook:(()->Unit)?=null;var used=0;val max=1000000;fun charge(n:Int){hook?.invoke();require(n>=0&&n<=max-used);used+=n}}
 private inner class F(val gate:PrivateIoGate,val member:PrivateIoMember,val owner:PrivateIoFile,val root:Path,
  val ns:PrivateArchiveTreeNamespace,val catalog:Any,val session:ManagedTreeCatalogSession){
  val budget=Budget();val slots=ArrayList<Long>()
  suspend fun partial():Pair<NativeTreeSourceWork,PrivateArchiveTreeProducer>{
   var p:PrivateArchiveTreeProducer?=null
   val work=ns.prepareSourceWork("tree",PrivateArchiveTreeBounds(maxNameBytes=10000,maxTotalBytes=100,deadlineNanos=System.nanoTime()+60000000000),budget::charge,{p=it},{})
   val original=Stop(Any())
   try{work.run{work.io{actual->val dir=actual.directory(actual.root,"d"){};val writer=actual.file(dir,"partial",10){};writer.write(byteArrayOf(1,2,3))};throw original};fail()}catch(t:Stop){assertSame(original,t)}
   work.closeAndJoin().ok();assertEquals(PrivateArchiveTreeState.INCOMPLETE_STOPPED,p!!.state())
   return work to p!!
  }
 }
 private fun fixture(action:suspend(F)->Unit)=runBlocking{
  val root=Files.createTempDirectory("incomplete-proof-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){}
  val owner=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){};val store=Any();val catalog=Any();val binding=member.bindStore(owner,store);val context=gate.initializeEvidence{}
  val managed=ManagedContentCatalogSession.open(member,binding,store,catalog,context){}
  val ns=PrivateArchiveTreeNamespace.open(member,binding,store,context){}
  val session=ManagedTreeCatalogSession.open(managed,catalog,ns){};val f=F(gate,member,owner,root,ns,catalog,session)
  try{action(f)}finally{
   assertTrue(gate.closeAndJoin() is Outcome.Failed)
   // Exact Native fixture slot handles, not reused FD integers or a logical upgrade.
   for(token in f.slots+listOf(owner.resource.token,member.resource.token))NativePrivateIo.closeSlot0(token)
   NativePrivateIo.closeGate0(gate.nativeId)
   Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::delete)}
  }
 }
 @Test fun actualPartialLineageIssuesOnlyOpaquePermitAfterTaskAndMetadataClosure()=fixture{f->
  val (work,p)=f.partial();val before=f.budget.used
  var opening:NativeIncompleteTreeOpening?=null
  val permit=work.freezeIncompleteForDisposition{opening=it;assertEquals(NativeIncompleteProofState.OPENING,it.snapshot().state);assertFalse(it.snapshot().taskCaptured)}.ok()
  val facts=f.session.inspectIncompleteProof(f.catalog,work,permit).ok()
  assertEquals("tree",facts.rawRootName);assertEquals(3,facts.entriesIncludingRoot);assertTrue(facts.proofSerial.startsWith("native-incomplete-v1:"))
  assertTrue(f.session.inspectIncompleteProof(Any(),work,permit) is Outcome.Failed)
  assertSame(permit,opening!!.confirmedPermit());assertTrue(opening!!.verifies(permit));assertEquals(0,opening!!.snapshot().resources)
  assertEquals(PrivateArchiveTreeState.INCOMPLETE_PROVEN,p.state());assertTrue(f.budget.used>before)
  assertArrayEquals(byteArrayOf(1,2,3),Files.readAllBytes(f.root.resolve("tree/d/partial")))
  assertTrue(work.freezeIncompleteForDisposition{} is Outcome.Failed) // No repeated proof/fresh allowance.
  assertEquals(1,f.gate.inspectTreeSourceWorks().size)
 }
 @Test fun changedInodeAliasesAndUnexpectedChildrenRefuseWithoutDeletingAnything()=runBlocking{
  for(change in 0..2)fixture{f->val (work,p)=f.partial();val file=f.root.resolve("tree/d/partial")
   when(change){0->{Files.move(file,f.root.resolve("original"));Files.write(file,byteArrayOf(9))};1->Files.createLink(f.root.resolve("alias"),file);else->Files.write(f.root.resolve("tree/d/extra"),byteArrayOf(8))}
   assertTrue(work.freezeIncompleteForDisposition{} is Outcome.Failed);assertEquals(PrivateArchiveTreeState.UNKNOWN,p.state())
   assertNull(work.incompleteOpening()!!.confirmedPermit());assertTrue(Files.exists(file))
  }
 }
 @Test fun budgetRefusalAndNativeNeverClaimOrReadLatchesRemainIndependent()=runBlocking{
  for(kind in 0..3)fixture{f->val (work,_)=f.partial()
   when(kind){0->f.budget.used=f.budget.max;1->assertTrue(NativePrivateIo.treeClaim0(f.session.native,100)<0);2->assertTrue(NativePrivateIo.treePermit0(f.session.native,0,2,10)<0);else->nativeResult(NativePrivateIo.treeManifestAttempt0())}
   assertFalse(work.snapshot().claimAttempted);assertFalse(work.snapshot().readAttempted)
   assertTrue(work.freezeIncompleteForDisposition{} is Outcome.Failed);assertNull(work.incompleteOpening()!!.confirmedPermit())
   assertArrayEquals(byteArrayOf(1,2,3),Files.readAllBytes(f.root.resolve("tree/d/partial")))
  }
 }
 @Test fun manifestAttemptAndOldOrUnknownProducerCanNeverBecomeEligible()=runBlocking{
  fixture{f->val (work,p)=f.partial();try{p.sealManifest{};fail()}catch(_:Exception){}
   assertTrue(work.snapshot().manifestAttempted);assertTrue(work.freezeIncompleteForDisposition{} is Outcome.Failed);assertNull(work.incompleteOpening())
  }
  fixture{f->Files.createDirectory(f.root.resolve("tree"));val work=f.ns.prepareSourceWork("tree",PrivateArchiveTreeBounds(maxNameBytes=100,maxTotalBytes=1,deadlineNanos=System.nanoTime()+60000000000),f.budget::charge,{},{})
   try{work.run{};fail()}catch(_:StorageFailure){}
   work.closeAndJoin().ok();assertTrue(work.freezeIncompleteForDisposition{} is Outcome.Failed);assertNull(work.incompleteOpening()!!.confirmedPermit())
  }
 }
 @Test fun cancellationAfterActualProofTaskCaptureJoinsAndRetainsPrimaryAndBytes()=fixture{f->
  val (work,p)=f.partial();val entered=java.util.concurrent.CountDownLatch(1);val release=java.util.concurrent.CountDownLatch(1)
  f.budget.hook={entered.countDown();check(release.await(5,java.util.concurrent.TimeUnit.SECONDS))}
  var opening:NativeIncompleteTreeOpening?=null
  coroutineScope{
   val caller=async(Dispatchers.Default){work.freezeIncompleteForDisposition{opening=it}}
   try{assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS));caller.cancel();release.countDown()
    try{caller.await();fail()}catch(_:CancellationException){}
   }finally{release.countDown()}
  }
  assertTrue(opening!!.snapshot().taskCaptured);assertEquals(NativeIncompleteProofState.UNKNOWN,opening!!.snapshot().state)
  assertNull(opening!!.confirmedPermit());assertEquals(PrivateArchiveTreeState.UNKNOWN,p.state())
  assertArrayEquals(byteArrayOf(1,2,3),Files.readAllBytes(f.root.resolve("tree/d/partial")))
 }
 @Test fun legacyProducerCannotAdoptEvenInternallyConstructedWorkOrObtainPermit()=runBlocking{
  val root=Files.createTempDirectory("legacy-no-proof-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){}
  val owner=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){};val store=Any();val context=gate.initializeEvidence{}
  val ns=PrivateArchiveTreeNamespace.open(member,member.bindStore(owner,store),store,context){}
  val p=ns.begin("tree",PrivateArchiveTreeBounds(maxNameBytes=100,maxTotalBytes=1,deadlineNanos=System.nanoTime()+60000000000)){}
  try{
   val fake=NativeTreeSourceWork(p,"tree",{})
   try{p.bindSourceWork(fake);fail()}catch(_:IllegalStateException){}
   try{fake.run{fail("Unissued source must not run")};fail()}catch(_:IllegalStateException){}
   assertTrue(fake.freezeIncompleteForDisposition{} is Outcome.Failed)
   assertEquals(NativeTreeWorkAllocation.NOT_ATTEMPTED,fake.snapshot().allocation)
   assertEquals(PrivateArchiveTreeState.BUILDING,p.state())
  }finally{p.freezeAndJoin().ok();gate.closeAndJoin().ok();Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::delete)}}
 }
 @Test fun actualMetadataCloseFailureBeforeOrAfterCloseNeverUpgradesPermit()=runBlocking{
  for(after in listOf(false,true))fixture{f->val (work,_)=f.partial();var attempts=0
   val result=work.freezeIncompleteOwned({}){slot->attempts++;f.slots+=slot;if(after)NativePrivateIo.closeSlot0(slot);5}
   assertTrue(result is Outcome.Failed);val opening=work.incompleteOpening()!!;assertNull(opening.confirmedPermit())
   val originalAttempts=attempts;assertTrue(opening.closeAndJoin() is Outcome.Failed);assertTrue(work.closeAndJoin() is Outcome.Failed);assertEquals(originalAttempts,attempts)
   assertTrue(Files.exists(f.root.resolve("tree/d/partial")))
  }
 }
}
