package dev.muntedcrocodile.filexplorer.runtime

import android.content.Context
import android.content.ContextWrapper
import android.system.Os
import android.test.InstrumentationTestCase
import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.JobPolicy
import dev.muntedcrocodile.filexplorer.storage.MutationGuarantee
import kotlinx.coroutines.*
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** COMPILED ONLY. Actual Local/Android FD + SQLite composition, not a host adapter.
 * Exact namespace acceptance deliberately detects the still-retained job stage aliases. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class RuntimeArchiveExtractionDeviceTest : InstrumentationTestCase() {
    private fun <T> Outcome<T>.ok(): T = when(this){is Outcome.Success->value;is Outcome.Failed->error("Archive composition failed: ${failure.code}")}
    private fun location(file:File)=Location.Local(AbsolutePath(file.absolutePath))
    private fun isolated():Pair<Context,File> {
        val base=instrumentation.targetContext
        val root=Files.createTempDirectory(base.noBackupFilesDir.toPath(),"archive-custody-device-").toFile()
        return object:ContextWrapper(base){override fun getApplicationContext():Context=this;override fun getNoBackupFilesDir():File=root} to root
    }
    private val bytes get()=linkedMapOf("dir/.café 雪" to "genuine extracted café 雪".toByteArray(),"dir/sub/%2F.bin" to byteArrayOf(0,1,2,3),"root.bin" to byteArrayOf(8,9))
    private fun archive(root:File):File=File(root,"input.zip").also{file->ZipOutputStream(file.outputStream()).use{zip->
        zip.putNextEntry(ZipEntry("empty/"));zip.closeEntry()
        for((name,data)in bytes){zip.putNextEntry(ZipEntry(name));zip.write(data);zip.closeEntry()}
    }}
    private suspend fun open(runtime:ApplicationRuntime,file:File)=runtime.withServices {
        val observed=files.inspect(location(file)).ok()
        archives.open(observed.location,observed.evidence,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING)
    }
    private suspend fun done(runtime:ApplicationRuntime,id:JobId):JobSnapshot=withTimeout(15_000){
        var snapshot:JobSnapshot
        do{delay(10);snapshot=runtime.withServices{files.jobs().ok().single{it.id==id}}}while(snapshot.state in setOf(JobState.QUEUED,JobState.RUNNING,JobState.CANCELLING))
        snapshot
    }
    private suspend fun namespace(files:FileWorkspace,root:Location):Set<String> {
        val found=linkedSetOf<String>()
        suspend fun visit(location:Location,prefix:String) {
            val children=ArrayList<DirectoryEntry>()
            files.list(location){event->when(event){is ListingEvent.Entries->children.addAll(event.entries);is ListingEvent.Incomplete->error("Incomplete destination namespace");else->Unit}}.ok()
            for(entry in children){val name=if(prefix.isEmpty())entry.rawName else "$prefix/${entry.rawName}";check(found.add(name));if(entry.metadata.type.valueOrNull()==EntryType.DIRECTORY)visit(entry.location,name)}
        }
        visit(root,"");return found
    }
    fun testRealExtractedTreeRecursiveSQLiteCopyFinalReceiptsAndExactPublishedNamespace()=runBlocking {
        val(context,root)=isolated();val owner=ApplicationRuntimeOwner(RuntimeAssembly.android(context))
        var runtime:ApplicationRuntime?=null;var output:String?=null;var completed=false
        try {
            val fixture=File(root,"fixture").apply{mkdir()};val input=archive(fixture);val destination=File(fixture,"chosen").apply{mkdir()}
            val active=owner.open(RuntimeConfiguration(jobs=JobPolicy(MutationGuarantee.CHECKED))).ok();runtime=active
            val session=open(active,input)
            val binding=active.withServices{files.inspect(location(destination)).ok().let{DirectoryBinding(DirectoryIdentity(it.location,it.evidence.objectToken!!))}}
            val chosen=active.withServices{archives.selectForExtraction(session,listOf(Location.Archive(location(input),"")))}
            val handle=active.withServices{archives.extract(session,chosen,"unpacked",consent=ArchiveConsent.EXPLICIT_STAGING)};output=handle
            val report=active.withServices{archives.extractionReport(handle)}
            assertEquals(bytes.values.sumOf{it.size.toLong()},report.regularBytes)
            assertTrue(report.entries.any{it.syntheticDirectory});assertEquals(3,report.entries.count{!it.directory})
            try{(report.entries as MutableList<ExtractedArchiveEntry>).clear();fail("Mutable extraction report")}catch(_:UnsupportedOperationException){}
            val cleanupId=active.withServices{archives.ownedResources().single{it.id==handle}.cleanupId!!}
            assertFalse(destination.resolve("unpacked").exists())
            val id=active.withServices{archives.submitCopy(handle,location(destination),binding).ok()}
            active.withServices{
                assertTrue(archives.ownedResources().single{it.id==handle}.submissionHeld)
                assertTrue(archives.releaseUnsubmitted(handle) is Outcome.Failed)
                assertEquals(FailureCode.AMBIGUOUS_OUTCOME,(archives.retryCleanup(cleanupId) as Outcome.Failed).failure.code)
                assertEquals(MutationGuarantee.CHECKED,submittedPolicy(id).ok().mutationGuarantee)
            }
            val final=done(active,id);assertEquals(JobState.COMPLETED,final.state);assertTrue(final.items.all{it.state==ItemState.COMPLETED});completed=true
            val retained=active.withServices{archives.retained().single{it.id==handle}}
            assertEquals(id,retained.job);assertEquals(binding,retained.request.expectedDestinationDirectory)
            assertEquals(TransferOptions(CopyVerification.SHA256_READ_BACK,true,true),retained.request.options)
            val privateRoot=(retained.request.sources.single().location as Location.Local).navigationPath.value
            val verified=final.items.filter{it.checkpoint?.verification!=null};assertEquals(bytes.size,verified.size)
            active.withServices{
                for(item in verified){
                    val cp=item.checkpoint!!;val receipt=cp.verification!!
                    assertEquals(cp.publishedObject!!.location,receipt.destination.location)
                    assertTrue(cp.stagingObject!!.location!=receipt.destination.location)
                    val member=(item.source as Location.Local).navigationPath.value.removePrefix("$privateRoot/")
                    val expected=bytes.getValue(member)
                    assertEquals(expected.size.toLong(),receipt.readBackBytes)
                    assertEquals(MessageDigest.getInstance("SHA-256").digest(expected).joinToString(""){"%02x".format(it)},receipt.digest.hex)
                    assertEquals(report.entries.single{it.location.memberPath==member}.sha256,receipt.digest.hex)
                    files.openRead(receipt.destination.location,receipt.destination.evidence,0).ok().use{reader->
                        val out=java.io.ByteArrayOutputStream();val b=ByteArray(128);while(true){val n=reader.read(b);if(n<0)break;check(n>0);out.write(b,0,n)};assertTrue(expected.contentEquals(out.toByteArray()))
                    }
                }
                // REQUIRED acceptance: no stage-name filtering or manual destination repair.
                // Current Local jobs retain .filexplorer-*.partial aliases: this assertion is
                // intentionally a prerequisite for final runtime acceptance, not relaxed proof.
                assertEquals(setOf("unpacked","unpacked/empty","unpacked/dir","unpacked/dir/sub","unpacked/dir/.café 雪","unpacked/dir/sub/%2F.bin","unpacked/root.bin"),namespace(files,location(destination)))
                archives.releaseCompleted(handle).ok();output=null
                assertTrue(files.inspect(retained.request.sources.single().location) is Outcome.Failed)
                assertTrue(archives.cleanupAttention().isEmpty());archives.closeSession(session)
            }
            owner.shutdown().ok();val reopened=owner.open().ok();runtime=reopened
            assertEquals(final,reopened.withServices{files.jobs().ok().single{it.id==id}})
        }finally{
            // Release only via the exact actual completed job, even if namespace assertion fails.
            if(completed&&output!=null)runtime?.withServices{archives.releaseCompleted(output!!).ok()}
            owner.shutdown().ok();root.deleteRecursively()
        }
    }
    fun testDiscardedOuterExtractionReturnRemainsDiscoverableWithImmutableReport()=runBlocking {
        val(context,root)=isolated();val owner=ApplicationRuntimeOwner(RuntimeAssembly.android(context))
        try{
            val fixture=File(root,"fixture").apply{mkdir()};val input=archive(fixture);val runtime=owner.open().ok();val session=open(runtime,input)
            val registered=CompletableDeferred<Unit>()
            val caller=launch{runtime.withServices{archives.extractAll(session,"discarded",consent=ArchiveConsent.EXPLICIT_STAGING);registered.complete(Unit);awaitCancellation()}}
            registered.await();caller.cancelAndJoin()
            runtime.withServices{
                val output=archives.ownedResources().single{it.kind==OwnedArchiveKind.OUTPUT};assertFalse(output.submissionHeld);assertNotNull(output.cleanupId)
                val report=archives.extractionReport(output.id);assertEquals(3,report.entries.count{!it.directory})
                assertEquals(bytes.values.sumOf{it.size.toLong()},report.regularBytes)
                archives.releaseUnsubmitted(output.id).ok();assertTrue(archives.cleanupAttention().isEmpty());archives.closeSession(session)
                assertTrue(archives.ownedResources().isEmpty())
            }
            assertFalse(File(root,"runtime-v1/archives").listFiles()!!.any{it.name.startsWith("archive-")})
        }finally{owner.shutdown().ok();root.deleteRecursively()}
    }
    fun testFailedUnsubmittedTreeCloseKeepsExactAppEntryAndCleanupRetryOwner()=runBlocking {
        val(context,root)=isolated();val owner=ApplicationRuntimeOwner(RuntimeAssembly.android(context))
        try{
            val fixture=File(root,"fixture").apply{mkdir()};val input=archive(fixture);val runtime=owner.open().ok();val session=open(runtime,input)
            val output=runtime.withServices{archives.extractAll(session,"blocked",consent=ArchiveConsent.EXPLICIT_STAGING)}
            // Owned private-cache fault injection; no user-destination writes or adapter hooks.
            val tree=File(root,"runtime-v1/archives").listFiles()!!.map{File(it,"blocked")}.single{it.isDirectory}
            val outside=File(fixture,"outside").apply{mkdir()};File(outside,"keep").writeText("untouched")
            val obstruction=File(tree,"unexpected");Os.symlink(outside.path,obstruction.path)
            runtime.withServices{
                try{archives.releaseUnsubmitted(output);fail("Unexpected private link removed")}catch(e:ArchiveException){assertEquals(ArchiveCode.ATTENTION,e.code)}
                val owned=archives.ownedResources().single{it.id==output};val record=archives.cleanupAttention().single()
                assertEquals(owned.cleanupId,record.id);assertEquals(3,archives.extractionReport(output).entries.count{!it.directory})
                try{archives.retryCleanup(record.id);fail("Unreconciled link traversed")}catch(e:ArchiveException){assertEquals(ArchiveCode.ATTENTION,e.code)}
                assertEquals("untouched",File(outside,"keep").readText());Os.remove(obstruction.path)
                archives.retryCleanup(record.id).ok();assertTrue(archives.ownedResources().none{it.id==output});assertTrue(archives.cleanupAttention().isEmpty())
                archives.closeSession(session)
            }
        }finally{owner.shutdown().ok();root.deleteRecursively()}
    }
}
