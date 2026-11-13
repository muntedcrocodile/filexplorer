package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.UUID

class ArchiveAtomicMetadataTest {
 private fun record():ArchiveAdmission {
  val source=SourceObject(Location.Local(AbsolutePath("/facts/original")),ObjectEvidence("object","revision",Metadata.Reported(1),Metadata.Unknown(UnknownReason.UNSUPPORTED)))
  val target=Location.Local(AbsolutePath("/target"))
  return ArchiveAdmission(UUID.randomUUID().toString(),OperationRequest.Copy(listOf(source),target,TransferOptions(CopyVerification.SHA256_READ_BACK,false,false),DirectoryBinding(DirectoryIdentity(target,"target"))),AdmissionPhase.SUBMITTING)
 }
 @Test fun concurrentActualStoreUpdatesKeepOtherActorRowsAndExactRemovalRejectsStaleCopies()=runBlocking<Unit>{
  val path=Files.createTempDirectory("archive-atomic-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(path){}
  val store=GateArchiveAdmissions.openOwned(member,GateArchiveAdmissionOpening(ArchiveAdmissionModes())){}
  try{
   val rows=List(24){record()}
   coroutineScope{rows.map{row->async(Dispatchers.IO){store.upsert(row)}}.awaitAll()}
   assertEquals(rows.map{it.id}.toSet(),store.records.map{it.id}.toSet())
   val original=store.records.first();val updated=store.upsert(original.copy(phase=AdmissionPhase.UNKNOWN))
   for(stale in listOf(original,updated.copy()))try{store.removeExact(stale);fail()}catch(_:IllegalStateException){}
   assertFalse(store.poisoned);assertEquals(24,store.records.size)
   val receipt=store.removeExact(updated);assertTrue(store.recognizesRemoval(receipt))
   assertEquals(23,store.records.size)
   store.upsert(record());assertTrue(store.recognizesRemoval(receipt))
   assertTrue(store.retireRemoval(receipt) is Outcome.Success);assertFalse(store.recognizesRemoval(receipt))
   assertTrue(store.retireRemoval(receipt) is Outcome.Failed)
   assertEquals(24,ArchiveAdmissions.decode(Files.readAllBytes(path.resolve("admissions.bin"))).size)
   store.commit(emptyList());store.close()
  }finally{store.close();check(gate.closeAndJoin() is Outcome.Success);path.toFile().deleteRecursively()}
 }
 @Test fun foreignActualStoreCannotResolveAnotherStoresRemovalPublication()=runBlocking<Unit>{
  val path=Files.createTempDirectory("archive-foreign-ack-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(path){}
  val stores=List(2){GateArchiveAdmissions.openOwned(member.child("store-$it",true){},GateArchiveAdmissionOpening(ArchiveAdmissionModes())){}}
  try{
   val actual=stores[0].upsert(record());val ack=stores[0].removeExact(actual)
   assertTrue(stores[0].recognizesRemoval(ack));assertFalse(stores[1].recognizesRemoval(ack))
  }finally{stores.forEach{it.close()};check(gate.closeAndJoin() is Outcome.Success);path.toFile().deleteRecursively()}
 }
 @Test fun nonEvictingRemovalSlotsRefuseBeforeNativeEffectAndReuseOnlyAfterExactRetirement()=runBlocking<Unit>{
  val path=Files.createTempDirectory("archive-removal-cap-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(path){}
  val store=GateArchiveAdmissions.openOwned(member,GateArchiveAdmissionOpening(ArchiveAdmissionModes())){}
  try{
   val receipts=List(64){store.removeExact(store.upsert(record()))}
   val next=store.upsert(record());val before=Files.readAllBytes(path.resolve("admissions.bin"))
   try{store.removeExact(next);fail()}catch(_:IllegalStateException){}
   assertFalse(store.poisoned);assertArrayEquals(before,Files.readAllBytes(path.resolve("admissions.bin")))
   assertTrue(receipts.all{store.recognizesRemoval(it)})
   store.retireRemoval(receipts.first()).let{assertTrue(it is Outcome.Success)}
   val replaced=store.removeExact(next);assertTrue(store.recognizesRemoval(replaced))
   // Reintroducing the SAME ID invalidates only its old historical acknowledgement.
   val same=store.upsert(next.copy(phase=AdmissionPhase.UNKNOWN))
   assertFalse(store.recognizesRemoval(replaced));assertTrue(store.retireRemoval(replaced) is Outcome.Failed)
   receipts.drop(1).forEach{assertTrue(store.retireRemoval(it) is Outcome.Success)}
   val newer=store.removeExact(same);assertTrue(store.recognizesRemoval(newer));assertFalse(store.recognizesRemoval(replaced))
   assertTrue(store.retireRemoval(newer) is Outcome.Success)
  }finally{store.close();check(gate.closeAndJoin() is Outcome.Success);path.toFile().deleteRecursively()}
 }

}
