package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import javax.crypto.SecretKey

/** Actual production RuntimeAssembly Native factory branch/private stores/Engine.
 * Missing-owner response only proves constructor selection, NOT input authority;
 * actual Gate/Editor production and settlement are covered separately. */
class NativeEditorReservationAssemblyTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("${failure.code}:${failure.message}")}
 private val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
 @Test fun actualResidentLeaseSelectsNamedEditorAcrossGenerationAndDefaultLegacyRemainsUnsupported()=runBlocking<Unit>{
  val root=Files.createTempDirectory("native-editor-factory-");val source=NativeArchiveSourceBackend()
  val infra=ApplicationInfrastructure({root.resolve("runtime")},keys,privateIoRoot={root})
  val owner=ApplicationRuntimeOwner(RuntimeAssembly({root.resolve("runtime")},{listOf(source)},{error("No legacy journal fallback")},keys,
   infrastructure=infra,privateJournal=OwnedFileJobJournal::open,privateWorkspace=GateWorkspaceStore::open,residentManagedJobs=true))
  try{
   val first=owner.open().ok();val journal=owner.inspectJobJournalOpening()!!.id
   assertEquals(FailureCode.NOT_FOUND,(first.withServices{editor.settleUnstartedInputPreparation("unregistered-fixture-owner")} as Outcome.Failed).failure.code)
   owner.shutdown().ok();val next=owner.open().ok();assertEquals(journal,owner.inspectJobJournalOpening()!!.id)
   assertEquals(FailureCode.NOT_FOUND,(next.withServices{editor.settleUnstartedInputPreparation("unregistered-fixture-owner")} as Outcome.Failed).failure.code)
   owner.shutdown().ok();infra.closeAndJoin().ok()
  }finally{owner.shutdown();infra.closeAndJoin().ok();source.cleanup();root.toFile().deleteRecursively()}
  val legacyRoot=Files.createTempDirectory("legacy-editor-factory-")
  val legacy=ApplicationRuntimeOwner(RuntimeAssembly({legacyRoot.resolve("runtime")},{listOf(DiskBackend())},{FileJobJournal(it.resolve("jobs"))},keys))
  try{
   val runtime=legacy.open().ok()
   assertEquals(FailureCode.UNSUPPORTED,(runtime.withServices{editor.settleUnstartedInputPreparation("unregistered-fixture-owner")} as Outcome.Failed).failure.code)
   legacy.shutdown().ok()
  }finally{legacy.shutdown().ok();legacyRoot.toFile().deleteRecursively()}
 }
}
