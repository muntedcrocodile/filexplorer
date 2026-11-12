package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/** Real private directories/cursors/channels, with close faults injected BEFORE the actual
 * close. This is ownership/error-path evidence, not an actual kernel close-error/device proof. */
class DraftStoreOpeningTest {
 private open class FaultIo:DraftOpeningIo {
  val owners=mutableListOf<FileChannel>();val resources=mutableListOf<AutoCloseable>()
  var failCursor=false;var failManifest=false;var cancelIteration:CancellationException?=null
  var cursorCloseCalls=0;var manifestCloseCalls=0;var manifest:FileChannel?=null
  var capturedBeforeIo=false
  override fun owner(path:Path):FileChannel {check(capturedBeforeIo);return super.owner(path).also{owners+=it}}
  override fun file(path:Path,options:Array<out OpenOption>):FileChannel=super.file(path,options).also{file->
   resources+=file;if(path.fileName.toString().startsWith("input-custody-"))manifest=file
  }
  override fun directory(root:Path,glob:String):DirectoryStream<Path> {
   val actual=super.directory(root,glob);resources+=actual
   return object:DirectoryStream<Path>{
    override fun iterator():MutableIterator<Path>{val iterator=actual.iterator();return object:MutableIterator<Path>{
     override fun hasNext():Boolean{cancelIteration?.let{throw it};return iterator.hasNext()}
     override fun next()=iterator.next();override fun remove()=iterator.remove()
    }}
    override fun close(){cursorCloseCalls++;if(failCursor)throw IOException("Controlled cursor close fault");actual.close()}
   }
  }
  override fun closeQuery(resource:AutoCloseable){
   if(resource===manifest){manifestCloseCalls++;if(failManifest)throw IOException("Controlled manifest close fault")}
   resource.close()
  }
  fun finishTestOnly(){resources.asReversed().forEach{runCatching{it.close()}};owners.asReversed().forEach{runCatching{it.close()}}}
 }
 private class Caller:CoroutineDispatcher(){val queue=LinkedBlockingQueue<Runnable>();override fun dispatch(context:CoroutineContext,block:Runnable){queue.put(block)};fun next()=queue.poll(5,TimeUnit.SECONDS)?:error("Caller dispatch did not arrive")}
 private fun exclusionBlocked(state:Path):Boolean {
  val code="import fcntl,sys\nf=open(sys.argv[1], 'r+b')\ntry:\n fcntl.lockf(f, fcntl.LOCK_EX|fcntl.LOCK_NB)\nexcept BlockingIOError:\n sys.exit(23)\nsys.exit(0)\n"
  val process=ProcessBuilder("/usr/bin/python3","-c",code,state.resolve("owner.lock").toString()).start()
  try{check(process.waitFor(5,TimeUnit.SECONDS));return process.exitValue()==23}finally{if(process.isAlive){process.destroyForcibly();check(process.waitFor(5,TimeUnit.SECONDS))}}
 }
 private fun primaryContains(error:Throwable,expected:Throwable):Boolean {var next:Throwable?=error;repeat(16){if(next===expected)return true;next=next?.cause};return false}
 @Test fun actualOpeningCallbackPrecedesEveryRootResourceAndNormalFactoryCloses()=runBlocking {
  val root=Files.createTempDirectory("draft-opening-normal-");val state=root.resolve("drafts");val io=FaultIo();var opening:DraftStoreOpening?=null
  try{val store=FileDraftStore.openOwned(state,Dispatchers.IO,io){opening=it;assertFalse(Files.exists(state));assertEquals(EditorStoreExclusion.NOT_ACQUIRED,it.snapshot().exclusion);io.capturedBeforeIo=true}
   assertEquals(EditorOpeningState.OPEN,opening!!.snapshot().state);assertTrue(opening!!.snapshot().ready);assertEquals(0,opening!!.snapshot().retainedQueries)
   assertTrue(exclusionBlocked(state));store.close();assertEquals(EditorOpeningState.CLOSED,opening!!.snapshot().state);assertFalse(exclusionBlocked(state));assertTrue(opening!!.closeAndJoin() is Outcome.Success)
  }finally{io.finishTestOnly();root.toFile().deleteRecursively()}
 }
 @Test fun failedActualCursorCloseRetainsOpeningAndExclusionWithoutRetryOrNoOpUpgrade()=runBlocking {
  val root=Files.createTempDirectory("draft-opening-cursor-");val state=root.resolve("drafts");val io=FaultIo().apply{failCursor=true};var opening:DraftStoreOpening?=null
  try{val error=try{FileDraftStore.openOwned(state,Dispatchers.IO,io){opening=it;io.capturedBeforeIo=true};error("Fault not raised")}catch(error:IOException){error}
   assertSame(opening,retainedDraftStoreOpening(error));val facts=opening!!.snapshot();assertEquals(EditorOpeningState.CLOSE_FAILED,facts.state);assertEquals(1,facts.uncertainQueries);assertEquals(EditorStoreExclusion.HELD,facts.exclusion);assertTrue(exclusionBlocked(state))
   io.failCursor=false;repeat(2){assertTrue(opening!!.closeAndJoin() is Outcome.Failed)};assertEquals(1,io.cursorCloseCalls);assertEquals(1,opening!!.snapshot().uncertainQueries);assertTrue(exclusionBlocked(state))
  }finally{io.finishTestOnly();root.toFile().deleteRecursively()}
 }
 @Test fun actualManifestCloseFailureKeepsChannelAndOriginalPrivateBytesWithoutAdoption()=runBlocking {
  val root=Files.createTempDirectory("draft-opening-manifest-");val state=root.resolve("drafts");val old=FileDraftStore(state);val input=old.stageOwned("private original".toByteArray()){};old.close()
  val io=FaultIo().apply{failManifest=true};var opening:DraftStoreOpening?=null
  try{val error=try{FileDraftStore.openOwned(state,Dispatchers.IO,io){opening=it;io.capturedBeforeIo=true};error("Fault not raised")}catch(error:IOException){error}
   assertSame(opening,retainedDraftStoreOpening(error));assertTrue(io.manifest!!.isOpen);assertEquals(1,opening!!.snapshot().uncertainQueries);assertTrue(exclusionBlocked(state))
   assertArrayEquals("private original".toByteArray(),Files.readAllBytes(Paths.get((input.location as Location.Local).navigationPath.value)))
   io.failManifest=false;assertTrue(opening!!.closeAndJoin() is Outcome.Failed);assertEquals(1,io.manifestCloseCalls);assertTrue(io.manifest!!.isOpen)
  }finally{io.finishTestOnly();root.toFile().deleteRecursively()}
 }
 @Test fun originalCancellationSurvivesFailedCursorCleanupAndLegacyFailureHasTypedCustody()=runBlocking {
  val root=Files.createTempDirectory("draft-opening-cancel-");val state=root.resolve("drafts");val primary=CancellationException("Actual query caller cancellation")
  repeat(64){primary.addSuppressed(IOException("Earlier diagnostic"))}
  val io=FaultIo().apply{capturedBeforeIo=true;failCursor=true;cancelIteration=primary};val opening=DraftStoreOpening(state,io)
  try{val actual=try{FileDraftStore(state,Dispatchers.IO,opening);error("Cancellation not raised")}catch(error:CancellationException){error}
   assertTrue(primaryContains(actual,primary));assertSame(opening,retainedDraftStoreOpening(actual));assertEquals(FailureCode.CANCELLED,opening.snapshot().failure!!.code);assertTrue(exclusionBlocked(state));assertTrue(opening.closeAndJoin() is Outcome.Failed);assertEquals(1,io.cursorCloseCalls)
  }finally{io.finishTestOnly();root.toFile().deleteRecursively()}
 }
 @Test fun discardedFactoryResultClosesActualCompletedStoreAndKeepsOpeningInspectable()=runBlocking {
  val root=Files.createTempDirectory("draft-opening-delivery-");val state=root.resolve("drafts");val executor=Executors.newSingleThreadExecutor();val dispatcher=executor.asCoroutineDispatcher();val release=CountDownLatch(1);val io=FaultIo();var opening:DraftStoreOpening?=null
  try{executor.submit{release.await()};val caller=Caller();val result=async(caller){FileDraftStore.openOwned(state,dispatcher,io){opening=it;io.capturedBeforeIo=true}}
   caller.next().run();release.countDown() // IO cannot complete before the first caller dispatch returned
   val delivery=caller.next();assertEquals(EditorOpeningState.OPEN,opening!!.snapshot().state);result.cancel();delivery.run()
   while(!result.isCompleted)caller.next().run()
   try{result.await();fail("Cancelled factory delivered")}catch(_:CancellationException){}
   assertEquals(EditorOpeningState.CLOSED,opening!!.snapshot().state);assertFalse(exclusionBlocked(state));assertTrue(opening!!.closeAndJoin() is Outcome.Success)
  }finally{release.countDown();dispatcher.close();check(executor.awaitTermination(5,TimeUnit.SECONDS));io.finishTestOnly();root.toFile().deleteRecursively()}
 }
 @Test fun stoppingCapturedOpeningBeforeIoDispatchPreventsEveryRootResource()=runBlocking {
  val root=Files.createTempDirectory("draft-opening-pre-dispatch-");val state=root.resolve("drafts");val executor=Executors.newSingleThreadExecutor();val dispatcher=executor.asCoroutineDispatcher();val release=CountDownLatch(1);val io=FaultIo();var opening:DraftStoreOpening?=null
  try{executor.submit{release.await()};val caller=Caller();val result=async(caller){runCatching{FileDraftStore.openOwned(state,dispatcher,io){opening=it;io.capturedBeforeIo=true}}}
   caller.next().run();assertFalse(Files.exists(state));assertTrue(opening!!.closeAndJoin() is Outcome.Success);release.countDown()
   while(!result.isCompleted)caller.next().run()
   assertTrue(result.await().isFailure);assertFalse(Files.exists(state));assertTrue(io.owners.isEmpty());assertTrue(io.resources.isEmpty());assertEquals(EditorOpeningState.CLOSED,opening!!.snapshot().state)
  }finally{release.countDown();dispatcher.close();check(executor.awaitTermination(5,TimeUnit.SECONDS));io.finishTestOnly();root.toFile().deleteRecursively()}
 }

