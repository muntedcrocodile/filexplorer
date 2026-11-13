package dev.muntedcrocodile.filexplorer.terminal

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.io.IOException

/** Actual native private FS/OFD controls. No PTY/session/Android or migration proof. */
class MemberOwnerJournalTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
 private inner class Fixture{
  val path=Files.createTempDirectory("native-terminal-owner-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(path){}
  val modes=TerminalStoreModes()
  fun opening(close:(PrivateIoFileOpening)->Outcome<Unit> = {it.close()},owner:(PrivateIoFileOpening)->Outcome<Unit> = {it.close()})=TerminalMemberStoreOpening(modes,close,owner)
  suspend fun teardown(){gate.closeAndJoin().ok();path.toFile().deleteRecursively()}
 }
 @Test fun actualNativeV1BytesKnownRecordsAndOriginalStoreBindingSurviveReopen()=runBlocking<Unit>{
  val f=Fixture();val opening=f.opening();val journal=MemberOwnerJournal.openOwned(f.member,opening){}
  try{
   f.gate.validateStoreBinding(journal.binding,journal)
   val record=OwnerJournal.Record("s:1","CD_REQUEST","s","/家🙂\npath","ADMITTED")
   journal.put(record);try{journal.retire(record.key,record.copy(key="retired"));fail()}catch(_:IOException){}
   journal.put(record.copy(stage="APPLIED",receipt="actual-native-outcome",consumed=true))
   val final=journal.snapshot().single().copy(key="retired",stage="RETIRED_FINAL");journal.retire(record.key,final)
   assertArrayEquals(OwnerJournalImageCodec.encode(mapOf(final.key to final)),Files.readAllBytes(f.path.resolve("terminal-owner/owner-v1.bin")))
   journal.close();assertEquals("CLOSED",opening.snapshot().phase)
   val again=MemberOwnerJournal.openOwned(f.member,f.opening()){}
   try{assertEquals(listOf(final),again.snapshot())}finally{again.close()}
  }finally{journal.close();f.teardown()}
 }
 @Test fun originalLegacyModeRefusesNativeBeforeControlAllocationAndViceVersa()=runBlocking<Unit>{
  val f=Fixture();val legacy=OwnerJournal(f.path.resolve("other-legacy").toFile(),f.modes)
  try{
   val refused=f.opening()
   try{MemberOwnerJournal.openOwned(f.member,refused){};fail()}catch(_:IllegalStateException){}
   assertEquals(0,refused.snapshot().resources);assertFalse(refused.snapshot().ownerRetained)
   assertFalse(Files.exists(f.path.resolve("terminal-owner.native-lock")))
   legacy.close()
   val actual=MemberOwnerJournal.openOwned(f.member,f.opening()){}
   try{
    try{OwnerJournal(f.path.resolve("never-created").toFile(),f.modes);fail()}catch(_:IOException){}
    assertFalse(Files.exists(f.path.resolve("never-created")))
   }finally{actual.close()}
  }finally{legacy.close();f.teardown()}
 }
 @Test fun postEffectAuxiliaryCloseUncertaintyKeepsOldMemoryActualPrimaryAndMode()=runBlocking<Unit>{
  val f=Fixture();var fault=false;var attempts=0
  val opening=f.opening({actual->val result=actual.close();if(fault){fault=false;attempts++;Outcome.Failed(Failure(FailureCode.IO,"Fixture after native close"))}else result})
  val journal=MemberOwnerJournal.openOwned(f.member,opening){}
  try{
   fault=true
   try{journal.put(OwnerJournal.Record("s:1","SESSION","s","","ADMITTED"));fail()}catch(_:IOException){}
   assertTrue(journal.snapshot().isEmpty());assertTrue(opening.snapshot().ownerRetained);assertEquals(1,opening.snapshot().uncertainResources)
   repeat(2){try{journal.close();fail()}catch(_:IOException){}}
   assertEquals(1,attempts)
   try{OwnerJournal(f.path.resolve("no-fallback").toFile(),f.modes);fail()}catch(_:IOException){}
   assertFalse(Files.exists(f.path.resolve("no-fallback")));held+=opening
  }finally{
   // Explicit fixture physical teardown, never a logical opening/store release ACK.
   f.teardown()
  }
 }
 @Test fun finalPrimaryCloseFailureNeverRetriesOrUpgradesFromLaterNoOp()=runBlocking<Unit>{
  val f=Fixture();var attempts=0
  val opening=f.opening(owner={actual->actual.close();attempts++;Outcome.Failed(Failure(FailureCode.IO,"After actual primary close"))})
  val journal=MemberOwnerJournal.openOwned(f.member,opening){}
  try{
   repeat(2){try{journal.close();fail()}catch(_:IOException){}}
   assertEquals(1,attempts);assertTrue(opening.snapshot().ownerRetained);assertEquals("HELD",opening.snapshot().phase);held+=opening
  }finally{f.teardown()}
 }
 @Test fun originalCallbackCancellationPrecedesAllFsAndUnanchoredOldStateCannotBeAdopted()=runBlocking<Unit>{
  val f=Fixture();val original=CancellationException("Captured before native FS");val untouched=f.opening()
  try{
   try{MemberOwnerJournal.openOwned(f.member,untouched){throw original};fail()}catch(actual:CancellationException){assertSame(original,actual)}
   untouched.closeAndJoin().ok();assertFalse(Files.exists(f.path.resolve("terminal-owner.native-lock")))
   Files.createDirectory(f.path.resolve("terminal-owner"))
   val heldOpening=f.opening()
   try{MemberOwnerJournal.openOwned(f.member,heldOpening){};fail()}catch(_:IllegalStateException){}
   assertTrue(heldOpening.snapshot().ownerRetained);assertFalse(Files.exists(f.path.resolve("terminal-owner.native-anchor")))
   assertTrue(heldOpening.closeAndJoin() is Outcome.Failed);held+=heldOpening
  }finally{f.teardown()}
 }
 companion object{private val held=mutableListOf<Any>()}
}
