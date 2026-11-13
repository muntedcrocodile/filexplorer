package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.file.Files

class JobFailureDiagnosticTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
 @Test fun independentFailureFactsRetainOriginalCodeFramesWithoutMessagesOrRetirementAuthority()=runBlocking { exercise(IOException("private diagnostic message must not escape")) }
 @Test fun nonExceptionJournalFailureAlsoPoisonsAdmissionAndRetainsOriginalDiagnostic()=runBlocking { exercise(AssertionError("private diagnostic message must not escape")) }
 private suspend fun exercise(primary:Throwable) {
  val root=Files.createTempDirectory("job-failure-facts-");val source=Files.writeString(root.resolve("input"),"actual file bytes")
  val actual=FileJobJournal(root.resolve("jobs"));var refuse=false
  val journal=object:JobJournal by actual {
   override fun save(bytes:ByteArray){if(refuse)throw primary;actual.save(bytes)}
  }
  val disk=DiskBackend();val registry=dev.muntedcrocodile.filexplorer.storage.BackendRegistry(listOf(disk))
  val engine=DurableJobEngine.open(registry,journal)
  try{
   val entry=disk.inspect(disk.location(source)).ok()
   disk.beforeRead={_,_->refuse=true}
   engine.submit(OperationRequest.Checksum(listOf(SourceObject(entry.location,entry.evidence)),ChecksumAlgorithm.SHA256)).ok()
   val report=withTimeout(5000){while(true){val report=engine.inspectOwnerCustody().ok();if(report.workerFailure.isNotEmpty())return@withTimeout report;delay(2)};error("unreachable")}
   assertFalse(report.admissionOpen);assertFalse(report.journalCloseConfirmed)
   assertTrue(report.workerFailure.size in 1..8)
   assertTrue(report.workerFailure.any{it.exceptionType==primary.javaClass.name})
   assertTrue(report.workerFailure.any{it.frames.any{frame->frame.contains("JobFailureDiagnosticTest")}})
   assertFalse(report.toString().contains("private diagnostic message"))
   assertTrue(report.workerFailure.all{it.frames.size<=8})
   try{(report.workerFailure as MutableList).clear();fail("Mutable diagnostic facts")}catch(_:UnsupportedOperationException){}
   assertTrue(Files.exists(source));assertTrue(engine.jobs() is Outcome.Failed)
  }finally{engine.shutdown();root.toFile().deleteRecursively()}
 }
}
