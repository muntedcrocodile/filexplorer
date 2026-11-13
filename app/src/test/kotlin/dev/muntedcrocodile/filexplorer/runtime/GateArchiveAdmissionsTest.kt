package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.IdentityHashMap

class GateArchiveAdmissionsTest {
 private fun record():ArchiveAdmission {
  val source=Location.Local(AbsolutePath("/original/é.zip"));val target=Location.Local(AbsolutePath("/target"))
  return ArchiveAdmission(java.util.UUID.randomUUID().toString(),OperationRequest.Copy(
   listOf(SourceObject(source,ObjectEvidence("original","revision",Metadata.Reported(4),Metadata.Unknown(UnknownReason.UNSUPPORTED)))),
   target,TransferOptions(CopyVerification.SHA256_READ_BACK,false,false),DirectoryBinding(DirectoryIdentity(target,"target"))),AdmissionPhase.SUBMITTING)
 }
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
 @Test fun exactCodecAndActualModeMembershipAcrossConfirmedOwners()=runBlocking<Unit>{
  val root=Files.createTempDirectory("gate-archive-format-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){}
  val modes=ArchiveAdmissionModes();var opening:GateArchiveAdmissionOpening?=null
  try{
   val legacy=ArchiveAdmissions(root,modes=modes);val record=record();legacy.commit(listOf(record))
   val bytes=Files.readAllBytes(root.resolve("admissions.bin"))
   try{GateArchiveAdmissions.openOwned(member,GateArchiveAdmissionOpening(modes)){opening=it};fail()}catch(_:IllegalStateException){}
   assertFalse(opening!!.snapshot().ownerRetained)
   legacy.close()
   // Old host FileChannel fixture follows umask. Production refuses overbroad files.
   for(name in listOf("admissions.owner","admissions.bin"))Files.setPosixFilePermissions(root.resolve(name),java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
   val store=GateArchiveAdmissions.openOwned(member,GateArchiveAdmissionOpening(modes)){opening=it}
   gate.validateStoreBinding(store.binding,store);assertEquals(listOf(record),store.records);assertTrue(store.blocked)
   assertArrayEquals(bytes,Files.readAllBytes(root.resolve("admissions.bin")))
   try{ArchiveAdmissions(root,modes=modes);fail()}catch(_:IllegalStateException){}
   store.commit(emptyList());assertArrayEquals(ArchiveAdmissions.encode(emptyList()),Files.readAllBytes(root.resolve("admissions.bin")))
   store.close();assertEquals("CLOSED",opening!!.snapshot().phase)
   val again=GateArchiveAdmissions.openOwned(member,GateArchiveAdmissionOpening(modes)){};try{assertFalse(again.blocked);assertTrue(again.records.isEmpty())}finally{again.close()}
  }finally{gate.closeAndJoin().ok();root.toFile().deleteRecursively()}
 }
 @Test fun actualPostCloseAuxiliaryFailureRetainsOriginalAndCannotNoOpUpgrade()=runBlocking<Unit>{
  val root=Files.createTempDirectory("gate-archive-fault-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){}
  val modes=ArchiveAdmissionModes();var fault=false;val attempts=IdentityHashMap<PrivateIoFileOpening,Int>()
  val opening=GateArchiveAdmissionOpening(modes){actual->
   attempts[actual]=(attempts[actual]?:0)+1;val result=actual.close()
   if(fault){fault=false;Outcome.Failed(Failure(FailureCode.IO,"Owned test fault AFTER actual close"))}else result
  }
  val store=GateArchiveAdmissions.openOwned(member,opening){}
  try{
   fault=true
   try{store.commit(listOf(record()));fail()}catch(_:java.io.IOException){}
   assertTrue(store.poisoned);assertTrue(store.records.isEmpty());assertEquals(1,opening.snapshot().uncertain)
   repeat(2){assertTrue(opening.close() is Outcome.Failed);assertTrue(opening.snapshot().ownerRetained)}
   assertEquals(1,attempts.values.max())
   try{ArchiveAdmissions(root,modes=modes);fail()}catch(_:IllegalStateException){}
  }finally{
   retained+=opening // explicit test-owned raw teardown never retires the uncertain logical store
   gate.closeAndJoin().ok();root.toFile().deleteRecursively()
  }
 }
 @Test fun originalCaptureCancellationAndMissingOrPendingStateNeverReset()=runBlocking<Unit>{
  val root=Files.createTempDirectory("gate-archive-missing-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){}
  val modes=ArchiveAdmissionModes();val original=CancellationException("Capture before any IO")
  try{
   try{GateArchiveAdmissions.openOwned(member,GateArchiveAdmissionOpening(modes)){throw original};fail()}catch(actual:CancellationException){assertSame(original,actual)}
   assertFalse(Files.exists(root.resolve("admissions.owner")))
   val first=GateArchiveAdmissions.openOwned(member,GateArchiveAdmissionOpening(modes)){};first.close()
   Files.delete(root.resolve("admissions.bin")) // test-only corruption, never production recovery
   var held:GateArchiveAdmissionOpening?=null
   try{GateArchiveAdmissions.openOwned(member,GateArchiveAdmissionOpening(modes)){held=it};fail()}catch(_:IllegalStateException){}
   assertFalse(Files.exists(root.resolve("admissions.bin")));assertTrue(held!!.snapshot().ownerRetained)
   held!!.close().ok()
  }finally{gate.closeAndJoin().ok();root.toFile().deleteRecursively()}
 }
 @Test fun adversarialDeclaredSizeCannotBypassIteratorBoundOrMutateCommittedRecord()=runBlocking<Unit>{
  val root=Files.createTempDirectory("gate-archive-bound-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){}
  val store=GateArchiveAdmissions.openOwned(member,GateArchiveAdmissionOpening(ArchiveAdmissionModes())){}
  try{
   val before=Files.readAllBytes(root.resolve("admissions.bin"));var visited=0
   val hostile=object:AbstractList<ArchiveAdmission>(){
    override val size=0
    override fun get(index:Int)=error("No indexed access")
    override fun iterator()=object:Iterator<ArchiveAdmission>{override fun hasNext()=true;override fun next():ArchiveAdmission{visited++;return record()}}
   }
   try{store.commit(hostile);fail()}catch(_:IllegalArgumentException){}
   assertEquals(32,visited);assertArrayEquals(before,Files.readAllBytes(root.resolve("admissions.bin")));assertTrue(store.records.isEmpty())
  }finally{store.close();gate.closeAndJoin().ok();root.toFile().deleteRecursively()}
 }
 companion object{private val retained=mutableListOf<GateArchiveAdmissionOpening>()}
}
