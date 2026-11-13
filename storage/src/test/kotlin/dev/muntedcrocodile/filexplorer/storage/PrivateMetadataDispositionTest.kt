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
/** Actual CONTROL descriptors/effects; synthetic close reports are NOT kernel faults.
 * Opaque fixture caller does not prove Engine cap/row/durable-disposition ordering. */
class PrivateMetadataDispositionTest{
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.message)}
 private inner class F(val root:Path,val gate:PrivateIoGate,val member:PrivateIoMember,val lock:PrivateIoFile){
  val files=ArrayList<PrivateIoFile>();val actors=ArrayList<PrivateMetadataDisposition>()
  fun file(name:String="cap.meta",closeActual:(Long)->Int=NativePrivateIo::closeSlot0):PrivateIoFile{
   member.claimFile(name,PrivateIoFilePurpose.TEMP_NEW){}.also{it.write(0,byteArrayOf(1,2,3));it.force();it.closeAndJoinSync()}
   // Actual original native control acquired before passing typed file. Only its
   // close report is wrapped; no scripted data/metadata or success is fabricated.
   val file=PrivateIoFile(member,PrivateIoFilePurpose.SNAPSHOT_READ,name,closeActual);files+=file
   gate.reserve(file.resource);nativeResult(NativePrivateIo.control0(file.resource.token,member.resource.token,privateComponentBytes(name),0));return file
  }
  suspend fun remove(file:PrivateIoFile)=member.removeMetadata(file){actors+=it}
  fun externalTeardown(){
   // Exact fixture Native IDs, never retry a raw FD or upgrade logical failure.
   for(r in actors.map{it.directory}+files.map{it.resource}+listOf(lock.resource,member.resource)){
    val n=NativePrivateIo.closeSlot0(r.token);assertTrue(n==0||n==9)
   }
   val n=NativePrivateIo.closeGate0(gate.nativeId);assertTrue(n==0||n==9)
   Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::delete)}
  }
 }
 private fun PrivateIoFile.closeAndJoinSync(){close()}
 private suspend fun fixture(action:suspend(F)->Unit){
  val root=Files.createTempDirectory("control-retire-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){}
  val owner=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){};val f=F(root,gate,member,owner)
  try{action(f)}finally{f.externalTeardown()}
 }
 @Test fun fiveThousandTypedMetadataDeletesReclaimBoundedControlsAndRequireExactAck()=runBlocking{fixture{f->
  var old:PrivateMetadataDisposition?=null
  repeat(5000){val file=f.file();old?.let{assertTrue(file.verifyMetadataDisposition(it) is Outcome.Failed)}
   f.remove(file).ok();val actor=f.actors.last();file.verifyMetadataDisposition(actor).ok();actor.closeAndJoin().ok();old=actor
   assertFalse(Files.exists(f.root.resolve("cap.meta")));assertTrue(f.gate.snapshot().ownedResources<5)
   assertTrue(f.remove(file) is Outcome.Failed)}
  Files.newDirectoryStream(f.root).use{assertEquals(listOf("owner.lock"),it.map{p->p.fileName.toString()})}
  f.gate.closeAndJoin().ok()
 }}
 @Test fun ownerAndTemporaryPurposesRefuseBeforeAnyMutationOrCallback()=runBlocking{fixture{f->
  assertTrue(f.member.removeMetadata(f.lock){fail()} is Outcome.Failed)
  val temp=f.member.claimFile("temporary",PrivateIoFilePurpose.TEMP_NEW){};f.files+=temp
  assertTrue(f.member.removeMetadata(temp){fail()} is Outcome.Failed)
  assertTrue(Files.exists(f.root.resolve("temporary")));temp.closeAndJoin().ok()
 }}
 @Test fun registeredContentAndWrongMemberNeverBecomeMetadataDeletionAuthority()=runBlocking{fixture{f->
  val file=f.file();val other=f.member.child("other",true){}
  assertTrue(other.removeMetadata(file){fail()} is Outcome.Failed);other.resource.closeNow().ok()
  val actual=Any();val context=f.gate.initializeEvidence{}
  val ns=PrivateContentNamespace.openArchive(f.member,f.member.bindStore(f.lock,actual),actual,context){}
  var producer:PrivateContentProducer?=null
  try{ns.createArchiveOutput("cap.meta",10){producer=it};fail()}catch(_:StorageFailure){}
  assertTrue(f.remove(file) is Outcome.Failed)
  assertArrayEquals(byteArrayOf(1,2,3),Files.readAllBytes(f.root.resolve("cap.meta")))
  producer!!.freezeAndJoin().ok()
 }}
 @Test fun aliasesAndReplacementKeepUnknownAndNeverDeleteUnrecordedBytes()=runBlocking{
  for(alias in listOf(true,false))fixture{f->val file=f.file()
   if(alias)Files.createLink(f.root.resolve("alias"),f.root.resolve("cap.meta"))else{Files.move(f.root.resolve("cap.meta"),f.root.resolve("old"));Files.write(f.root.resolve("cap.meta"),byteArrayOf(9))}
   assertTrue(f.remove(file) is Outcome.Failed);val actor=f.actors.single()
   assertEquals(PrivateDispositionState.UNKNOWN,actor.snapshot().state);assertTrue(file.verifyMetadataDisposition(actor) is Outcome.Failed)
   assertTrue(actor.closeAndJoin() is Outcome.Failed);assertTrue(f.remove(file) is Outcome.Failed)
   assertArrayEquals(if(alias)byteArrayOf(1,2,3)else byteArrayOf(9),Files.readAllBytes(f.root.resolve(if(alias)"alias"else"cap.meta")))
   assertTrue(f.gate.closeAndJoin() is Outcome.Failed)
  }
 }
 @Test fun beforeAndAfterActualFileCloseReportsStayStickyWithoutRetryAfterUnlink()=runBlocking{
  for(after in listOf(false,true))fixture{f->var attempts=0;val file=f.file{slot->attempts++;if(after)assertEquals(0,NativePrivateIo.closeSlot0(slot));5}
   assertTrue(f.remove(file) is Outcome.Failed);assertFalse(Files.exists(f.root.resolve("cap.meta")))
   val actor=f.actors.single();assertEquals(1,attempts);assertTrue(actor.closeAndJoin() is Outcome.Failed);assertEquals(1,attempts)
   assertTrue(file.verifyMetadataDisposition(actor) is Outcome.Failed);assertTrue(f.gate.closeAndJoin() is Outcome.Failed);assertEquals(1,attempts)
  }
 }
 private class Caller:CoroutineDispatcher(){private val q=LinkedBlockingQueue<Runnable>();override fun dispatch(context:CoroutineContext,block:Runnable){q.put(block)};fun next()=q.poll(5,TimeUnit.SECONDS)?:error("Controlled metadata delivery absent")}
 @Test fun pendingDispositionNameAlsoRefusesSnapshotReplacement()=runBlocking{fixture{f->
  val entered=CountDownLatch(1);val release=CountDownLatch(1)
  val file=f.file{slot->entered.countDown();check(release.await(5,TimeUnit.SECONDS));NativePrivateIo.closeSlot0(slot)}
  val replacement=f.member.claimFile("replacement",PrivateIoFilePurpose.TEMP_NEW){};f.files+=replacement
  replacement.write(0,byteArrayOf(9));replacement.force()
  val removing=async(Dispatchers.Default){f.remove(file)}
  try{assertTrue(entered.await(5,TimeUnit.SECONDS));assertFalse(Files.exists(f.root.resolve("cap.meta")))
   var opening:PrivateIoFileOpening?=null
   try{f.member.replace(replacement,"cap.meta"){opening=it};fail("Pending metadata name was replaced")}catch(_:StorageFailure){}
   opening!!.close().ok();assertFalse(Files.exists(f.root.resolve("cap.meta")))
   assertArrayEquals(byteArrayOf(9),Files.readAllBytes(f.root.resolve("replacement")))
  }finally{release.countDown();removing.await().ok();replacement.closeAndJoin().ok()}
 }}
 @Test fun cancelledReturnKeepsActualAckAndUnknownNameCannotBeRecreatedBeforeAck()=runBlocking{fixture{f->
  val entered=CountDownLatch(1);val release=CountDownLatch(1)
  val file=f.file{slot->entered.countDown();check(release.await(5,TimeUnit.SECONDS));NativePrivateIo.closeSlot0(slot)}
  val caller=Caller();val removing=async(caller){f.remove(file)}
  try{caller.next().run();assertTrue(entered.await(5,TimeUnit.SECONDS))
   var opening:PrivateIoFileOpening?=null
   try{f.member.claimFile("cap.meta",PrivateIoFilePurpose.TEMP_NEW){opening=it};fail()}catch(_:StorageFailure){}
   opening!!.close().ok();assertFalse(Files.exists(f.root.resolve("cap.meta")))
   release.countDown();val delivery=caller.next();removing.cancel();delivery.run();while(!removing.isCompleted)caller.next().run()
   try{removing.await();fail()}catch(_:CancellationException){}
   val actor=f.actors.single();actor.closeAndJoin().ok();file.verifyMetadataDisposition(actor).ok();assertEquals(PrivateDispositionState.DISPOSED,actor.snapshot().state)
  }finally{release.countDown()}
 }}
 @Test fun throwingRetainKeepsOriginalCancelAndFileOwnerBeforeAnyEffect()=runBlocking{fixture{f->
  val file=f.file();val cancel=java.util.concurrent.CancellationException("Controlled metadata capture")
  try{f.member.removeMetadata(file){f.actors+=it;throw cancel};fail()}catch(actual:java.util.concurrent.CancellationException){assertSame(cancel,actual)}
  assertTrue(Files.exists(f.root.resolve("cap.meta")));assertTrue(f.actors.single().closeAndJoin() is Outcome.Failed)
  assertTrue(f.remove(file) is Outcome.Failed)
 }}
}
