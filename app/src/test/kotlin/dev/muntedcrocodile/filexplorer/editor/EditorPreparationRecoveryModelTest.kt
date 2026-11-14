package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.runtime.*
import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.storage.MutationGuarantee
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import javax.crypto.SecretKey

/** Controlled legacy host runtime: document membership/refusal, not Native recovery proof. */
class EditorPreparationRecoveryModelTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
 @Test fun anotherDocumentCannotSelectAnOwnerAndDeliveredStageCannotBecomeLostPreparation()=runBlocking {
  val root=Files.createTempDirectory("editor-recovery-model-");val user=Files.createDirectory(root.resolve("user"));val disk=DiskBackend()
  val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
  val owner=ApplicationRuntimeOwner(RuntimeAssembly({root.resolve("private")},{listOf(disk)},{FileJobJournal(it.resolve("host"))},keys))
  val model=EditorScreenModel(owner)
  try{
   val runtime=owner.open(RuntimeConfiguration(jobs=JobPolicy(MutationGuarantee.CONDITIONAL),editor=EditorLimits(1048576,1048576))).ok()
   suspend fun open(name:String):EditorDocumentHandle {
    val path=Files.writeString(user.resolve(name),"original");val actual=disk.inspect(disk.location(path)).ok()
    return model.prepareOpen(SourceObject(actual.location,actual.evidence),EditorReadConsent(1048577,1048576)).ok()
   }
   val first=open("first");val second=open("second")
   val initial=model.documents.value.getValue(first).window
   model.dispatch(EditorAction.Edit(first,initial.lease,initial.sequence+1,initial.text,"edited",6,initial.start));model.awaitIdle()
   model.dispatch(EditorAction.Save(first,SavePolicy.EXPLICIT_NON_ATOMIC_RISK));model.awaitIdle()
   withTimeout(5000){model.documents.first{it[first]?.save?.state==SaveState.NEEDS_ATTENTION}}
   val original=model.privateInputPreparations(first).ok().single()
   assertTrue(model.privateInputPreparations(second).ok().isEmpty())
   val before=runtime.withServices{files.jobs().ok()}
   assertEquals(FailureCode.CHANGED,(model.recoverPrivateInputPreparation(second,original.id) as Outcome.Failed).failure.code)
   assertEquals(FailureCode.AMBIGUOUS_OUTCOME,(model.recoverPrivateInputPreparation(first,original.id) as Outcome.Failed).failure.code)
   assertEquals(FailureCode.CHANGED,(model.settlePrivateInputPreparation(second,original.id) as Outcome.Failed).failure.code)
   assertEquals(FailureCode.UNSUPPORTED,(model.settlePrivateInputPreparation(first,original.id) as Outcome.Failed).failure.code)
   assertEquals(before,runtime.withServices{files.jobs().ok()})
   assertEquals("original",Files.readString(user.resolve("first")))
  }finally{model.shutdown();owner.shutdown().ok();root.toFile().deleteRecursively()}
 }
}
