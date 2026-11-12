package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import kotlin.coroutines.CoroutineContext

class OwnedEditorInputTest {
 private class Caller:CoroutineDispatcher(){val pending=LinkedBlockingQueue<Runnable>();override fun dispatch(context:CoroutineContext,block:Runnable){pending.put(block)};fun next()=pending.poll(5,TimeUnit.SECONDS)?:error("Caller dispatch did not arrive")}
 @Test fun frozenCallerBytesAndActualSealedBytesSurviveRealStoreReopen()=runBlocking {
  val root=Files.createTempDirectory("owned-editor-input-")
  val executor=Executors.newSingleThreadExecutor();val io=executor.asCoroutineDispatcher();val release=CountDownLatch(1)
  try{executor.submit{release.await()};val state=root.resolve("drafts");val store=FileDraftStore(state,io);val caller=Caller();val bytes="original immutable bytes".toByteArray();var retained:OwnedEditorInput?=null
   val operation=async(caller){store.stageOwned(bytes){retained=it;bytes.fill(0)}}
   caller.next().run()
   try{store.close();fail("Store released owner while actual preparation was queued")}catch(_:java.io.IOException){}
   release.countDown();while(!operation.isCompleted){caller.next().run()}
   val input=operation.await();assertTrue(bytes.all{it==0.toByte()});assertEquals(EditorInputPhase.SEALED,retained!!.snapshot().phase)
   assertArrayEquals("original immutable bytes".toByteArray(),Files.readAllBytes(Paths.get((input.location as Location.Local).navigationPath.value)));store.validate(input);store.close()
   val reopen=FileDraftStore(state);try{val snapshot=reopen.inputPreparations().single();assertTrue(snapshot.recovered);assertEquals(input,snapshot.input);reopen.validate(input)}finally{reopen.close()}
  }finally{release.countDown();io.close();assertTrue(executor.awaitTermination(5,TimeUnit.SECONDS));root.toFile().deleteRecursively()}
 }
 @Test fun cancelledDeliveryRetainsExactActualInputAndDurableCustodyRecord()=runBlocking {
  val root=Files.createTempDirectory("owned-editor-delivery-")
  val executor=Executors.newSingleThreadExecutor();val io=executor.asCoroutineDispatcher();val release=CountDownLatch(1)
  try{executor.submit{release.await()};val state=root.resolve("drafts");val store=FileDraftStore(state,io);val caller=Caller();var retained:OwnedEditorInput?=null
   val operation=async(caller){store.stageOwned("retained bytes".toByteArray()){retained=it}}
   caller.next().run();release.countDown() // first caller dispatch has RETURNED before real private IO can finish
   val delivery=caller.next() // actual IO finished, caller return is held
   val input=retained!!.snapshot().input!!;assertTrue(Files.exists(Paths.get((input.location as Location.Local).navigationPath.value)))
   operation.cancel();delivery.run();while(!operation.isCompleted){caller.next().run()}
   try{operation.await();fail("Cancelled stage delivered")}catch(_:CancellationException){}
   assertNotNull(store.inputPreparations().single().input);store.close()
   val reopen=FileDraftStore(state);try{assertEquals(input,reopen.inputPreparations().single().input);reopen.validate(input)}finally{reopen.close()}
  }finally{release.countDown();io.close();assertTrue(executor.awaitTermination(5,TimeUnit.SECONDS));root.toFile().deleteRecursively()}
 }
 @Test fun corruptCustodyNeverResetsOrDeletesPrivateInputsAndLockIsNotLeaked()=runBlocking {
  val root=Files.createTempDirectory("owned-editor-corruption-")
  try{val state=root.resolve("drafts");val store=FileDraftStore(state);val input=store.stageOwned("original".toByteArray()){};store.close()
   val manifest=state.resolve("input-custody-${input.id}.bin");val exact=Files.readAllBytes(manifest);Files.write(manifest,exact.copyOf().also{it[it.lastIndex]=(it.last().toInt() xor 1).toByte()})
   try{FileDraftStore(state);fail("Corrupt custody accepted")}catch(_:IllegalArgumentException){}
   assertArrayEquals("original".toByteArray(),Files.readAllBytes(Paths.get((input.location as Location.Local).navigationPath.value)))
   Files.write(manifest,exact);val recovered=FileDraftStore(state);try{recovered.validate(input)}finally{recovered.close()}
  }finally{root.toFile().deleteRecursively()}
 }
 @Test fun closedStoreRefusesFreshOwnedPreparationBeforeCallbackOrFileEffect()=runBlocking {
  val root=Files.createTempDirectory("owned-editor-closed-")
  try{val state=root.resolve("drafts");val store=FileDraftStore(state);store.close();var callback=false
   try{store.stageOwned("bytes".toByteArray()){callback=true};fail("Closed store prepared input")}catch(_:EditorFailure){}
   assertFalse(callback);assertFalse(Files.list(state).use{it.anyMatch{p->p.fileName.toString().startsWith("input-")}})
  }finally{root.toFile().deleteRecursively()}
 }

 @Test fun recoveredIncompleteIntentIsRetainedWithoutAdoptionAndHasNoLiveWorkerToJoin()=runBlocking {
  val root=Files.createTempDirectory("owned-editor-incomplete-")
  try{val state=root.resolve("drafts");val first=FileDraftStore(state);val input=first.stageOwned("retained bytes".toByteArray()){};first.close()
   // Restore the exact shape of the durable PREPARING intent that precedes CREATE/sealing.
   // This simulates process death before final acknowledgement, not a live FD/worker proof.
   val body=java.io.ByteArrayOutputStream().also{out->java.io.DataOutputStream(out).use{it.writeInt(1);it.writeUTF(input.id);it.writeLong(input.bytes);it.writeUTF(input.digest.hex);it.writeUTF("PREPARING");it.writeBoolean(false)}}.toByteArray()
   Files.write(state.resolve("input-custody-${input.id}.bin"),java.security.MessageDigest.getInstance("SHA-256").digest(body)+body)
   val recovered=FileDraftStore(state);val pending=recovered.inputPreparations().single();assertTrue(pending.recovered);assertEquals(EditorInputPhase.PREPARING,pending.phase);assertNull(pending.input);assertNotNull(pending.failure)
   try{recovered.validate(input);fail("Unconfirmed sealing was adopted")}catch(_:IllegalArgumentException){}
   recovered.close();assertTrue(Files.exists(Paths.get((input.location as Location.Local).navigationPath.value)))
  }finally{root.toFile().deleteRecursively()}
 }

}
