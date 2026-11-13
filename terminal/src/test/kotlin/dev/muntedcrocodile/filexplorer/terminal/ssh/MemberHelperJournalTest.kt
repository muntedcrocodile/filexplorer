package dev.muntedcrocodile.filexplorer.terminal.ssh

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Actual native controls and original legacy writer. No SSH/helper source or Android. */
class MemberHelperJournalTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
 private fun root()=Files.createTempDirectory("member-helper-journal-").also{Files.setPosixFilePermissions(it,PosixFilePermissions.fromString("rwx------"))}
 private fun admission()=HelperJournalRecord.Open(HelperIdentity(UUID.randomUUID().toString(),UUID.randomUUID().toString()),"filexplorer-account-v1:fixture:1","01".repeat(16),1,HelperStartStage.ADMITTED)
 private fun blocked(path:java.nio.file.Path):Boolean {
  val script="import fcntl,sys\nf=open(sys.argv[1],'r+b')\ntry:\n fcntl.lockf(f,fcntl.LOCK_EX|fcntl.LOCK_NB)\nexcept BlockingIOError:\n sys.exit(23)\nsys.exit(0)\n"
  val child=ProcessBuilder("/usr/bin/python3","-c",script,path.resolve("terminal-ssh-owner.lock").toString()).start()
  try{check(child.waitFor(3,TimeUnit.SECONDS));return child.exitValue()==23}
  finally{if(child.isAlive){child.destroyForcibly();check(child.waitFor(3,TimeUnit.SECONDS))};check(!child.isAlive)}
 }
 @Test fun oldPosixOwnerPreventsAnyNativeControlAllocationAndNativePreventsLegacyOpen()=runBlocking<Unit>{
  val root=root();val modes=HelperJournalModeClaims()
  val legacyOwner=HelperJournalOpeningOwner.fixture(modeClaims=modes)
  val old=(legacyOwner.open(root) as HelperJournalOpenResult.Ready).journal
  val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){}
  val refused=HelperMemberJournalOpening(modes)
  try{
   assertTrue(blocked(root))
   try{MemberHelperJournal.openOwned(member,refused){};fail("Original POSIX owner") }catch(_:java.io.IOException){}
   assertEquals(0,refused.snapshot().retainedResources);assertFalse(refused.snapshot().ownerRetained);assertTrue(blocked(root))
   assertEquals(HelperShutdownDisposition.ReleasedLocalReferences,refused.closeAndJoin())
   old.closeFixtureLock()
   val opening=HelperMemberJournalOpening(modes)
   val actual=MemberHelperJournal.openOwned(member,opening){}
   var ordinaryOpens=0
   val prevented=HelperJournalOpeningOwner.fixture(channels={p,options,attribute->ordinaryOpens++;if(attribute==null)java.nio.channels.FileChannel.open(p,options)else java.nio.channels.FileChannel.open(p,options,attribute)},modeClaims=modes)
   assertTrue(prevented.open(root) is HelperJournalOpenResult.RefusedNoAllocation);assertEquals(0,ordinaryOpens);assertTrue(blocked(root))
   val record=admission();assertTrue(actual.transact(0,record) is HelperPersistResult.Committed)
   val stale=actual.transact(0,record)
   assertEquals(HelperPersistResult.RefusedNoWrite("Helper local revision changed"),stale)
   assertTrue(actual.allowsNewControl())
   val final=record.copy(stage=HelperStartStage.NO_SEND_REFUSED)
   assertTrue(actual.transact(1,final) is HelperPersistResult.Committed)
   assertArrayEquals(HelperJournalImageCodec.encode(mapOf(final.key to final),2),Files.readAllBytes(root.resolve("terminal-ssh-owner/state-v1.bin")))
   assertEquals(HelperJournalCloseResult.ReleasedLocalLock,actual.closeLocalLock());assertFalse(blocked(root))
   val again=(HelperJournalOpeningOwner.fixture(modeClaims=modes).open(root) as HelperJournalOpenResult.Ready).journal
   try{assertEquals(listOf(final),again.snapshot().records)}finally{again.closeFixtureLock()}
  }finally{old.closeFixtureLock();gate.closeAndJoin().ok();root.toFile().deleteRecursively()}
 }
 @Test fun postMutationAuxiliaryCloseFailureKeepsOriginalPrimaryModeAndKnownMemory()=runBlocking<Unit>{
  val root=root();val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){};val modes=HelperJournalModeClaims()
  var fault=false;var faultAttempts=0
  val opening=HelperMemberJournalOpening(modes){actual->
   val result=actual.close()
   if(fault){fault=false;faultAttempts++;Outcome.Failed(Failure(FailureCode.IO,"Fixture failure after actual close"))}else result
  }
  val actual=MemberHelperJournal.openOwned(member,opening){}
  try{
   fault=true;val record=admission()
   assertEquals(HelperPersistResult.Uncertain(0),actual.transact(0,record))
   assertTrue(actual.snapshot().poisoned);assertTrue(actual.snapshot().records.isEmpty());assertFalse(actual.allowsNewControl())
   assertEquals(listOf(record),HelperJournalImageCodec.decode(Files.readAllBytes(root.resolve("terminal-ssh-owner/state-v1.bin"))).records.values.toList())
   repeat(2){assertEquals(HelperJournalCloseResult.Held,actual.closeLocalLock());assertTrue(blocked(root))}
   assertEquals(1,faultAttempts)
   assertTrue(HelperJournalOpeningOwner.fixture(modeClaims=modes).open(root) is HelperJournalOpenResult.RefusedNoAllocation)
   held+=opening
  }finally{
   // Exact physical fixture teardown only, not a logical HELD -> released upgrade.
   gate.closeAndJoin().ok();root.toFile().deleteRecursively()
  }
 }
 @Test fun capturedConstructorCancellationHasNoEffectsAndMissingAnchorNeverResets()=runBlocking<Unit>{
  val root=root();val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){};val modes=HelperJournalModeClaims()
  val original=CancellationException("Before member helper allocation");val before=HelperMemberJournalOpening(modes)
  try{
   try{MemberHelperJournal.openOwned(member,before){throw original};fail()}catch(actual:CancellationException){assertSame(original,actual)}
   assertFalse(Files.exists(root.resolve("terminal-ssh-owner.lock")))
   assertEquals(HelperShutdownDisposition.ReleasedLocalReferences,before.closeAndJoin())
   Files.createDirectory(root.resolve("terminal-ssh-owner"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
   val opening=HelperMemberJournalOpening(modes)
   try{MemberHelperJournal.openOwned(member,opening){};fail("No missing-anchor reset") }catch(_:IllegalArgumentException){}
   assertTrue(opening.snapshot().ownerRetained);assertTrue(opening.snapshot().hasPrimaryFailure)
   assertEquals(HelperShutdownDisposition.HeldUnknown,opening.closeAndJoin());assertTrue(blocked(root))
   assertFalse(Files.exists(root.resolve("terminal-ssh-owner.anchor")));held+=opening
  }finally{gate.closeAndJoin().ok();root.toFile().deleteRecursively()}
 }
 companion object{private val held=ArrayList<Any>()}
}
