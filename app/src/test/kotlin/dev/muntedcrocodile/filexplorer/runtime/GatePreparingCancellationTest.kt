package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.editor.*
import dev.muntedcrocodile.filexplorer.jobs.JobPolicy
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Instant
import javax.crypto.SecretKey
import kotlin.coroutines.EmptyCoroutineContext

/** Actual Core Native SEALED producer and actual original Task; one controlled
 * cooperative publish hook. No network/Android/default selection proof. */
class GatePreparingCancellationTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
 private fun digest(bytes:ByteArray)=Digest(ChecksumAlgorithm.SHA256,MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)})
 @Test fun callerCancellationMustCancelSameCapturedPostSealedPreparingTaskBeforeJoin()=runBlocking<Unit>{
  val root=Files.createTempDirectory("gate-cooperative-post-seal-")
  val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
  val owner=ApplicationInfrastructure({root.resolve("runtime")},keys,privateIoRoot={root});val borrow=owner.borrow{}
  val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();var hookCancelled=false
  val store=GateDraftStore.openOwnedWithReservationHooks(borrow.privateDirectories.getValue("drafts"),GateDraftOpening(),GateReservationHooks{
   entered.complete(Unit)
   try{release.await()}catch(primary:CancellationException){hookCancelled=true;throw primary}
  }){}
  val resident=owner.residentJobs;val lease=resident.borrow(borrow,JobPolicy(),ApplicationJobCustody(),{emptyList()}){}
  val bytes="actual Native SEALED before blocked publish".toByteArray();val opening=store.reserveThrough(lease,bytes.size.toLong(),digest(bytes),EmptyCoroutineContext){}.ok() as GateInputOpening
  val original=CancellationException("test-exact-caller-cancel");var caught:CancellationException?=null
  val caller=launch(Dispatchers.IO){try{store.prepareReservedThrough(lease,opening,bytes)}catch(primary:CancellationException){caught=primary;throw primary}}
  try{
   withTimeout(3000){entered.await()};assertNotNull(opening.originalCap()) // actual Core returned SEALED before the hook
   caller.cancel(original)
   assertNotNull("Same preparing Task must be signalled; abort of already-SEALED Core deliberately noops",withTimeoutOrNull(1500){caller.join();true})
   assertTrue(hookCancelled);assertTrue(caught===original||caught?.cause===original)
   assertTrue(opening.sourceResourcesClosed()) // computed only after actual task+scope joins/wipe
  }finally{
   // Release the SAME blocked hook even on before-fix assertion failure, then join;
   // no timeout/global clear/process exit is treated as actual settlement.
   release.complete(Unit);withContext(NonCancellable){caller.join()}
   val cap=checkNotNull(opening.originalCap());val review=lease.reviewManagedInputDiscard(cap).ok()
   lease.discardManagedInput(review,ManagedInputDiscardChoice(Instant.EPOCH,true)).ok()
   resident.release(lease);owner.release(borrow.generation);resident.quiesceWorkAndJoin().ok();resident.reconcileEffects().ok();resident.closeAndJoin().ok()
   store.close();owner.closeAndJoin().ok();root.toFile().deleteRecursively()
  }
 }
 @Test fun synchronousOriginalRetainerCannotReenterPrepareThroughNakedNonCancellable()=runBlocking<Unit>{
  val f=GateInputFixture();f.open();val bytes=byteArrayOf(1,2,3);var unexpected:PrivateEditorInput?=null;var actual:OwnedEditorInput?=null
  try{
   val opening=f.view.reserveOwnedInput(bytes.size.toLong(),digest(bytes)){original->
    actual=original
    try{unexpected=runBlocking(NonCancellable){f.view.prepareReservedOwnedInput(original,bytes)}}catch(_:java.io.IOException){}
   }.ok()
   assertSame(opening,actual);assertNull("No latch/copy/Task/await or production inside its own synchronous retainer",unexpected)
   var receipt:OwnedEditorInputUnstartedSettlement?=null;f.view.settleUnstartedOwnedInput(opening){receipt=it}.ok();f.view.verifyUnstartedOwnedInputSettlement(opening,receipt!!).ok()
  }finally{
   unexpected?.let{input->val cap=checkNotNull(f.view.managedInput(input));val review=f.lease.reviewManagedInputDiscard(cap).ok();f.lease.discardManagedInput(review,ManagedInputDiscardChoice(Instant.EPOCH,true)).ok()}
   f.close()
  }
 }
}
