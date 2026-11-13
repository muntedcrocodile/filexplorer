package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import javax.crypto.SecretKey

/** Real gate/context/store/native-session memberships. This does not execute managed
 * jobs, create a mapped terminal or establish the final Application graph. */
class ApplicationPrivateLocalTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
 private inner class Fixture {
  val root=Files.createTempDirectory("application-private-local-")
  val keys=object:CredentialKeys {override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
  val owner=ApplicationInfrastructure({root.resolve("runtime")},keys,privateIoRoot={root})
  suspend fun close(){owner.closeAndJoin().ok();root.toFile().deleteRecursively()}
 }
 @Test fun pureDeniedBeforeReadyAndForgedOrRetiredBootstrapCannotBind()=runBlocking<Unit>{
  val f=Fixture();val borrow=f.owner.borrow{};val port=f.owner.localPort(borrow.generation)
  try{
   assertFalse(port.supportsPrivateOwnedStrictRead());assertFalse(port.supportsOwnedStrictRead())
   assertTrue(port.inspect(Location.Local(AbsolutePath("/"))) is Outcome.Failed)
   val proof=f.owner.reservePrivateBootstrap(borrow.generation)
   try{f.owner.reservePrivateBootstrap(borrow.generation);fail("Second registered bootstrap") }catch(_:IllegalStateException){}
   f.owner.release(borrow.generation)
   try{f.owner.localPort(borrow.generation);fail("Retired membership") }catch(_:IllegalStateException){}
   assertFalse(port.supportsPrivateOwnedStrictRead());assertNotNull(proof)
  }finally{f.close()}
 }
 @Test fun actualSameSessionBindsOnceAndOriginalPortSurvivesGenerationWithoutRefresh()=runBlocking<Unit>{
  val f=Fixture();val borrow=f.owner.borrow{};var released=false
  val port=f.owner.localPort(borrow.generation);val proof=f.owner.reservePrivateBootstrap(borrow.generation)
  val member=borrow.privateDirectories.getValue("jobs");val journal=OwnedFileJobJournal.open(member){}
  try{
   val context=f.owner.issuedContext(borrow.generation);val catalog=Any();var retained:ManagedContentCatalogSession?=null
   val actual=ManagedContentCatalogSession.open(member,journal.binding,journal,catalog,context){session->
    retained=session;port.retainSession(session,proof);assertFalse(port.supportsPrivateOwnedStrictRead())
   }
   assertSame(retained,actual)
   val foreignMember=member.child("foreign-catalog",true){}
   val foreignJournal=OwnedFileJobJournal.open(foreignMember){}
   try{
    var foreign:ManagedContentCatalogSession?=null
    ManagedContentCatalogSession.open(foreignMember,foreignJournal.binding,foreignJournal,Any(),context){foreign=it}
    try{port.sessionReady(checkNotNull(foreign),proof);fail("Different actual session, same context") }catch(_:IllegalStateException){}
   }finally{foreignJournal.close()}
   val forged=ApplicationPrivateLocal.Bootstrap.reserve(borrow.generation)
   try{port.sessionReady(actual,forged);fail("Lookalike bootstrap") }catch(_:IllegalStateException){}
   port.sessionReady(actual,proof);assertTrue(port.supportsPrivateOwnedStrictRead());assertFalse(port.supportsOwnedStrictRead())
   try{port.sessionReady(actual,proof);fail("No second bind/router refresh") }catch(_:IllegalStateException){}
   assertTrue(port.openRead(Location.Local(AbsolutePath("/")),null,0) is Outcome.Failed)
   f.owner.release(borrow.generation);released=true
   val next=f.owner.borrow{}
   try{assertSame(port,f.owner.localPort(next.generation));assertTrue(port.supportsPrivateOwnedStrictRead())}
   finally{f.owner.release(next.generation)}
  }finally{
   journal.close();if(!released)f.owner.release(borrow.generation);f.close()
  }
 }
}
