package dev.muntedcrocodile.filexplorer.storage
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.file.Files

/** Actual Native bytes/task/descendant/closure evidence, not archive integration,
 * Android, unknown repair, durable owner-policy or incomplete-disposal proof. */
class NativeTreeSourceWorkTest{
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.message)}
 private class Controlled(val token:Any):RuntimeException()
 private fun fixture(action:suspend(PrivateIoGate,PrivateIoMember,PrivateIoFile,PrivateIoStoreBinding,Any,Any,LocalStrictEvidenceContext,PrivateArchiveTreeNamespace)->Unit)=runBlocking{
  val path=Files.createTempDirectory("native-sourcework-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(path){}
  val lock=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){};val store=Any();val catalog=Any();val binding=member.bindStore(lock,store);val context=gate.initializeEvidence{}
  val ns=PrivateArchiveTreeNamespace.open(member,binding,store,context){}
  try{action(gate,member,lock,binding,store,catalog,context,ns)}finally{
   val closed=gate.closeAndJoin()
   if(closed is Outcome.Failed){
    // Exact isolated fixture resource cleanup, NOT logical source-work retirement.
    lock.resource.closeNow();member.resource.closeNow();NativePrivateIo.closeGate0(gate.nativeId)
   }
   Files.walk(path).use{it.sorted(Comparator.reverseOrder()).forEach(Files::delete)}
  }
 }
 private fun limits()=PrivateArchiveTreeBounds(maxNameBytes=10000,maxTotalBytes=100,deadlineNanos=System.nanoTime()+60000000000)
 @Test fun actualSeekDataDescendantWritesButForeignAndCleanupThreadsRefuse()=fixture{gate,member,_,binding,store,catalog,context,ns->
  val sourceNs=PrivateContentNamespace.openArchive(member,binding,store,context){}
  val source=sourceNs.createArchiveOutput("source",1,1000){};source.write(byteArrayOf(7));source.seal()
  val managed=ManagedContentCatalogSession.open(member,binding,store,catalog,context){}
  val session=ManagedTreeCatalogSession.open(managed,catalog,ns){}
  repeat(2){cycle->
   var p:PrivateArchiveTreeProducer?=null
   val work=ns.prepareSourceWork("tree",limits(),{p=it}){w->
    assertEquals(NativeTreeWorkAllocation.NOT_ATTEMPTED,w.snapshot().allocation)
    assertFalse(Files.exists(java.nio.file.Path.of(member.sourceLocation.navigationPath.value,"tree")))
   }
   val m=work.run{producer->
    assertSame(p,producer)
    withContext(Dispatchers.Default){try{producer.directory(producer.root,"foreign"){};fail()}catch(_:IllegalStateException){}}
    repeat(40){ordinal->
    var seek:OwnedPrivateSeekable?=null
    source.openBorrowedSeekable(PrivateSeekBounds(10,10,10,System.nanoTime()+60000000000)){actual->seek=actual;work.attachSeek(actual)}.ok()
    seek!!.io{channel->
     runBlocking{assertTrue(work.closeAndJoin() is Outcome.Failed)}
     val ticket=seek!!.beginCodecAcquisition()
     ticket.capture(Any()){
      try{producer.directory(producer.root,"cleanup"){};fail()}catch(_:IllegalStateException){}
     }
     val b=ByteBuffer.allocate(1);assertEquals(1,channel.read(b))
     val writer=producer.file(producer.root,"f$cycle-$ordinal",1){};writer.write(b.array());writer.sealAndClose{}
     // Deliberately leave actual codec ticket for tracked CLOSE-only cleanup.
    }
    work.settleSeek(seek!!).ok();work.settleSeek(seek!!).ok();assertEquals(0,work.snapshot().retainedSeeks)
    }
    work.io{it.sealManifest{}.ok()}
   }
   assertTrue(work.snapshot().manifestAttempted);work.closeAndJoin().ok();assertTrue(work.snapshot().sourceJoined)
   assertFalse(Files.exists(java.nio.file.Path.of(member.sourceLocation.navigationPath.value,"tree/cleanup")))
   session.freezeForDisposition(catalog,p!!,m).ok();session.disposeTree(catalog,p!!,m,Any()){}.ok()
   assertTrue(gate.inspectTreeSourceWorks().isEmpty())
  }
  source.freezeAndJoin().ok();source.dispose{}.ok()
 }
 @Test fun throwingRetainerLeavesNoTaskAndNoRootButActualOwnerHeld()=fixture{gate,member,_,_,_,_,_,ns->
  val injected=Controlled(Any());var w:NativeTreeSourceWork?=null
  try{ns.prepareSourceWork("tree",limits(),{}){w=it;throw injected};fail()}catch(t:Controlled){assertSame(injected,t)}
  assertEquals(NativeTreeWorkAllocation.NOT_ATTEMPTED,w!!.snapshot().allocation)
  assertTrue(w!!.closeAndJoin() is Outcome.Failed);assertEquals(1,gate.inspectTreeSourceWorks().size)
  assertFalse(Files.exists(java.nio.file.Path.of(member.sourceLocation.navigationPath.value,"tree")))
 }
 @Test fun capturedJobAllocationFailureStaysUnknownAfterActualJoin()=fixture{gate,member,_,_,_,_,_,ns->
  val w=ns.prepareSourceWork("tree",limits(),{},{})
  val injected=Controlled(Any())
  try{w.runOwned({fail("Task body must not start")},{throw injected});fail()}catch(t:Controlled){assertSame(injected,t)}
  assertEquals(NativeTreeWorkAllocation.UNKNOWN,w.snapshot().allocation)
  assertTrue(w.closeAndJoin() is Outcome.Failed);assertTrue(w.closeAndJoin() is Outcome.Failed)
  assertFalse(w.snapshot().taskCaptured);assertEquals(1,gate.inspectTreeSourceWorks().size)
  assertFalse(Files.exists(java.nio.file.Path.of(member.sourceLocation.navigationPath.value,"tree")))
 }
 @Test fun cooperativeCancellationJoinsActualPartialWriterButNeverAuthorizesCleanup()=fixture{gate,member,_,_,_,_,_,ns->
  var p:PrivateArchiveTreeProducer?=null;val work=ns.prepareSourceWork("tree",limits(),{p=it},{})
  val entered=CompletableDeferred<Unit>()
  coroutineScope{
   val caller=async{work.run{work.io{producer->val writer=producer.file(producer.root,"partial",1){};writer.write(byteArrayOf(4))};entered.complete(Unit);awaitCancellation()}}
   entered.await();caller.cancel();try{caller.await();fail()}catch(_:CancellationException){}
  }
  work.closeAndJoin().ok();assertTrue(work.snapshot().sourceJoined);assertTrue(work.snapshot().failed)
  assertEquals(PrivateArchiveTreeState.UNKNOWN,p!!.state());assertFalse(work.snapshot().manifestAttempted)
  assertArrayEquals(byteArrayOf(4),Files.readAllBytes(java.nio.file.Path.of(member.sourceLocation.navigationPath.value,"tree/partial")))
  assertEquals(1,gate.inspectTreeSourceWorks().size);assertTrue(gate.closeAndJoin() is Outcome.Failed)
 }
 @Test fun failedManifestAttemptLatchesEvenWithoutIssuedManifest()=fixture{gate,_,_,_,_,_,_,ns->
  val work=ns.prepareSourceWork("tree",limits(),{},{})
  work.run{work.io{p->assertTrue(p.sealManifest{throw Controlled(Any())} is Outcome.Failed)}}
  assertTrue(work.snapshot().manifestAttempted);work.closeAndJoin().ok()
  assertEquals(1,gate.inspectTreeSourceWorks().size);assertTrue(gate.closeAndJoin() is Outcome.Failed)
 }
}