 @Test fun closingAnOwnedStageCancelsOnlyActualOperationScopeAndNotBroaderCaller()=runBlocking {
  val root=Files.createTempDirectory("draft-opening-operation-");val state=root.resolve("drafts");val executor=Executors.newSingleThreadExecutor();val dispatcher=executor.asCoroutineDispatcher();val release=CountDownLatch(1)
  val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default);val io=FaultIo();var opening:DraftStoreOpening?=null
  try{val actualStore=FileDraftStore.openOwned(state,dispatcher,io){opening=it;io.capturedBeforeIo=true};executor.submit{release.await()}
   val closeTask=CompletableDeferred<Deferred<Outcome<Unit>>>()
   val actor=scope.async{
    try{
     actualStore.stageOwned("private bytes".toByteArray()){closeTask.complete(scope.async{opening!!.closeAndJoin()})}
    }catch(_:CancellationException){}
    currentCoroutineContext().isActive
   }
   val closing=closeTask.await();withTimeout(5000){while(opening!!.snapshot().ready)yield()};release.countDown()
   assertTrue(withTimeout(5000){actor.await()});assertTrue(withTimeout(5000){closing.await()} is Outcome.Success);assertEquals(EditorOpeningState.CLOSED,opening!!.snapshot().state)
  }finally{release.countDown();scope.cancel();scope.coroutineContext[Job]!!.join();dispatcher.close();check(executor.awaitTermination(5,TimeUnit.SECONDS));io.finishTestOnly();root.toFile().deleteRecursively()}
 }

 @Test fun snapshotRemainsPureAndResponsiveWhileActualOwnerCloseIsBlocked()=runBlocking {
  val root=Files.createTempDirectory("draft-opening-snapshot-");val state=root.resolve("drafts");val entered=CountDownLatch(1);val release=CountDownLatch(1)
  val io=object:FaultIo(){override fun closeOwner(channel:FileChannel){entered.countDown();release.await();super.closeOwner(channel)}}
  var opening:DraftStoreOpening?=null;var closing:Deferred<Outcome<Unit>>?=null
  try{FileDraftStore.openOwned(state,Dispatchers.IO,io){opening=it;io.capturedBeforeIo=true}
   closing=async(Dispatchers.IO){opening!!.closeAndJoin()};assertTrue(entered.await(5,TimeUnit.SECONDS))
   val query=async(Dispatchers.Default){opening!!.snapshot()}
   val snapshot=withTimeout(1000){query.await()};assertEquals(EditorOpeningState.CLOSING,snapshot.state);assertFalse(snapshot.ready);assertTrue(snapshot.ownerChannelRetained);assertEquals(EditorStoreExclusion.UNKNOWN,snapshot.exclusion);assertTrue(exclusionBlocked(state))
   release.countDown();assertTrue(withTimeout(5000){closing.await()} is Outcome.Success);assertFalse(opening!!.snapshot().ownerChannelRetained)
  }finally{withContext(NonCancellable){release.countDown();closing?.let{withTimeout(5000){it.await()}};io.finishTestOnly();root.toFile().deleteRecursively()}}
 }

}
