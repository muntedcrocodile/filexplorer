package dev.muntedcrocodile.filexplorer.archive

import android.content.Context
import android.content.ContextWrapper
import android.test.InstrumentationTestCase
import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.JobPolicy
import dev.muntedcrocodile.filexplorer.runtime.*
import dev.muntedcrocodile.filexplorer.storage.MutationGuarantee
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** COMPILED ONLY: actual production Local FD + Android private-tree + SQLite composition.
 * No host fake extraction or relaxed namespace assertion. Execute only at final device gate. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class ArchiveScreenDeviceTest:InstrumentationTestCase() {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Actual archive composition failed: ${failure.code}")}
    private suspend fun done(model:ArchiveScreenModel,h:ArchiveScreenHandle,result:Outcome<ArchiveActionHandle>):ArchiveActionSnapshot {
        val id=result.ok();return withTimeout(15000){model.states.first{it[h]?.actions?.any{a->a.id==id&&!a.active}==true}.getValue(h).actions.single{it.id==id}}
    }
    private fun location(file:File)=Location.Local(AbsolutePath(file.absolutePath))
    fun testActualNativeModelExtractionRecursiveSQLiteJobFinalShaAndExactNamespace()=runBlocking {
        val base=instrumentation.targetContext;val root=Files.createTempDirectory(base.noBackupFilesDir.toPath(),"native-archives-device-").toFile()
        val context=object:ContextWrapper(base){override fun getApplicationContext():Context=this;override fun getNoBackupFilesDir():File=root}
        val owner=ApplicationRuntimeOwner(RuntimeAssembly.android(context));val model=ArchiveScreenModel(owner)
        val expected=linkedMapOf("dir/.café 雪" to "real Unicode member".toByteArray(),"dir/sub/%2F" to byteArrayOf(0,1,2),"root" to "actual root".toByteArray())
        try {
            val input=File(root,"input.zip");ZipOutputStream(input.outputStream()).use{zip->zip.putNextEntry(ZipEntry("empty/"));zip.closeEntry();expected.forEach{(name,bytes)->zip.putNextEntry(ZipEntry(name));zip.write(bytes);zip.closeEntry()}}
            val destination=File(root,"chosen").apply{mkdir()}
            val runtime=owner.open(RuntimeConfiguration(jobs=JobPolicy(MutationGuarantee.CHECKED))).ok()
            val source=runtime.withServices{files.inspect(location(input)).ok().let{SourceObject(it.location,it.evidence)}}
            val binding=runtime.withServices{files.inspect(location(destination)).ok().let{DirectoryBinding(DirectoryIdentity(it.location,it.evidence.objectToken!!))}}
            val h=model.prepare(source,destination=binding).ok()
            val session=done(model,h,model.open(h,ArchiveOpenOptions(ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING))).session!!
            val selection=done(model,h,model.selectAll(h,session)).selection!!
            // Explicit test choice, not a model/UI default or metadata-preservation claim.
            val options=ExtractionOptions(preservePosixMode=false,preserveModificationTime=false)
            val output=done(model,h,model.extract(h,selection,"unpacked",options,ArchiveConsent.EXPLICIT_STAGING)).output!!
            val report=model.states.value.getValue(h).report!!
            assertEquals(expected.size,report.entries.count{!it.directory});assertTrue(report.entries.any{it.syntheticDirectory});assertEquals(0,report.totalSkipped)
            assertEquals(0,destination.listFiles()!!.size) // Staging never auto-submits.
            val submitted=done(model,h,model.submitCopy(h,output,binding));val id=submitted.job!!
            assertTrue(done(model,h,model.releaseOutput(h,output)).phase!=ArchiveActionPhase.SUCCEEDED)
            var job:JobSnapshot
            withTimeout(15000){do{delay(10);job=runtime.withServices{files.jobs().ok().single{it.id==id}}}while(job.state in setOf(JobState.QUEUED,JobState.RUNNING))}
            job=runtime.withServices{files.jobs().ok().single{it.id==id}};assertEquals(JobState.COMPLETED,job.state);assertTrue(job.items.all{it.state==ItemState.COMPLETED})
            val names=linkedSetOf<String>()
            runtime.withServices{
                suspend fun visit(directory:Location,prefix:String){files.list(directory){event->when(event){is ListingEvent.Entries->for(entry in event.entries){val name=prefix+entry.rawName;check(names.add(name));if(entry.metadata.type.valueOrNull()==EntryType.DIRECTORY)visit(entry.location,"$name/")};is ListingEvent.Incomplete->error("Actual namespace incomplete");is ListingEvent.Totals->Unit}}.ok()}
                visit(location(destination),"")
                val verified=job.items.mapNotNull{it.checkpoint?.verification};assertEquals(expected.size,verified.size)
                for(receipt in verified){val path=(receipt.destination.location as Location.Local).navigationPath.value;val member=path.substringAfter("/unpacked/");val bytes=expected.getValue(member)
                    assertEquals(MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)},receipt.digest.hex)
                    assertEquals(bytes.size.toLong(),receipt.readBackBytes);assertTrue(File(path).readBytes().contentEquals(bytes))
                    assertEquals(report.entries.single{it.location.memberPath==member}.sha256,receipt.digest.hex)
                }
            }
            // Deliberately no stage-alias filtering, manual namespace repairs or ignored extras.
            assertEquals(setOf("unpacked","unpacked/empty","unpacked/dir","unpacked/dir/sub","unpacked/dir/.café 雪","unpacked/dir/sub/%2F","unpacked/root"),names)
            done(model,h,model.refresh(h));val actual=model.states.value.getValue(h);assertEquals(id,actual.admissions.single().job)
            assertEquals(MutationGuarantee.CHECKED,actual.admissions.single().attemptPolicy)
            done(model,h,model.releaseOutput(h,output,true));done(model,h,model.closeSession(h,session));assertTrue(model.states.value.getValue(h).resources.isEmpty());model.close(h).ok()
        }finally{model.states.value.keys.toList().forEach{model.close(it)};owner.shutdown();root.deleteRecursively()}
    }
    /** COMPILED ONLY. Requires parent unexported Activity declaration and idle development app. */
    fun testActivityRecreationKeepsPublicDraftWithoutSecretRestoreOrAcquisitionReplay()=runBlocking {
        val app=instrumentation.targetContext.applicationContext as dev.muntedcrocodile.filexplorer.FileXplorerApplication
        val input=Files.createTempFile(app.cacheDir.toPath(),"archive-native-ui-",".txt").toFile();input.writeText("explicit test source")
        var handle:ArchiveScreenHandle?=null;var activity:dev.muntedcrocodile.filexplorer.ArchiveActivity?=null
        try {
            val runtime=app.runtime.open(app.runtime.state.value.configuration?:RuntimeConfiguration()).ok()
            val before=runtime.withServices{archives.ownedResources()}
            val source=runtime.withServices{files.inspect(location(input)).ok().let{SourceObject(it.location,it.evidence)}}
            val h=app.archiveScreens.prepare(source,listOf(CreationSource("original",source))).ok();handle=h
            activity=instrumentation.startActivitySync(dev.muntedcrocodile.filexplorer.ArchiveActivity.intent(app,h).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) as dev.muntedcrocodile.filexplorer.ArchiveActivity
            fun find(view:android.view.View,tag:String):android.view.View? {
                if(view.tag==tag)return view
                if(view is android.view.ViewGroup)for(i in 0 until view.childCount)find(view.getChildAt(i),tag)?.let{return it}
                return null
            }
            instrumentation.runOnMainSync{
                (find(activity!!.window.decorView,"archive_password") as android.widget.EditText).setText("never restore this")
                (find(activity!!.window.decorView,"archive_output") as android.widget.EditText).setText("retained.zip")
            }
            val monitor=instrumentation.addMonitor(dev.muntedcrocodile.filexplorer.ArchiveActivity::class.java.name,null,false)
            try{instrumentation.runOnMainSync{activity!!.recreate()};activity=instrumentation.waitForMonitorWithTimeout(monitor,5000) as dev.muntedcrocodile.filexplorer.ArchiveActivity?;assertNotNull(activity)}finally{instrumentation.removeMonitor(monitor)}
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync{assertEquals("",(find(activity!!.window.decorView,"archive_password") as android.widget.EditText).text.toString());assertEquals("retained.zip",(find(activity!!.window.decorView,"archive_output") as android.widget.EditText).text.toString())}
            assertTrue(app.archiveScreens.states.value.getValue(h).actions.isEmpty());assertEquals(before,runtime.withServices{archives.ownedResources()})
        }finally{activity?.let{a->instrumentation.runOnMainSync{a.finish()}};handle?.let{app.archiveScreens.close(it)};input.delete()}
    }

}
