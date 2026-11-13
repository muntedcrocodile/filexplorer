package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.terminal.ssh.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import javax.crypto.SecretKey

/** Actual private root/member/provider. No SSH, deployment, mapping or Android. */
class ApplicationHelperInfrastructureTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
 @Test fun sameActualHelperMemberAndOpeningSurviveFileGenerationWithoutPathFactory()=runBlocking<Unit>{
  val root=Files.createTempDirectory("app-helper-infrastructure-")
  val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
  val owner=ApplicationInfrastructure({root.resolve("runtime")},keys,privateIoRoot={root})
  var borrow=owner.borrow{};var released=false
  try{
   val helpers=owner.helpers(borrow.generation);val opening=owner.helperOpeningSnapshot()!!
   assertEquals("CAPTURED",opening.phase);assertFalse(Files.exists(root.resolve("terminal-ssh-owner.lock")))
   assertTrue(helpers.inspectRecovery() is TerminalRecoveryState.Ready)
   val original=owner.helperOpeningSnapshot()!!.identity;assertEquals("OPEN",owner.helperOpeningSnapshot()!!.phase)
   owner.release(borrow.generation);released=true
   assertEquals("OPEN",owner.helperOpeningSnapshot()!!.phase)
   try{owner.helpers(borrow.generation);fail("Retired generation cannot resolve original helper provider") }catch(_:IllegalStateException){}
   borrow=owner.borrow{};released=false
   assertSame(helpers,owner.helpers(borrow.generation));assertEquals(original,owner.helperOpeningSnapshot()!!.identity)
   assertTrue(helpers.inspectRecovery() is TerminalRecoveryState.Ready)
   owner.release(borrow.generation);released=true;owner.closeAndJoin().ok()
   assertEquals("CLOSED",owner.helperOpeningSnapshot()!!.phase)
   assertTrue(owner.helperOpeningSnapshot()!!.published)
  }finally{
   if(!released)owner.release(borrow.generation)
   if(owner.closeAndJoin() is Outcome.Success)root.toFile().deleteRecursively()else held+=owner
  }
 }

 @Test fun helperOwnedContextCannotRetireApplicationEvenThroughBlockingNonCancellable()=runBlocking<Unit>{
  val root=Files.createTempDirectory("app-helper-retirement-")
  val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
  val owner=ApplicationInfrastructure({root.resolve("runtime")},keys,privateIoRoot={root})
  val actual=owner.borrow{};owner.release(actual.generation)
  try{
   withContext(ApplicationHelperOperation()){
    assertEquals(FailureCode.CONFLICT,(owner.closeAndJoin() as Outcome.Failed).failure.code)
    runBlocking(NonCancellable){assertEquals(FailureCode.CONFLICT,(owner.closeAndJoin() as Outcome.Failed).failure.code)}
   }
   assertEquals("OPEN",owner.snapshot().phase);owner.closeAndJoin().ok()
  }finally{if(owner.closeAndJoin() is Outcome.Success)root.toFile().deleteRecursively()else held+=owner}
 }
 companion object{private val held=ArrayList<Any>()}
}
