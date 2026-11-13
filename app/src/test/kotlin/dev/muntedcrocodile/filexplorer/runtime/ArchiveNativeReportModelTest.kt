package dev.muntedcrocodile.filexplorer.runtime
import dev.muntedcrocodile.filexplorer.archive.*
import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.SecretKey

class ArchiveNativeReportModelTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("${failure.code}:${failure.message}")}
 private fun zip()=ByteArrayOutputStream().also{out->ZipOutputStream(out).use{zip->zip.putNextEntry(ZipEntry("exact-🐊"));zip.write(byteArrayOf(1,2,3));zip.closeEntry()}}.toByteArray()
 @Test fun actualNativeReportPagesOriginalTargetFactsAndNativeErrorCannotBecomeLegacySuccess()=runBlocking<Unit>{
  val path=Files.createTempDirectory("native-report-model-");val source=NativeArchiveSourceBackend()
  val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
  val infra=ApplicationInfrastructure({path.resolve("runtime")},keys,privateIoRoot={path})
  val owner=ApplicationRuntimeOwner(RuntimeAssembly({path.resolve("runtime")},{listOf(source)},{error("No legacy journal")},keys,
   infrastructure=infra,privateJournal=OwnedFileJobJournal::open,privateWorkspace=GateWorkspaceStore::open,residentManagedJobs=true))
  val model=ArchiveScreenModel(owner);var screen:ArchiveScreenHandle?=null
  try{
   val runtime=owner.open().ok();screen=model.prepare(source.source(zip())).ok();val selected=screen
   suspend fun done(action:Outcome<ArchiveActionHandle>):ArchiveActionSnapshot{val id=action.ok();return withTimeout(10000){model.states.first{it[selected]?.actions?.any{a->a.id==id&&!a.active}==true}.getValue(selected).actions.single{it.id==id}}}
   val session=done(model.open(selected,ArchiveOpenOptions(ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING))).also{assertEquals(it.toString(),ArchiveActionPhase.SUCCEEDED,it.phase)}.session!!
   val selection=done(model.selectAll(selected,session)).selection!!
   val action=done(model.extract(selected,selection,"report-家",ExtractionOptions(preservePosixMode=false,preserveModificationTime=false),ArchiveConsent.EXPLICIT_STAGING))
   assertEquals(action.toString(),ArchiveActionPhase.SUCCEEDED,action.phase)
   val page=model.states.value.getValue(selected).nativeReport!!;assertNull(model.states.value.getValue(selected).report)
   assertEquals(action.output,page.output);assertEquals("report-家",page.rootName);assertEquals(2,page.totalEntries);assertEquals(3L,page.regularBytes)
   assertFalse(page.options.preservePosixMode);assertTrue(page.sourceOrigins.single() is ArchiveSourceOrigin.Strict)
   assertEquals("exact-🐊",page.entries.single{it.archiveLocation!=null}.archiveLocation!!.memberPath)
   assertTrue(page.entries.single{it.archiveLocation==null}.syntheticDirectory)
   runtime.withServices{val review=archives.reviewTreeDisposition(action.output!!).ok();archives.discardTree(action.output!!,review,ManagedTreeDiscardChoice(true,Instant.now())).ok()}
   val missing=done(model.report(selected,action.output!!))
   assertEquals(ArchiveActionPhase.FAILED,missing.phase);assertEquals(FailureCode.NOT_FOUND,missing.failure!!.code) // Never legacy fallback.
   assertNull(model.states.value.getValue(selected).report)
   done(model.closeSession(selected,session));model.close(selected).ok();screen=null
   owner.shutdown().ok();infra.closeAndJoin().ok()
  }finally{
   screen?.let{model.close(it)};owner.shutdown()
   if(infra.closeAndJoin() is Outcome.Success){source.cleanup();path.toFile().deleteRecursively()}else held.addAll(listOf(infra,source,owner,model))
  }
 }
 @Test fun explicitLegacyUnsupportedSelectsLegacyMissingOutputFailure()=runBlocking<Unit>{
  val path=Files.createTempDirectory("legacy-report-model-");val disk=DiskBackend()
  val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No crypto");override fun existing(id:String):SecretKey=error("No crypto")}
  val owner=ApplicationRuntimeOwner(RuntimeAssembly({path.resolve("private")},{listOf(disk)},{FileJobJournal(it.resolve("jobs"))},keys))
  val model=ArchiveScreenModel(owner);var screen:ArchiveScreenHandle?=null
  try{
   val source=path.resolve("source.zip");Files.write(source,zip());val entry=disk.inspect(disk.location(source)).ok()
   screen=model.prepare(SourceObject(entry.location,entry.evidence)).ok();val selected=screen
   suspend fun done(action:Outcome<ArchiveActionHandle>):ArchiveActionSnapshot{val id=action.ok();return withTimeout(10000){model.states.first{it[selected]?.actions?.any{a->a.id==id&&!a.active}==true}.getValue(selected).actions.single{it.id==id}}}
   val session=done(model.open(selected,ArchiveOpenOptions(ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING))).session!!
   val absent=done(model.report(selected,java.util.UUID.randomUUID().toString()))
   // Legacy Native-report Unsupported selects the historical lookup, whose actual
   // missing output is RuntimeUnavailable/DISCONNECTED, not a fake empty report.
   assertEquals(ArchiveActionPhase.FAILED,absent.phase);assertEquals(FailureCode.DISCONNECTED,absent.failure!!.code)
   assertNull(model.states.value.getValue(selected).report);assertNull(model.states.value.getValue(selected).nativeReport)
   done(model.closeSession(selected,session));model.close(selected).ok();screen=null
   owner.shutdown().ok()
  }finally{screen?.let{model.close(it)};if(owner.shutdown() is Outcome.Success)path.toFile().deleteRecursively()else held.addAll(listOf(owner,model))}
 }
 companion object{private val held=mutableListOf<Any>()}
}
