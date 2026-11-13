package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.runtime.*
import dev.muntedcrocodile.filexplorer.storage.MutationGuarantee
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.SecretKey

private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Unexpected ${failure.code}")}
class ArchiveScreenTest {
    private class Fixture(val guarantee:MutationGuarantee=MutationGuarantee.CONDITIONAL,val limits:ArchiveLimits=ArchiveLimits()) {
        val root=Files.createTempDirectory("native-archive-model-");val disk=DiskBackend()
        val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No keys");override fun existing(id:String):SecretKey=error("No keys")}
        var admissionFault:(String)->Unit={}
        var expectHeld=false
        val owner=ApplicationRuntimeOwner(RuntimeAssembly({root.resolve("private")},{listOf(disk)},{FileJobJournal(it.resolve("jobs"))},keys,admissionFault={admissionFault(it)}))
        val model=ArchiveScreenModel(owner)
        suspend fun source(path:Path)=disk.inspect(disk.location(path)).ok().let{SourceObject(it.location,it.evidence)}
        suspend fun runtime()=owner.open(RuntimeConfiguration(jobs=JobPolicy(guarantee),archives=limits)).ok()
        suspend fun screen(path:Path):ArchiveScreenHandle{runtime();return model.prepare(source(path)).ok()}
        suspend fun done(screen:ArchiveScreenHandle,action:Outcome<ArchiveActionHandle>):ArchiveActionSnapshot {val id=action.ok();return withTimeout(10000){model.states.first{it[screen]?.actions?.any{a->a.id==id&&!a.active}==true}.getValue(screen).actions.single{it.id==id}}}
        fun state(screen:ArchiveScreenHandle)=model.states.value.getValue(screen)
        suspend fun open(screen:ArchiveScreenHandle,format:ArchiveFormat=ArchiveFormat.ZIP,password:CharArray?=null)=done(screen,model.open(screen,ArchiveOpenOptions(format,ArchiveConsent.EXPLICIT_STAGING),password)).also{assertEquals(ArchiveActionPhase.SUCCEEDED,it.phase)}.session!!
        suspend fun close(){
            model.states.value.keys.toList().forEach{model.close(it)}
            val retired=owner.shutdown()
            if(retired is Outcome.Failed){retainedFixtures+=this;assertTrue("Unexpected actual archive owner retained",expectHeld)}
            else{assertFalse("Held archive owner cannot claim retirement",expectHeld);Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
        }
    }
    private suspend fun fixture(guarantee:MutationGuarantee=MutationGuarantee.CONDITIONAL,limits:ArchiveLimits=ArchiveLimits(),block:suspend CoroutineScope.(Fixture)->Unit)=coroutineScope{val f=Fixture(guarantee,limits);try{withTimeout(30000){block(f)}}finally{f.close()}}
    private fun zip(root:Path,names:List<Pair<String,ByteArray>> = listOf("dir/.café 雪" to "hello 雪".toByteArray(),"dir/%2F" to byteArrayOf(0,1,2),"root" to "root bytes".toByteArray())):Path= root.resolve("input.zip").also{p->ZipOutputStream(Files.newOutputStream(p)).use{zip->names.forEach{(name,data)->zip.putNextEntry(ZipEntry(name));zip.write(data);zip.closeEntry()}}}
    @Test fun callerReportedListSizeCannotAdmitMoreThanBoundedOriginalInputs()=runBlocking{fixture{f->
        val source=f.source(Files.writeString(f.root.resolve("source"),"bytes"))
        var visited=0
        val dishonest=object:AbstractList<CreationSource>(){
            override val size=1
            override fun get(index:Int)=CreationSource("entry$index",source)
            override fun iterator():Iterator<CreationSource> = (0..256).map{CreationSource("entry$it",source)}.iterator().let{actual->object:Iterator<CreationSource>{
                override fun hasNext()=actual.hasNext()
                override fun next()=actual.next().also{visited++}
            }}
        }
        val prepared=f.model.prepare(creation=dishonest)
        assertTrue(prepared is Outcome.Failed);assertTrue(f.model.states.value.isEmpty())
        assertTrue(visited<=256);assertEquals(RuntimePhase.CLOSED,f.owner.state.value.phase)
        val h=f.model.prepare().ok();visited=0
        assertTrue(f.model.create(h,ArchiveCreationPlan(dishonest,ArchiveFormat.ZIP,"new.zip",ArchiveConsent.EXPLICIT_STAGING,true)) is Outcome.Failed)
        assertTrue(visited<=256);assertTrue(f.state(h).actions.isEmpty());assertTrue(f.state(h).resources.isEmpty())
    }}
    @Test fun preparationAndRotationStateDoNotStageOrReadAndBorrowedHierarchyIsExact()=runBlocking{fixture{f->
        val input=zip(f.root);val h=f.screen(input);assertEquals(0,f.disk.listedDirectories);assertTrue(f.state(h).sessions.isEmpty())
        val session=f.open(h);val top=f.state(h).sessions.single();assertTrue(top.complete);assertEquals(setOf("dir","root"),top.rows.map{it.entry.rawName}.toSet())
        val dir=top.rows.single{it.entry.rawName=="dir"};assertTrue(dir.entry.metadata.type is Metadata.Synthetic);assertNull(dir.entry.evidence.objectToken)
        f.done(h,f.model.list(h,dir.handle));assertEquals(setOf(".café 雪","%2F"),f.state(h).sessions.single().rows.map{it.entry.rawName}.toSet())
        val stale=f.done(h,f.model.list(h,dir.handle));assertEquals(FailureCode.CHANGED,stale.failure?.code)
        f.done(h,f.model.parent(h,session));assertEquals(top.root,f.state(h).sessions.single().location)
        val boundary=f.done(h,f.model.parent(h,session));assertEquals(FailureCode.UNSUPPORTED,boundary.failure?.code)
        f.done(h,f.model.closeSession(h,session));assertTrue(f.state(h).sessions.isEmpty())
    }}
    @Test fun sourceChangedBeforeOpenNeverRefreshesChosenEvidenceOrStagesReplacement()=runBlocking{fixture{f->
        val input=zip(f.root);val h=f.screen(input);val chosen=f.state(h).source!!;Files.writeString(input,"changed source")
        val result=f.done(h,f.model.open(h,ArchiveOpenOptions(ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING)))
        assertEquals(ArchiveCode.SOURCE_FAILED,result.code);assertEquals(chosen,f.state(h).source)
        f.done(h,f.model.refresh(h));assertTrue(f.state(h).resources.isEmpty())
    }}
    @Test fun prefixRequiresFullMaterializationConsentAndNeverOverreadsItsOwnCap()=runBlocking{fixture{f->
        val input=zip(f.root,listOf("text" to "a雪b".toByteArray()));val h=f.screen(input);f.open(h);val row=f.state(h).sessions.single().rows.single().handle
        assertTrue(f.model.preview(h,row,3,ArchivePreviewFormat.UTF8,false) is Outcome.Failed)
        f.done(h,f.model.preview(h,row,3,ArchivePreviewFormat.UTF8,true));val prefix=f.state(h).preview!!;assertEquals("a",prefix.text);assertEquals(3,prefix.observedBytes);assertFalse(prefix.complete)
        f.done(h,f.model.preview(h,row,6,ArchivePreviewFormat.HEX,true));assertTrue(f.state(h).preview!!.complete);assertEquals("61 e9 9b aa 62",f.state(h).preview!!.text)
    }}
    @Test fun actualReaderCloseFailureRetainsSameConcreteOwnerAndNeverUpgradesFromLaterNoOp()=runBlocking{fixture{f->
        f.expectHeld=true
        val h=f.screen(zip(f.root,listOf("text" to "real content".toByteArray())));f.open(h);val row=f.state(h).sessions.single().rows.single().handle
        f.disk.afterReadClose={throw java.io.IOException("private backend detail")}
        val failed=f.done(h,f.model.preview(h,row,3,ArchivePreviewFormat.HEX,true));assertEquals(ArchiveActionPhase.NEEDS_ATTENTION,failed.phase)
        val attention=f.state(h).readerAttention.single();assertEquals(FailureCode.AMBIGUOUS_OUTCOME,(f.model.close(h) as Outcome.Failed).failure.code)
        val still=f.done(h,f.model.retryReaderCleanup(h,attention.id));assertEquals(ArchiveCode.ATTENTION,still.code);assertEquals(attention,f.state(h).readerAttention.single())
        assertTrue(f.owner.shutdown() is Outcome.Failed)
        f.disk.afterReadClose=null
        val noUpgrade=f.done(h,f.model.retryReaderCleanup(h,attention.id))
        assertEquals(ArchiveActionPhase.NEEDS_ATTENTION,noUpgrade.phase)
        assertEquals(listOf(attention),f.state(h).readerAttention)
        assertEquals(RuntimePhase.FAILED,f.owner.state.value.phase)
    }}
    @Test fun generatedArchiveUsesFrozenSourcesPasswordAndActualBoundCopyFinalReceipt()=runBlocking{fixture(MutationGuarantee.CHECKED){f->
        val input=Files.writeString(f.root.resolve("source"),"authorized real source");val destination=Files.createDirectory(f.root.resolve("chosen"));val runtime=f.runtime()
        val binding=f.disk.inspect(f.disk.location(destination)).ok().let{DirectoryBinding(DirectoryIdentity(it.location,it.evidence.objectToken!!))}
        val h=f.model.prepare(creation=listOf(CreationSource("frozen/name",f.source(input))),destination=binding).ok()
        val sources=mutableListOf(CreationSource("frozen/name",f.source(input)));val password="original-password".toCharArray()
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();f.disk.beforeRead={loc,_->if(loc==f.disk.location(input)){entered.complete(Unit);release.await()}}
        val action=f.model.create(h,ArchiveCreationPlan(sources,ArchiveFormat.ZIP,"new.zip",ArchiveConsent.EXPLICIT_STAGING,true),password)
        entered.await();sources.clear();password.fill('x');release.complete(Unit)
        val output=f.done(h,action).output!!;assertTrue(password.all{it=='x'});assertFalse(Files.exists(destination.resolve("new.zip")))
        f.disk.beforeRead=null;val submitted=f.done(h,f.model.submitCopy(h,output,binding));val job=submitted.job!!
        var final:JobSnapshot
        do{delay(5);final=runtime.withServices{files.jobs().ok().single{it.id==job}}}while(final.state in setOf(JobState.QUEUED,JobState.RUNNING))
        assertEquals(JobState.COMPLETED,final.state);val item=final.items.single();assertEquals(item.checkpoint!!.publishedObject!!.location,item.checkpoint!!.verification!!.destination.location)
        assertEquals(setOf("new.zip"),Files.list(destination).use{it.map{it.fileName.toString()}.toList()}.toSet())
        val encrypted=f.source(destination.resolve("new.zip"));val opened=runtime.withServices{archives.open(encrypted.location,encrypted.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING,"original-password".toCharArray())}
        runtime.withServices{assertEquals("frozen/name",archives.members(opened).single().location.memberPath);archives.closeSession(opened)}
        f.done(h,f.model.refresh(h));assertEquals(job,f.state(h).admissions.single().job);assertEquals(MutationGuarantee.CHECKED,f.state(h).admissions.single().attemptPolicy)
        f.done(h,f.model.releaseOutput(h,output,true));assertTrue(f.state(h).resources.isEmpty())
    }}
    @Test fun defaultCopyRefusalRetainsExactOutputAndNeverSelectsCheckedOrAutoSubmits()=runBlocking{fixture{f->
        f.expectHeld=true
        val input=Files.writeString(f.root.resolve("source"),"bytes");val runtime=f.runtime();val destination=Files.createDirectory(f.root.resolve("chosen"))
        val h=f.model.prepare().ok();val plan=ArchiveCreationPlan(listOf(CreationSource("entry",f.source(input))),ArchiveFormat.TAR,"new.tar",ArchiveConsent.EXPLICIT_STAGING,true)
        val output=f.done(h,f.model.create(h,plan)).output!!;assertTrue(runtime.withServices{files.jobs().ok()}.isEmpty())
        val parent=f.disk.inspect(f.disk.location(destination)).ok();val binding=DirectoryBinding(DirectoryIdentity(parent.location,parent.evidence.objectToken!!))
        val job=f.done(h,f.model.submitCopy(h,output,binding)).job!!
        var final:JobSnapshot;do{delay(5);final=runtime.withServices{files.jobs().ok().single{it.id==job}}}while(final.state in setOf(JobState.QUEUED,JobState.RUNNING))
        assertTrue(final.state!=JobState.COMPLETED);assertFalse(Files.exists(destination.resolve("new.tar")))
        f.done(h,f.model.refresh(h));assertTrue(f.state(h).resources.single().submissionHeld);assertEquals(MutationGuarantee.CONDITIONAL,f.state(h).admissions.single().attemptPolicy)
        val release=f.done(h,f.model.releaseOutput(h,output));assertEquals(FailureCode.AMBIGUOUS_OUTCOME,release.failure?.code)
    }}
    @Test fun explicitNestedOpenKeepsLogicalIdentityAndRequiresOriginalProducingRow()=runBlocking{fixture{f->
        val nested=f.root.resolve("nested.zip");ZipOutputStream(Files.newOutputStream(nested)).use{it.putNextEntry(ZipEntry("inside"));it.write("actual".toByteArray());it.closeEntry()}
        val h=f.screen(zip(f.root,listOf("nested.zip" to Files.readAllBytes(nested))));val parent=f.open(h);val row=f.state(h).sessions.single().rows.single()
        val child=f.done(h,f.model.nested(h,row.handle,ArchiveOpenOptions(ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING))).session!!
        assertEquals(Location.Archive(row.entry.location,""),f.state(h).sessions.single{it.session==child}.root)
        f.done(h,f.model.closeSession(h,parent));assertEquals("inside",f.state(h).sessions.single().rows.single().entry.rawName)
    }}
    @Test fun sourceReadCancellationJoinsAndKeepsPartialStateWithoutAutomaticRetry()=runBlocking{fixture{f->
        val input=zip(f.root);val h=f.screen(input);val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        f.disk.beforeRead={_,_->entered.complete(Unit);release.await()}
        val action=f.model.open(h,ArchiveOpenOptions(ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING)).ok();entered.await();f.model.cancel(h,action).ok()
        assertEquals(ArchiveActionPhase.CANCELLED,f.state(h).actions.single().phase);assertTrue(f.state(h).sessions.isEmpty());f.disk.beforeRead=null
        f.open(h);f.done(h,f.model.refresh(h));assertEquals(1,f.state(h).resources.size)
    }}
    @Test fun staleRuntimeScreenNeverRebindsAndClosingScreenDoesNotDeleteApplicationOwners()=runBlocking{fixture{f->
        val h=f.screen(zip(f.root));val session=f.open(h);val runtime=f.runtime();f.model.close(h).ok()
        assertTrue(runtime.withServices{archives.ownedResources().okCount(session)})
        val fresh=f.model.prepare().ok();f.owner.shutdown().ok();f.owner.open(RuntimeConfiguration()).ok()
        val action=f.model.refresh(fresh)
        if(action is Outcome.Success)assertEquals(ArchiveActionPhase.FAILED,f.done(fresh,action).phase)else assertEquals(FailureCode.DISCONNECTED,(action as Outcome.Failed).failure.code)
    }}
    @Test fun displayBoundsKeepPartialObservationsWithoutFabricatingCompletion()=runBlocking{fixture{f->
        val names=(0..2100).map{"entry-$it" to byteArrayOf(1)};val h=f.screen(zip(f.root,names));f.open(h)
        val listing=f.state(h).sessions.single();assertFalse(listing.complete);assertTrue(listing.rows.size in 1..ArchiveScreenModel.MAX_ROWS)
        assertEquals(FailureCode.UNSUPPORTED,listing.failure?.code)
        val selection=f.done(h,f.model.selectAll(h,listing.session)).selection!!
        assertEquals(listOf(listing.root),f.state(h).selections.single{it.id==selection}.locations)
        f.done(h,f.model.refresh(h));assertEquals(1,f.state(h).resources.size) // Selection never stages output.
    }}
    @Test fun repeatedMemberPreviewCannotResetAggregateExpandedBudgetOrReopenContainer()=runBlocking{
        val bytes="eight123".toByteArray();val limits=ArchiveLimits(memberBytes=8,expandedBytes=8)
        fixture(limits=limits){f->val h=f.screen(zip(f.root,listOf("text" to bytes)));val session=f.open(h);val row=f.state(h).sessions.single().rows.single().handle
            f.done(h,f.model.preview(h,row,1,ArchivePreviewFormat.UTF8,true));assertEquals(1,f.state(h).preview!!.observedBytes)
            val exhausted=f.done(h,f.model.preview(h,row,1,ArchivePreviewFormat.UTF8,true));assertEquals(ArchiveActionPhase.FAILED,exhausted.phase)
            assertEquals(FailureCode.UNSUPPORTED,exhausted.failure?.code);f.done(h,f.model.refresh(h));assertEquals(session,f.state(h).resources.single().id)
            assertEquals(1,f.state(h).sessions.size)
            val custody=f.runtime().withServices{archives.withSession(session){inspectContentOwners().ok()}}
            assertTrue(custody.entries.any{it.outputOpeningStarted&&!it.outputCaptured&&it.phase==ArchiveContentPhase.ATTENTION})
            f.expectHeld=true // Legacy materialize has no typed no-effect/partial-output handoff; never infer null => unused.

        }
    }
    @Test fun discardedOuterActionIdStillFindsActualRegisteredOutputAndNoAutomaticSubmit()=runBlocking{fixture{f->
        val input=Files.writeString(f.root.resolve("source"),"exact source bytes");val runtime=f.runtime();val h=f.model.prepare().ok()
        val plan=ArchiveCreationPlan(listOf(CreationSource("authorized",f.source(input))),ArchiveFormat.TAR,"out.tar",ArchiveConsent.EXPLICIT_STAGING,true)
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();val admitted=CompletableDeferred<Unit>()
        f.disk.beforeRead={_,_->entered.complete(Unit);release.await()}
        val outer=launch{runtime.withServices{f.model.create(h,plan).ok();admitted.complete(Unit);awaitCancellation()}}
        admitted.await();entered.await();outer.cancelAndJoin();release.complete(Unit)
        val actual=f.state(h).actions.single().id
        val result=f.done(h,Outcome.Success(actual));assertEquals(ArchiveActionPhase.SUCCEEDED,result.phase)
        f.done(h,f.model.refresh(h));assertEquals(result.output,f.state(h).resources.single().id);assertTrue(runtime.withServices{files.jobs().ok()}.isEmpty())
        f.done(h,f.model.releaseOutput(h,result.output!!));assertTrue(f.state(h).resources.isEmpty())
    }}
    @Test fun poisonedActualAdmissionRemainsUnknownWithConcreteOutputAndNoReplayOrCleanup()=runBlocking{fixture{f->
        f.expectHeld=true
        val input=Files.writeString(f.root.resolve("source"),"actual bytes");val h=f.model.prepare().ok();val output=f.done(h,f.model.create(h,ArchiveCreationPlan(listOf(CreationSource("entry",f.source(input))),ArchiveFormat.TAR,"out.tar",ArchiveConsent.EXPLICIT_STAGING,true))).output!!
        val destination=Files.createDirectory(f.root.resolve("chosen"));val observed=f.disk.inspect(f.disk.location(destination)).ok();val binding=DirectoryBinding(DirectoryIdentity(observed.location,observed.evidence.objectToken!!))
        f.admissionFault={if(it=="before-rename")throw java.io.IOException("controlled admission write")}
        val failed=f.done(h,f.model.submitCopy(h,output,binding));assertEquals(ArchiveActionPhase.NEEDS_ATTENTION,failed.phase);assertEquals(output,failed.output)
        f.done(h,f.model.refresh(h));val state=f.state(h);assertTrue(state.poisoned);assertEquals(AdmissionPhase.UNKNOWN,state.admissions.single().phase);assertNull(state.admissions.single().job);assertTrue(state.resources.single().submissionHeld)
        assertTrue(f.runtime().withServices{files.jobs().ok()}.isEmpty());assertEquals(0L,Files.list(destination).use{it.count()})
        val denied=f.done(h,f.model.releaseOutput(h,output));assertTrue(denied.phase!=ArchiveActionPhase.SUCCEEDED)
    }}
    @Test fun issuedSelectionIsFrozenBeforeDispatchAndDefaultSpecialRefusalPrecedesTreeIo()=runBlocking{fixture{f->
        val input=zip(f.root,listOf("link" to "outside".toByteArray()))
        val bytes=Files.readAllBytes(input);val at=(0..bytes.size-46).first{bytes[it]==0x50.toByte()&&bytes[it+1]==0x4b.toByte()&&bytes[it+2]==1.toByte()&&bytes[it+3]==2.toByte()};bytes[at+5]=3
        java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(at+38,0xa1ff shl 16);Files.write(input,bytes)
        val h=f.screen(input);val session=f.open(h);val selection=f.done(h,f.model.selectAll(h,session)).selection!!
        val runtime=f.runtime();val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        val holder=launch{runtime.withServices{archives.withSession(session){entered.complete(Unit);release.await()}}};entered.await()
        val admitted=f.model.extract(h,selection,"new-tree",ExtractionOptions(),ArchiveConsent.EXPLICIT_STAGING)
        f.model.releaseSelection(h,selection).ok();release.complete(Unit);holder.join()
        val refused=f.done(h,admitted);assertEquals(ArchiveCode.UNSUPPORTED,refused.code) // Not INVALID from a lost selection, nor Android stub IO.
        f.done(h,f.model.refresh(h));assertEquals(1,f.state(h).resources.size);assertTrue(f.state(h).cleanup.isEmpty())
    }}
    @Test fun nativeFacadeReadsActualEncodedAndHidden7zWithWrongPasswordRefusal()=runBlocking{fixture{f->
        for(name in listOf("encoded","hidden-aes")){
            val bytes=javaClass.getResourceAsStream("/native-archives/$name.7z")!!.use{it.readBytes()};val input=Files.write(f.root.resolve("$name.7z"),bytes);val h=f.screen(input)
            val pass=if(name=="hidden-aes")"FixtureOnly".toCharArray()else null
            val session=f.open(h,ArchiveFormat.SEVEN_Z,pass)
            var view=f.state(h).sessions.single();while(view.rows.none{it.entry.metadata.type.valueOrNull()==EntryType.REGULAR_FILE}){f.done(h,f.model.list(h,view.rows.first{it.entry.metadata.type.valueOrNull()==EntryType.DIRECTORY}.handle));view=f.state(h).sessions.single()}
            val row=view.rows.first{it.entry.metadata.type.valueOrNull()==EntryType.REGULAR_FILE}.handle
            val read=f.done(h,f.model.preview(h,row,128,ArchivePreviewFormat.UTF8,true));assertEquals(ArchiveActionPhase.SUCCEEDED,read.phase);assertEquals("archive fixture: café 雪\n",f.state(h).preview!!.text)
            f.done(h,f.model.closeSession(h,session));f.model.close(h).ok()
            if(pass!=null){val wrong=f.screen(input);val result=f.done(wrong,f.model.open(wrong,ArchiveOpenOptions(ArchiveFormat.SEVEN_Z,ArchiveConsent.EXPLICIT_STAGING),"wrong".toCharArray()));assertTrue(result.phase!=ArchiveActionPhase.SUCCEEDED);assertTrue(f.state(wrong).sessions.isEmpty());f.model.close(wrong).ok()}
        }
    }}
    @Test fun actualTarVariantsCreatePublishReopenAndReadThroughNativeModel()=runBlocking{fixture(MutationGuarantee.CHECKED){f->
        f.runtime();val source=Files.writeString(f.root.resolve("input"),"real TAR variants bytes");val h=f.model.prepare().ok();val destination=Files.createDirectory(f.root.resolve("chosen"));val observed=f.disk.inspect(f.disk.location(destination)).ok();val binding=DirectoryBinding(DirectoryIdentity(observed.location,observed.evidence.objectToken!!));val runtime=f.runtime()
        for(format in listOf(ArchiveFormat.TAR,ArchiveFormat.TAR_GZ,ArchiveFormat.TAR_XZ)){
            val name="new-${format.name}";val output=f.done(h,f.model.create(h,ArchiveCreationPlan(listOf(CreationSource("exact",f.source(source))),format,name,ArchiveConsent.EXPLICIT_STAGING,true))).output!!
            val id=f.done(h,f.model.submitCopy(h,output,binding)).job!!;var job:JobSnapshot
            do{delay(5);job=runtime.withServices{files.jobs().ok().single{it.id==id}}}while(job.state in setOf(JobState.QUEUED,JobState.RUNNING));assertEquals(JobState.COMPLETED,job.state)
            val view=f.screen(destination.resolve(name));val session=f.open(view,format);val row=f.state(view).sessions.single().rows.single().handle
            assertEquals(ArchiveActionPhase.SUCCEEDED,f.done(view,f.model.preview(view,row,128,ArchivePreviewFormat.UTF8,true)).phase);assertEquals("real TAR variants bytes",f.state(view).preview!!.text)
            f.done(view,f.model.closeSession(view,session));f.model.close(view).ok();f.done(h,f.model.releaseOutput(h,output,true))
        }
    }}
    @Test fun knownOversizedContainerRefusesBeforeAnyContentReadOrPrivateStaging()=runBlocking{fixture(limits=ArchiveLimits(compressedBytes=1)){f->
        val h=f.screen(zip(f.root));var reads=0;f.disk.beforeRead={_,_->reads++}
        val refused=f.model.open(h,ArchiveOpenOptions(ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING))
        assertEquals(FailureCode.UNSUPPORTED,(refused as Outcome.Failed).failure.code);assertEquals(0,reads)
        f.done(h,f.model.refresh(h));assertTrue(f.state(h).resources.isEmpty())
    }}
    @Test fun completedSelectionDoesNotOverwriteNewerPublicSelectionChoice()=runBlocking{fixture{f->
        val h=f.screen(zip(f.root));val session=f.open(h);val first=f.done(h,f.model.selectAll(h,session)).selection!!
        assertEquals(first,f.state(h).form.selection)
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();val runtime=f.runtime()
        val holder=launch{runtime.withServices{archives.withSession(session){entered.complete(Unit);release.await()}}};entered.await()
        val pending=f.model.selectAll(h,session);f.model.setForm(h,f.state(h).form.copy(selection=null)).ok();release.complete(Unit);holder.join()
        val actual=f.done(h,pending);assertNotNull(actual.selection);assertTrue(actual.selection!=first);assertNull(f.state(h).form.selection)
        assertEquals(2,f.state(h).selections.size)
    }}
    @Test fun callerCancellationSurvivesCloseFailureAndRetainsConcreteReaderForRetry()=runBlocking{fixture{f->
        f.expectHeld=true
        val h=f.screen(zip(f.root,listOf("text" to "real bytes".toByteArray())));f.open(h);val row=f.state(h).sessions.single().rows.single().handle
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        f.disk.beforeRead={_,_->entered.complete(Unit);release.await()};f.disk.afterReadClose={throw java.io.IOException("controlled close failure")}
        val pending=f.model.preview(h,row,2,ArchivePreviewFormat.HEX,true);withTimeout(5000){entered.await()};f.model.cancel(h,pending.ok()).ok()
        val result=f.done(h,pending);assertEquals(ArchiveActionPhase.CANCELLED,result.phase);assertEquals(FailureCode.CANCELLED,result.failure?.code)
        val held=f.state(h).readerAttention.single();f.disk.afterReadClose=null;f.disk.beforeRead=null
        val retry=f.done(h,f.model.retryReaderCleanup(h,held.id))
        assertEquals(ArchiveActionPhase.NEEDS_ATTENTION,retry.phase)
        assertEquals(listOf(held),f.state(h).readerAttention) // Removing the fault hook cannot repair an attempted unknown close.
    }}
    companion object{private val retainedFixtures=mutableListOf<Fixture>()}
    private fun List<OwnedArchiveResource>.okCount(session:String)=any{it.id==session}
}
