package dev.muntedcrocodile.filexplorer.terminal.ssh

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class MemberHelperProviderTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
 @Test fun actualMemberFactoryIsPureUntilRequestedAndRecoveryCannotMintSourceAuthority()=runBlocking<Unit>{
  val root=Files.createTempDirectory("member-helper-provider-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){}
  val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO);var opening:HelperMemberJournalOpening?=null
  val owners=ApplicationHelperOwners.usingMember(member,Dispatchers.Unconfined,scope){actual->opening=actual;assertEquals("CAPTURED",actual.snapshot().phase)}
  try{
   assertNotNull(opening);assertFalse(Files.exists(root.resolve("terminal-ssh-owner.lock")))
   val before=owners.storeCustody().openings.single();assertFalse(before.published);assertEquals(0,before.actualResources)
   val recovery=owners.inspectRecovery();assertTrue(recovery is TerminalRecoveryState.Ready)
   assertTrue((recovery as TerminalRecoveryState.Ready).records.isEmpty())
   assertTrue(owners.storeCustody().openings.single().published)
   assertEquals(HelperShutdownDisposition.ReleasedLocalReferences,owners.shutdownDisposition())
   assertEquals("CLOSED",opening!!.snapshot().phase)
   assertTrue(owners.storeCustody().openings.single().published) // final publication knowledge survives close
   assertTrue(owners.inspectRecovery() is TerminalRecoveryState.Ready) // historical metadata only, no source session
  }finally{scope.cancel();scope.coroutineContext[Job]!!.join();gate.closeAndJoin().ok();root.toFile().deleteRecursively()}
 }
 @Test fun neverRequestedCloseIsKnownNoAllocationAndCannotOpenAfterRelease()=runBlocking<Unit>{
  val root=Files.createTempDirectory("member-helper-unused-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){}
  val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO);var opening:HelperMemberJournalOpening?=null
  val owners=ApplicationHelperOwners.usingMember(member,Dispatchers.Unconfined,scope){opening=it}
  try{
   assertEquals(HelperShutdownDisposition.ReleasedLocalReferences,owners.shutdownDisposition())
   assertEquals("CLOSED",opening!!.snapshot().phase)
   assertTrue(owners.inspectRecovery() is TerminalRecoveryState.Blocked)
   assertFalse(Files.exists(root.resolve("terminal-ssh-owner.lock")))
  }finally{scope.cancel();scope.coroutineContext[Job]!!.join();gate.closeAndJoin().ok();root.toFile().deleteRecursively()}
 }
}
