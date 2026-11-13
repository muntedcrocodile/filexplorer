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

/** Actual Linux JNI/files/tasks, not Android execution or App cohort coverage. */
class NativeLocalIoTest{
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.message)}
 private fun Path.loc()=Location.Local(AbsolutePath(toString()))
 private inner class F(val root:Path,val gate:PrivateIoGate,val member:PrivateIoMember,val owner:PrivateIoFile,val io:NativeLocalIo){
  val public=root.resolve("public");val cleanup=ArrayList<Long>()
  suspend fun externalTeardown(){
   io.closeAndJoin();gate.closeAndJoin()
   // Exact Native fixture ids only after controlled close-report faults. No raw FD
   // retry or production logical upgrade; only isolated temporary test state.
   for(id in cleanup+listOf(owner.resource.token,member.resource.token)){val n=NativePrivateIo.closeSlot0(id);assertTrue(n==0||n==9)}
   val n=NativePrivateIo.closeGate0(gate.nativeId);assertTrue(n==0||n==9)
   Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::delete)}
  }
 }
 private suspend fun fixture(action:suspend(F)->Unit){
  val root=Files.createTempDirectory("native-user-");val private=Files.createDirectory(root.resolve("private"));Files.createDirectory(root.resolve("public"))
  val gate=PrivateIoGate.open{};val member=gate.enrollRoot(private){};val owner=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){}
  val io=NativeLocalIo.create(gate,gate.initializeEvidence{}){};val f=F(root,gate,member,owner,io)
  try{action(f)}finally{f.externalTeardown()}
 }
 @Test fun actualUnicodeHiddenAndLinkMetadataPagedWithoutSkippedOrNormalizedNames()=runBlocking{fixture{f->
  val names=(0..300).map{"entry-$it"}+listOf(".hidden","界-😀","a%2Fb","a\\b")
  for(name in names)Files.write(f.public.resolve(name),byteArrayOf(1))
  Files.createSymbolicLink(f.public.resolve("link"),Path.of("界-😀"))
  var dir:NativeLocalDirectory?=null
  f.io.openDirectory(f.public.loc(),NativeLocalDirectoryBounds(deadlineNanos=System.nanoTime()+60000000000)){dir=it}.ok()
  val found=ArrayList<DirectoryEntry>()
  do{val page=dir!!.nextPage().ok();assertTrue(page.entries.size<=128);found+=page.entries}while(!page.eofObserved)
  assertEquals((names+"link").toSet(),found.map{it.rawName}.toSet());assertEquals(names.size+1,found.size)
  val link=found.single{it.rawName=="link"};assertEquals(EntryType.SYMBOLIC_LINK,link.metadata.type.valueOrNull());assertEquals("界-😀",link.metadata.symlinkTarget.valueOrNull())
  assertEquals(f.public.resolve("a%2Fb").loc(),found.single{it.rawName=="a%2Fb"}.location)
  dir!!.closeAndJoin().ok();assertTrue(f.io.inspectOpenings().isEmpty());assertEquals(PrivateIoGatePhase.DENY_ALL,f.gate.snapshot().phase)
 }}
 @Test fun privateRootControlsAliasesContentAndTreeRefuseBeforeOrdinaryDescriptor()=runBlocking{fixture{f->
  val context=f.io.context // genuine retained SAME context; never reinitialize
  val store=Any();val binding=f.member.bindStore(f.owner,store)
  val ns=PrivateContentNamespace.openArchive(f.member,binding,store,context){}
  val p=ns.createArchiveOutput("private.bin",4){};p.write(byteArrayOf(1,2,3));p.seal()
  Files.createLink(f.public.resolve("owner-alias"),f.root.resolve("private/owner.lock"))
  f.member.claimFile("journal.bin",PrivateIoFilePurpose.TEMP_NEW){}.also{it.write(0,byteArrayOf(7));it.close()}
  Files.createLink(f.public.resolve("control-alias"),f.root.resolve("private/journal.bin"))
  Files.createLink(f.public.resolve("content-alias"),f.root.resolve("private/private.bin"))
  val tree=PrivateArchiveTreeNamespace.open(f.member,binding,store,context){}
  val t=tree.begin("tree",PrivateArchiveTreeBounds(maxNameBytes=1000,maxTotalBytes=1,deadlineNanos=System.nanoTime()+60000000000)){}
  val w=t.file(t.root,"file",1){};w.write(byteArrayOf(5));w.sealAndClose{};t.sealManifest{}.ok()
  Files.createLink(f.public.resolve("tree-alias"),f.root.resolve("private/tree/file"))
  for(path in listOf(f.root.resolve("private"),f.root.resolve("private/owner.lock"),f.public.resolve("owner-alias"),f.public.resolve("control-alias"),f.public.resolve("content-alias"),f.public.resolve("tree-alias"))){
   val r=PrivateIoResource(f.gate);f.gate.reserve(r)
   assertEquals(13,NativePrivateIo.userMetadata0(r.token,privatePathBytes(path.toString())))
   val facts=LongArray(3);nativeResult(NativePrivateIo.userFacts0(r.token,facts));assertEquals(0L,facts[1]);r.closeNow().ok()
  }
  p.freezeAndJoin().ok();t.freezeAndJoin().ok()
 }}
 @Test fun strictActualBytesEofCapsAndCurrentPathReplacementAreSeparateChecks()=runBlocking{fixture{f->
  val path=f.public.resolve("file");val bytes="actual界😀".toByteArray();Files.write(path,bytes)
  val e=f.io.inspect(path.loc()){}.ok();var reader:OwnedStrictRead?=null
  f.io.openStrict(StrictReadRequest(SourceObject(e.location,e.evidence),bytes.size.toLong()+1)){reader=it}.ok()
  val buffer=ByteArray(100);assertEquals(bytes.size,reader!!.read(buffer));assertArrayEquals(bytes,buffer.copyOf(bytes.size));assertEquals(-1,reader!!.read(buffer))
  assertTrue(reader!!.finish().ok().eofObserved);reader!!.closeAndJoin().ok();reader!!.closeAndJoin().ok()
  assertTrue(f.io.inspectOwnedIo().ok().entries.isEmpty())
  repeat(40){f.io.openStrict(StrictReadRequest(SourceObject(e.location,e.evidence),100)){reader=it}.ok();reader!!.closeAndJoin().ok()}
  f.io.openStrict(StrictReadRequest(SourceObject(e.location,e.evidence),bytes.size.toLong())){reader=it}.ok()
  assertEquals(bytes.size,reader!!.read(buffer));assertFalse(reader!!.snapshot().eofObserved)
  Files.move(path,f.public.resolve("old"));Files.write(path,bytes)
  assertTrue(reader!!.finish() is Outcome.Failed);reader!!.closeAndJoin().ok()
 }}
 @Test fun symlinkTraversalAndUnknownFilesystemNeverPromoteToStrictContent()=runBlocking{fixture{f->
  Files.createSymbolicLink(f.public.resolve("alias"),f.root.resolve("private"))
  assertTrue(f.io.inspect(f.public.resolve("alias/owner.lock").loc()){} is Outcome.Failed)
  val link=f.io.inspect(f.public.resolve("alias").loc()){}.ok();assertEquals(EntryType.SYMBOLIC_LINK,link.metadata.type.valueOrNull())
  val proc=f.io.inspect(Path.of("/proc/version").loc()){}.ok();assertNull(proc.evidence.objectToken);assertTrue(proc.metadata.mode is Metadata.Synthetic)
  val r=PrivateIoResource(f.gate);f.gate.reserve(r);nativeResult(NativePrivateIo.userMetadata0(r.token,privatePathBytes("/proc/version")))
  assertEquals(95,NativePrivateIo.userPromote0(r.token,false));val facts=LongArray(3);nativeResult(NativePrivateIo.userFacts0(r.token,facts));assertEquals(0L,facts[1]);r.closeNow().ok()
 }}
 @Test fun directoryChangesAndExhaustedBoundsRetainEarlierActualPagesOnly()=runBlocking{fixture{f->
  repeat(200){Files.write(f.public.resolve("file$it"),byteArrayOf(7))}
  var dir:NativeLocalDirectory?=null
  f.io.openDirectory(f.public.loc(),NativeLocalDirectoryBounds(deadlineNanos=System.nanoTime()+60000000000)){dir=it}.ok()
  val first=dir!!.nextPage().ok();assertEquals(128,first.entries.size);assertFalse(first.eofObserved)
  Files.write(f.public.resolve("added"),byteArrayOf(9));assertTrue(dir!!.nextPage() is Outcome.Failed);assertSame(first,dir!!.lastPage())
  f.io.openDirectory(f.public.loc(),NativeLocalDirectoryBounds(maxEntries=1,deadlineNanos=System.nanoTime()+60000000000)){dir=it}.ok()
  val bounded=dir!!.nextPage().ok();assertEquals(1,bounded.entries.size);assertFalse(bounded.eofObserved)
  assertTrue(dir!!.nextPage() is Outcome.Failed);assertSame(bounded,dir!!.lastPage())
 }}
 @Test fun throwingCallbackAndZeroCapDoNoContentAcquisition()=runBlocking{fixture{f->
  val cancel=java.util.concurrent.CancellationException("Controlled capture");var captured:NativeLocalOpening?=null
  try{f.io.inspect(f.public.resolve("missing").loc()){captured=it;throw cancel};fail()}catch(actual:java.util.concurrent.CancellationException){assertSame(cancel,actual)}
  assertTrue(captured!!.snapshot().closed);assertTrue(f.io.inspectOpenings().isEmpty())
  val source=SourceObject(f.public.resolve("missing").loc(),ObjectEvidence("chosen","revision"))
  assertTrue(f.io.openStrict(StrictReadRequest(source,0)){fail()} is Outcome.Failed)
  assertTrue(f.io.inspectOwnedIo().ok().entries.isEmpty())
 }}
 @Test fun actualCloseFaultStaysDiscoverableAndDoesNotReleaseRootOwner()=runBlocking{
  for(after in listOf(false,true))fixture{f->val path=f.public.resolve("file");Files.write(path,byteArrayOf(1));var attempts=0;var opening:NativeLocalOpening?=null
   assertTrue(f.io.inspectOwned(path.loc(),{opening=it}){slot->attempts++;f.cleanup+=slot;if(after)nativeResult(NativePrivateIo.closeSlot0(slot));5} is Outcome.Failed)
   assertEquals(1,attempts);assertTrue(opening!!.closeAndJoin() is Outcome.Failed);assertEquals(1,attempts)
   assertTrue(f.io.inspectOpenings().single().failed);assertTrue(f.gate.closeAndJoin() is Outcome.Failed)
   assertEquals(0,NativePrivateIo.stat0(f.owner.resource.token,false,LongArray(16)))
  }
 }
 private class Caller:CoroutineDispatcher(){private val q=LinkedBlockingQueue<Runnable>();override fun dispatch(context:CoroutineContext,block:Runnable){q.put(block)};fun next()=q.poll(5,TimeUnit.SECONDS)?:error("Controlled Local delivery absent")}
 @Test fun cancelledMetadataReturnJoinsActualWorkAndKeepsCapturedObservation()=runBlocking{fixture{f->
  val path=f.public.resolve("file");Files.write(path,byteArrayOf(1));val entered=CountDownLatch(1);val release=CountDownLatch(1);var opening:NativeLocalOpening?=null
  val caller=Caller();val task=async(caller){f.io.inspectOwned(path.loc(),{opening=it},beforeMetadata={entered.countDown();check(release.await(5,TimeUnit.SECONDS))})}
  try{caller.next().run();assertTrue(entered.await(5,TimeUnit.SECONDS));release.countDown();val delivery=caller.next();task.cancel();delivery.run()
   while(!task.isCompleted)caller.next().run();try{task.await();fail()}catch(_:CancellationException){}
   assertEquals(path.loc(),opening!!.snapshot().observed!!.location);opening!!.closeAndJoin().ok();assertTrue(f.io.inspectOpenings().isEmpty())
  }finally{release.countDown()}
 }}
 @Test fun rootRetirementJoinsOriginalBlockedMetadataWorkBeforeClosingOwner()=runBlocking{fixture{f->
  val path=f.public.resolve("file");Files.write(path,byteArrayOf(1));val entered=CountDownLatch(1);val release=CountDownLatch(1)
  val task=async(Dispatchers.Default){f.io.inspectOwned(path.loc(),{},beforeMetadata={entered.countDown();check(release.await(5,TimeUnit.SECONDS))})}
  try{assertTrue(entered.await(5,TimeUnit.SECONDS));val closing=async(Dispatchers.Default){f.gate.closeAndJoin()}
   while(f.gate.snapshot().phase==PrivateIoGatePhase.DENY_ALL)yield()
   assertFalse(closing.isCompleted);assertEquals(0,NativePrivateIo.stat0(f.owner.resource.token,false,LongArray(16)))
   release.countDown();val result=try{task.await()}catch(_:CancellationException){null};assertTrue(result==null||result is Outcome.Failed)
   closing.await().ok();assertEquals(PrivateIoGatePhase.CLOSED,f.gate.snapshot().phase)
  }finally{release.countDown()}
 }}
 @Test fun actualMetadataThreadCannotRetireItselfOrOriginalRoot()=runBlocking{fixture{f->
  val path=f.public.resolve("file");Files.write(path,byteArrayOf(1));var actual:NativeLocalOpening?=null
  f.io.inspectOwned(path.loc(),{actual=it},beforeMetadata={runBlocking{
   assertTrue(actual!!.closeAndJoin() is Outcome.Failed);assertTrue(f.gate.closeAndJoin() is Outcome.Failed)
   assertEquals(PrivateIoGatePhase.DENY_ALL,f.gate.snapshot().phase)
  }}).ok();assertTrue(actual!!.snapshot().closed)
 }}
 @Test fun callerCancellationRemainsPrimaryWhenActualMetadataCloseReportFails()=runBlocking{fixture{f->
  val path=f.public.resolve("file");Files.write(path,byteArrayOf(1));val entered=CountDownLatch(1);val release=CountDownLatch(1);var actual:NativeLocalOpening?=null
  val caller=Caller();val cancel=java.util.concurrent.CancellationException("Original metadata caller cancellation")
  var serviceFailure:Throwable?=null
  val task=async(caller){try{f.io.inspectOwned(path.loc(),{actual=it},beforeMetadata={entered.countDown();check(release.await(5,TimeUnit.SECONDS))}){slot->f.cleanup+=slot;nativeResult(NativePrivateIo.closeSlot0(slot));5}}
   catch(primary:Throwable){serviceFailure=primary;throw primary}}
  try{caller.next().run();assertTrue(entered.await(5,TimeUnit.SECONDS));release.countDown();val delivery=caller.next();task.cancel(cancel);delivery.run()
   while(!task.isCompleted)caller.next().run();try{task.await();fail()}catch(primary:CancellationException){
    // Coroutine stack recovery may copy CE across await, preserving original cause.
    val chain=generateSequence<Throwable>(primary){it.cause}.toList();assertTrue("Original job cancellation retained",chain.any{it===cancel})}
   val thrown=generateSequence(serviceFailure){it.cause}.toList()
   assertTrue("Service preserves original cancellation cause",thrown.any{it===cancel})
   assertTrue("Service attaches actual cleanup attention before rethrow",thrown.any{it.suppressed.isNotEmpty()})
   assertTrue(actual!!.closeAndJoin() is Outcome.Failed);assertTrue(f.io.inspectOpenings().single().failed)
   assertTrue(f.gate.closeAndJoin() is Outcome.Failed)
  }finally{release.countDown()}
 }}
 @Test fun genericReaderUsesActualBytesOffsetCapAndNoSemanticReceipt()=runBlocking{fixture{f->
  val path=f.public.resolve("live");Files.write(path,byteArrayOf(1,2,3,4));var reader:NativeLocalReader?=null
  f.io.openRead(path.loc(),null,1,NativeLocalReadBounds(4)){reader=it}.ok()
  val facts=f.io.inspectOwnedIo().ok().entries.single();assertEquals(OwnedIoOperation.READ,facts.operation);assertNull(facts.strictRead);assertNull(facts.read);assertNull(facts.source)
  val buffer=ByteArray(20);assertEquals(3,reader!!.read(buffer));assertArrayEquals(byteArrayOf(2,3,4),buffer.copyOf(3));assertEquals(-1,reader!!.read(buffer));assertEquals(2L,reader!!.progress().readCalls)
  reader!!.closeAndJoin().ok();assertTrue(f.io.inspectOwnedIo().ok().entries.isEmpty())
  f.io.openRead(path.loc(),null,0,NativeLocalReadBounds(4)){reader=it}.ok();assertEquals(4,reader!!.read(buffer));assertFalse(reader!!.progress().eofObserved)
  try{reader!!.read(buffer);fail()}catch(_:java.io.IOException){};assertTrue(reader!!.snapshot().closed)
  assertTrue(f.io.openRead(path.loc(),null,0,NativeLocalReadBounds(0)){fail()} is Outcome.Failed)
  Files.write(path,byteArrayOf());f.io.openRead(path.loc(),null,0,NativeLocalReadBounds(1)){reader=it}.ok()
  assertEquals(-1,reader!!.read(buffer));assertEquals(1L,reader!!.progress().readCalls);reader!!.close()
 }}
 @Test fun genericReadNeverDropsExpectedFactsPrivateBarrierOrUnknownFilesystemDenial()=runBlocking{fixture{f->
  val path=f.public.resolve("live");Files.write(path,byteArrayOf(1));val original=f.io.inspect(path.loc()){}.ok();Files.write(path,byteArrayOf(2,3))
  var opens=-1L
  assertTrue(f.io.openReadOwned(path.loc(),original.evidence,0,NativeLocalReadBounds(10),{}){slot->val v=LongArray(3);nativeResult(NativePrivateIo.userFacts0(slot,v));opens=v[1];NativePrivateIo.closeSlot0(slot)} is Outcome.Failed)
  assertEquals(0L,opens)
  Files.createLink(f.public.resolve("alias"),f.root.resolve("private/owner.lock"))
  assertTrue(f.io.openRead(f.public.resolve("alias").loc(),null,0,NativeLocalReadBounds(10)){} is Outcome.Failed)
  var reader:NativeLocalReader?=null
  assertTrue(f.io.openRead(Path.of("/proc/version").loc(),null,0,NativeLocalReadBounds(4096)){reader=it} is Outcome.Failed)
  f.io.openRead(path.loc(),null,0,NativeLocalReadBounds(10)){reader=it}.ok();Files.write(path,byteArrayOf(9,8))
  val bytes=ByteArray(2);assertEquals(2,reader!!.read(bytes));assertArrayEquals(byteArrayOf(9,8),bytes);reader!!.closeAndJoin().ok()
 }}
 @Test fun genericReadersShareRead32AndOriginalRootJoinsAllWithoutNewQuota()=runBlocking{fixture{f->
  val path=f.public.resolve("live");Files.write(path,byteArrayOf(1));val e=f.io.inspect(path.loc()){}.ok();val readers=ArrayList<NativeLocalReader>()
  repeat(32){f.io.openRead(path.loc(),null,0,NativeLocalReadBounds(2)){readers+=it}.ok()}
  assertTrue(f.io.openStrict(StrictReadRequest(SourceObject(e.location,e.evidence),2)){fail()} is Outcome.Failed)
  assertTrue(f.io.openRead(path.loc(),null,0,NativeLocalReadBounds(2)){fail()} is Outcome.Failed)
  f.io.closeAndJoin().ok();assertTrue(f.io.inspectOwnedIo().ok().entries.isEmpty());for(reader in readers){assertTrue(reader.snapshot().closed);reader.closeAndJoin().ok()}
 }}
 @Test fun genericAcquisitionCancelledDeliveryAndRawCloseFaultKeepActualCustody()=runBlocking{
  fixture{f->val path=f.public.resolve("file");Files.write(path,byteArrayOf(1));var reader:NativeLocalReader?=null
   val entered=CountDownLatch(1);val release=CountDownLatch(1);val caller=Caller()
   val task=async(caller){f.io.openReadOwned(path.loc(),null,0,NativeLocalReadBounds(2),{reader=it},beforeAcquire={entered.countDown();check(release.await(5,TimeUnit.SECONDS))})}
   try{caller.next().run();assertTrue(entered.await(5,TimeUnit.SECONDS));release.countDown();val delivery=caller.next();task.cancel();delivery.run()
    while(!task.isCompleted)caller.next().run();try{task.await();fail()}catch(_:CancellationException){}
    reader!!.closeAndJoin().ok();assertTrue(f.io.inspectOwnedIo().ok().entries.isEmpty())
   }finally{release.countDown()}
  }
  for(after in listOf(false,true))fixture{f->val path=f.public.resolve("file");Files.write(path,byteArrayOf(1));var reader:NativeLocalReader?=null;var attempts=0
   f.io.openReadOwned(path.loc(),null,0,NativeLocalReadBounds(2),{reader=it}){slot->attempts++;f.cleanup+=slot;if(after)nativeResult(NativePrivateIo.closeSlot0(slot));5}.ok()
   assertTrue(reader!!.closeAndJoin() is Outcome.Failed);assertTrue(reader!!.closeAndJoin() is Outcome.Failed);assertEquals(1,attempts)
   assertEquals(ObservedReadState.CLOSE_FAILED,f.io.inspectOwnedIo().ok().entries.single().phase)
   assertTrue(f.gate.closeAndJoin() is Outcome.Failed)
  }
 }
 @Test fun nativeUserExclusiveCreateAndWriteRetainActualFdAndRefuseProtectedParent()=runBlocking{fixture{f->
  val parent=PrivateIoResource(f.gate);f.gate.reserve(parent);nativeResult(NativePrivateIo.userMetadata0(parent.token,privatePathBytes(f.public.toString())))
  val created=PrivateIoResource(f.gate);f.gate.reserve(created)
  nativeResult(NativePrivateIo.userCreateFile0(created.token,parent.token,privateComponentBytes("stage")))
  assertEquals(3,NativePrivateIo.userWrite0(created.token,byteArrayOf(1,2,3),0));nativeResult(NativePrivateIo.force0(created.token))
  val held=created.stat(false);assertEquals(3L,held.size);created.closeNow().ok();assertArrayEquals(byteArrayOf(1,2,3),Files.readAllBytes(f.public.resolve("stage")))
  val duplicate=PrivateIoResource(f.gate);f.gate.reserve(duplicate)
  assertEquals(17,NativePrivateIo.userCreateFile0(duplicate.token,parent.token,privateComponentBytes("stage")))
  val count=LongArray(3);nativeResult(NativePrivateIo.userFacts0(duplicate.token,count));assertEquals(0L,count[1]);duplicate.closeNow().ok()
  val forbidden=PrivateIoResource(f.gate);f.gate.reserve(forbidden)
  assertEquals(13,NativePrivateIo.userCreateFile0(forbidden.token,f.member.resource.token,privateComponentBytes("never")))
  nativeResult(NativePrivateIo.userFacts0(forbidden.token,count));assertEquals(0L,count[1]);forbidden.closeNow().ok();assertFalse(Files.exists(f.root.resolve("private/never")))
  assertEquals(-13,NativePrivateIo.userWrite0(f.owner.resource.token,byteArrayOf(9),0));assertEquals(0L,Files.size(f.root.resolve("private/owner.lock")))
  parent.closeNow().ok()
 }}
}
