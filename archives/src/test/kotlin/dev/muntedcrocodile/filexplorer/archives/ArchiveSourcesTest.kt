package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/** Real FileWorkspace dispatch, FileChannel input and native private outputs. The host
 * backend is deliberately weak, with accurate actual byte/call/close accounting; it does
 * not certify Android Local/provider or remote transport behavior. */
class ArchiveSourcesTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    internal inner class Fixture(bytes:ByteArray,val badRead:Boolean=false,val failClose:Boolean=false,
        includeTree:Boolean=false,includeTreeCatalog:Boolean=false,includeEngine:Boolean=false,fixtureParent:java.nio.file.Path?=null,producerCaptured:(ArchivePrivateArtifact,PrivateContentProducer)->Unit={_,_->}){
        val root=fixtureParent?.let{Files.createTempDirectory(it,"archive-source-native-")}
            ?:Files.createTempDirectory("archive-source-native-")
        val input=root.resolve("external")
        lateinit var opening:PrivateIoGateOpening
        val gate=PrivateIoGate.open{opening=it};val member=gate.enrollRoot(root.resolve("private").also(Files::createDirectory)){}
        val context=gate.initializeEvidence{}
        val namespaces=(0..3).map{index->val child=member.child("slot$index",true){}
            val owner=child.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){};val actual=Any()
            PrivateContentNamespace.openArchive(child,child.bindStore(owner,actual),actual,context){}
        }
        val sourceNamespace=run{val child=member.child("strong-input",true){};val owner=child.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){};val actual=Any()
            PrivateContentNamespace.openArchive(child,child.bindStore(owner,actual),actual,context){}
        }
        val treeNamespace=if(includeTree)run{val child=member.child("tree-slot",true){};val owner=child.claimFile(".filexplorer:owner",PrivateIoFilePurpose.OWNER_LOCK){};val actual=Any()
            PrivateArchiveTreeNamespace.open(child,child.bindStore(owner,actual),actual,context){}
        }else null
        // Models the private catalog postcommit sink ONLY. It is not an Engine,
        // durable journal image, schema13 admission or job retirement event.
        val treeCatalogIdentity=Any()
        val treeCatalog=if((includeTreeCatalog||includeTree)&&!includeEngine)run{
            val ns=checkNotNull(treeNamespace);val child=member.child("tree-journal",true){}
            val owner=child.claimFile(".filexplorer:owner",PrivateIoFilePurpose.OWNER_LOCK){};val store=Any()
            val managed=ManagedContentCatalogSession.open(child,child.bindStore(owner,store),store,treeCatalogIdentity,context){}
            ManagedTreeCatalogSession.open(managed,treeCatalogIdentity,ns){}
        }else null
        val engineMember=if(includeEngine)member.child("actual-engine",true){}else null
        val router=LocalPrivateReadRouter.create(gate,context).also{r->namespaces.forEach(r::register);r.register(sourceNamespace);treeNamespace?.let(r::register)}
        val captures=ArrayList<Pair<ArchivePrivateArtifact,PrivateContentProducer>>()
        val pool=ArchivePrivateContents.open(namespaces,{},onProducerCaptured={a,p->captures+=a to p;producerCaptured(a,p)},maxCacheBytes=1024*1024)
        val location=Location.Local(AbsolutePath(input.toString()))
        val registry=OwnedIoRegistry("actual-host-archive-source")
        var fd:FileChannel?=null;var actual:OwnedObservedRead?=null;var closeCalls=0;var opens=0
        var reportedSize:Metadata<Long> = unknown();var beforeRead:(suspend()->Unit)?=null
        var afterRead:(()->Unit)?=null
        fun entry():DirectoryEntry=DirectoryEntry(location,"external",EntryMetadata(type=Metadata.Reported(EntryType.REGULAR_FILE),
            sizeBytes=reportedSize,modified=Metadata.Reported(Files.getLastModifiedTime(input).toInstant())),
            ObjectEvidence(null,null,reportedSize,Metadata.Reported(Files.getLastModifiedTime(input).toInstant())))
        val backend=object:StorageBackend by LocalStorageBackend(){
            override val id="actual-host-archive-source"
            override fun accepts(location:Location)=location==this@Fixture.location
            override fun observedPathCapabilities()=setOf(ObservedPathVerb.READ_OWNED)
            override suspend fun openReadOwnedObserved(request:ObservedReadRequest,retain:(OwnedObservedRead)->Unit):Outcome<Unit>{
                val slot=registry.reserve(OwnedIoOperation.READ).ok()
                val owner=object:OwnedObservedReadOwner(request,id,registry,slot){
                    override suspend fun acquire():DirectoryEntry{opens++;fd=FileChannel.open(input);return entry()}
                    override suspend fun readActual(buffer:ByteArray,length:Int):Int{
                        beforeRead?.invoke();val n=fd!!.read(ByteBuffer.wrap(buffer,0,length));return if(badRead)-2 else n
                    }
                    override suspend fun inspectAfter():DirectoryEntry{afterRead?.invoke();return entry()}
                    override fun abortActual(){}
                    override suspend fun closeActualAndJoin(){closeCalls++;fd?.close();if(failClose)error("Actual close then controlled failure")}
                }
                actual=owner;return owner.open(retain)
            }
        }
        val privateBackend=LocalStorageBackend.configuredPrivateOnly(gate,context,router)
        val privateRoute=object:StorageBackend by privateBackend{override fun accepts(location:Location)=location!=this@Fixture.location&&privateBackend.accepts(location)}
        val files=BackendFileWorkspace(BackendRegistry(listOf(backend,privateRoute)))
        init{Files.write(input,bytes)}
        fun request(cap:Long)=ObservedReadRequest(ObservedPathSource(location,PathObservation.from(entry())),Instant.EPOCH,cap)
        suspend fun bytes(artifact:ArchivePrivateArtifact):ByteArray{
            val producer=captures.single{it.first===artifact}.second;val source=artifact.source();val length=source.expected.sizeBytes.valueOrNull()!!
            var reader:OwnedStrictRead?=null;val request=StrictReadRequest(source,length+1)
            files.openReadPrivateStrict(request,producer.borrowReadAdmission(request.maxObservedBytes)){reader=it}.ok()
            val output=java.io.ByteArrayOutputStream();val buffer=ByteArray(32768)
            while(true){val n=reader!!.read(buffer);if(n == -1)break;output.write(buffer,0,n)}
            assertTrue(reader!!.finish().ok().eofObserved);producer.settleBorrowedRead(reader!!).ok();return output.toByteArray()
        }
        private val testTrees=ArrayList<ArchiveHostTreeRecord>();private var holdTrees=false
        fun holdTreeFixtures(){holdTrees=true} // Negative-only test policy; grants no Native retirement.
        fun nativeTrees(retain:(ArchivePrivateTrees)->Unit={},onProducerCaptured:(ArchivePrivateTreeStage,PrivateArchiveTreeProducer)->Unit={_,_->},
            onManifestCaptured:(ArchivePrivateTreeStage,PrivateArchiveTreeProducer,PrivateArchiveTreeManifest,List<ArchiveTreeTargetMetadata>)->Unit={_,_,_,_->}):ArchivePrivateTrees {
            lateinit var record:ArchiveHostTreeRecord
            val trees=ArchivePrivateTrees.open(checkNotNull(treeNamespace),pool,{record=ArchiveHostTreeRecord(it);testTrees+=record;retain(it)},
                onProducerCaptured={stage,p->record.stage=stage;record.producer=p;onProducerCaptured(stage,p)},
                onManifestCaptured={stage,p,m,target->record.stage=stage;record.producer=p;record.manifest=m;onManifestCaptured(stage,p,m,target)})
            return trees
        }
        suspend fun teardown(healthy:Boolean=true){
            if(holdTrees){ArchiveHeldTestOwners.retain(this);return}
            for(record in testTrees){
                if(record.stage?.positivelyDisposed()==true)continue
                if(record.trees.inspect().entry==null)continue // No effect; actual gate close below still authoritative.
                val stage=record.stage;val p=record.producer;val m=record.manifest
                if(stage==null||p==null||m==null){ArchiveHeldTestOwners.retain(this);return}
                try{
                    val native=checkNotNull(treeCatalog)
                    native.freezeForDisposition(treeCatalogIdentity,p,m).ok();var actor:ManagedTreeDisposition?=null
                    native.disposeTree(treeCatalogIdentity,p,m,Any()){actor=it}.ok();stage.acknowledgeDisposition(checkNotNull(actor)).ok()
                }catch(error:Throwable){ArchiveHeldTestOwners.retain(this);throw error}
            }
            val inputs=registry.inspectOwnedIo()
            if(inputs is Outcome.Failed||inputs is Outcome.Success&&(inputs.value.truncated||inputs.value.entries.isNotEmpty())){
                ArchiveHeldTestOwners.retain(this);return // Original uncertain source reader also keeps output bytes; Native gate alone cannot attest it.
            }
            val closed=if(healthy){assertTrue(pool.closeAndJoin() is Outcome.Success);gate.closeAndJoin()}
                else{pool.closeAndJoin();opening.closeAndJoin()}
            if(closed is Outcome.Failed){ArchiveHeldTestOwners.retain(this);return} // NEVER raw-close/reset or delete held bytes.
            fd?.close();Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}
        }
    }
    @Test fun weakUnknownSizeActualBytesOriginAndTypedCloseSurvivePrivateStaging()=runBlocking {
        val bytes=ByteArray(70001){(it%251).toByte()};val f=Fixture(bytes);var staged:ArchiveStagedSource?=null
        try{
            val request=f.request(bytes.size.toLong()+1)
            val result=ArchiveSources(f.files,f.pool).stageObserved(request,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING){staged=it}
            assertSame(staged,result);val origin=result.origin as ArchiveSourceOrigin.Observed
            assertEquals(request,origin.request);assertTrue(origin.nonSnapshot);assertTrue(origin.receipt!!.eofObserved)
            assertEquals(bytes.size.toLong(),origin.receipt!!.observedBytes);assertEquals(4L,origin.receipt!!.readCalls)
            assertNull(origin.receipt!!.before!!.evidence.objectToken);assertEquals(unknown<Long>(),origin.request.source.expected.metadata.sizeBytes)
            assertEquals(1,f.closeCalls);assertEquals(ObservedReadState.CLOSED,f.actual!!.snapshot().state);assertFalse(f.fd!!.isOpen)
            assertArrayEquals(bytes,f.bytes(f.captures.single().first));assertNotNull(result.source().expected.objectToken)
            result.closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun realPrivateStrictIssuerReceiptIsRetainedWithoutObservedConversion()=runBlocking {
        val f=Fixture(byteArrayOf());val bytes="strict actual native input 雪".toByteArray();var staged:ArchiveStagedSource?=null
        try{
            val input=f.sourceNamespace.createArchiveOutput("original",bytes.size.toLong(),1024){}
            input.write(bytes);val original=input.seal().source
            val actualFacade=object:FileWorkspace by f.files{
                override suspend fun openReadStrict(request:StrictReadRequest,retain:(OwnedStrictRead)->Unit):Outcome<Unit>{
                    require(request.source==original)
                    // This controlled fixture owns the actual producer. Copied source
                    // facts alone never grant a private permit or a generic escape.
                    return f.files.openReadPrivateStrict(request,input.borrowReadAdmission(request.maxObservedBytes),retain)
                }
            }
            val request=StrictReadRequest(original,bytes.size.toLong()+1)
            val result=ArchiveSources(actualFacade,f.pool).stageStrict(request,ArchiveConsent.EXPLICIT_STAGING){staged=it}
            assertSame(staged,result);val origin=result.origin as ArchiveSourceOrigin.Strict
            assertEquals(request,origin.request);assertTrue(origin.receipt!!.eofObserved);assertEquals(original.expected,origin.receipt!!.after!!.evidence)
            assertArrayEquals(bytes,f.bytes(f.captures.single().first));result.closeAndJoin().ok()
            input.dispose{}.ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun exactCapIsNotEofAndFalseReportedSizeDoesNotBypassStreamingBound()=runBlocking {
        for(falseSize in listOf(false,true)){
            val f=Fixture(ByteArray(65537){7});var staged:ArchiveStagedSource?=null
            try{
                if(falseSize)f.reportedSize=Metadata.Reported(1L)
                val limits=ArchiveLimits(compressedBytes=65536)
                val cap=if(falseSize)65538L else 65536L
                try{ArchiveSources(f.files,f.pool,limits).stageObserved(f.request(cap),ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING){staged=it};fail("No inferred EOF/false size bypass")}
                catch(error:ArchiveException){assertEquals(ArchiveCode.LIMIT,error.code)}
                assertNull((staged!!.origin as ArchiveSourceOrigin.Observed).receipt);assertEquals(1,f.closeCalls)
                assertFalse(f.actual!!.snapshot().eofObserved);staged!!.closeAndJoin().ok();f.teardown()
            }catch(error:Throwable){f.teardown(false);throw error}
        }
    }
    @Test fun invalidNegativeReadCannotSealAnEmptySuccessFromNonemptyInput()=runBlocking {
        val f=Fixture(byteArrayOf(3,5,8),badRead=true);var staged:ArchiveStagedSource?=null
        try{
            try{ArchiveSources(f.files,f.pool).stageObserved(f.request(16),ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING){staged=it};fail("Invalid EOF")}
            catch(_:Exception){}
            assertNull((staged!!.origin as ArchiveSourceOrigin.Observed).receipt);assertEquals(1,f.closeCalls)
            assertTrue(staged!!.closeAndJoin() is Outcome.Success);f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    internal fun actualCloseFailureRetainsOriginalReceiptOwnerAndOutputWithoutRetry()=runBlocking {
        val f=Fixture("preserve actual bytes".toByteArray(),failClose=true);var staged:ArchiveStagedSource?=null
        try{
            try{ArchiveSources(f.files,f.pool).stageObserved(f.request(128),ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING){staged=it};fail("Close failure cannot deliver")}
            catch(_:ContentCloseException){}
            val origin=staged!!.origin as ArchiveSourceOrigin.Observed;assertTrue(origin.receipt!!.eofObserved)
            assertEquals(ObservedReadState.CLOSE_FAILED,f.actual!!.snapshot().state);assertFalse(f.fd!!.isOpen)
            assertTrue(f.registry.inspectOwnedIo().ok().entries.isNotEmpty());assertTrue(staged!!.closeAndJoin() is Outcome.Failed)
            assertTrue(staged!!.closeAndJoin() is Outcome.Failed);assertEquals(1,f.closeCalls)
            assertEquals(ArchivePrivatePhase.ATTENTION,f.pool.inspect().ok().entries.single().phase)
            val slot=f.root.resolve("private/slot0/container");assertArrayEquals("preserve actual bytes".toByteArray(),Files.readAllBytes(slot))
        }finally{f.teardown(false)}
    }
    @Test fun changedSourceAfterReadIsNotPromotedToSuccessfulPrivateSnapshot()=runBlocking {
        val f=Fixture(byteArrayOf(1,2));var staged:ArchiveStagedSource?=null
        try{
            f.afterRead={Files.setLastModifiedTime(f.input,java.nio.file.attribute.FileTime.from(Instant.ofEpochSecond(1)))}
            try{ArchiveSources(f.files,f.pool).stageObserved(f.request(16),ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING){staged=it};fail("Changed source")}
            catch(error:ContentCloseException){assertEquals(FailureCode.CHANGED,error.failure.code)}
            assertNull((staged!!.origin as ArchiveSourceOrigin.Observed).receipt);assertTrue(staged!!.closeAndJoin() is Outcome.Success);f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
    @Test fun cancelledActualReaderTaskJoinsAndOriginalCauseSurvivesCleanup()=runBlocking {
        val f=Fixture(ByteArray(3){9});var staged:ArchiveStagedSource?=null;val entered=CompletableDeferred<Unit>()
        val original=CancellationException("Original stage cancellation");var caught:Throwable?=null
        try{
            f.beforeRead={entered.complete(Unit);awaitCancellation()}
            val caller=launch{try{ArchiveSources(f.files,f.pool).stageObserved(f.request(16),ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING){staged=it}}
                catch(error:CancellationException){caught=error;throw error}}
            entered.await();caller.cancel(original);withTimeout(3000){caller.join()}
            assertTrue(generateSequence(caught){it.cause}.any{it===original});assertEquals(1,f.closeCalls);assertFalse(f.fd!!.isOpen)
            staged!!.closeAndJoin().ok();f.teardown()
        }catch(error:Throwable){f.teardown(false);throw error}
    }
}

private class ArchiveHostTreeRecord(val trees:ArchivePrivateTrees){var stage:ArchivePrivateTreeStage?=null;var producer:PrivateArchiveTreeProducer?=null;var manifest:PrivateArchiveTreeManifest?=null}

class ArchiveSourceCloseFaultTest { @Test fun actualCloseFailureRetainsOriginalReceiptOwnerAndOutputWithoutRetry(){ArchiveSourcesTest().actualCloseFailureRetainsOriginalReceiptOwnerAndOutputWithoutRetry()} }
