@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.remote.*
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Actual Application native stores/catalog/producer/borrow/read/disposition + original
 * canonical DAV/Root/effect task chain. HTTP, namespace and auth are SCRIPTED, not network proof. */
class ArchiveManagedCopyIntegrationTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("${failure.code}:${failure.message}")}
 private fun <T> ConnectionResult<T>.ok():T=when(this){is ConnectionResult.Success->value;is ConnectionResult.Failed->error(code.name)}
 private class Keys:CredentialKeys {
  val keys=mutableMapOf<String,SecretKey>()
  override fun create(id:String)=KeyGenerator.getInstance("AES").apply{init(256)}.generateKey().also{keys[id]=it}
  override fun existing(id:String)=keys.getValue(id)
 }
 private class Script(val path:Path){
  val clients=CopyOnWriteArrayList<OkHttpClient>();val methods=CopyOnWriteArrayList<String>()
  var createdName:String?=null
  val payload=path.resolve("scripted-destination")
  private fun xml(location:String,children:Boolean):String{
   fun row(name:String,dir:Boolean):String {
    val created=if(dir&&createdName!=null)"2026-01-02T00:00:00Z" else "2026-01-01T00:00:00Z"
    return "<d:response><d:href>$name</d:href><d:propstat><d:prop><d:resourcetype>${if(dir)"<d:collection/>"else ""}</d:resourcetype><d:getcontentlength>${if(dir)0 else Files.size(payload)}</d:getcontentlength><d:getetag>\"original\"</d:getetag><d:creationdate>$created</d:creationdate><d:resource-id><d:href>urn:uuid:${if(dir)"root"else "file"}</d:href></d:resource-id></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
   }
   return "<d:multistatus xmlns:d=\"DAV:\">"+row(location,location=="/")+(if(location=="/"&&children&&createdName!=null)row(createdName!!,false)else "")+"</d:multistatus>"
  }
  fun backend(profile:WebDavProfile)=WebDavStorageBackend.canonicalForTests(listOf(profile),WebDavStorageBackend.CanonicalRequestFactory{p,loc,method,headers,_,body->
   methods+=method
   val client=OkHttpClient.Builder().addInterceptor{chain->
    if(method=="PUT"){val bytes=Buffer();checkNotNull(chain.request().body).writeTo(bytes);Files.write(payload,bytes.readByteArray());createdName=loc.path.value}
    val data=if(method=="PROPFIND")xml(loc.path.value,headers["Depth"]=="1").toResponseBody("application/xml".toMediaType())
      else if(method=="GET")Files.readAllBytes(payload).toResponseBody()else ByteArray(0).toResponseBody()
    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if(method=="PROPFIND")207 else if(method=="PUT")201 else 200).message("Scripted").header("ETag","\"original\"").body(data).build()
   }.build().also{clients+=it}
   DavOwnedTransport(p,client,{Request.Builder().url("https://example.invalid"+loc.path.value).method(method,body).build()},{OwnedDavSocket("example.invalid",443,1000)})
  })
  fun cleanup(){clients.forEach{it.connectionPool.evictAll();it.dispatcher.executorService.shutdown()}}
 }
 @Test fun originalNativeArchiveToDistinctRecoveryInputAndScriptedDavCopyRetiresQuotaOnlyOnOriginalEvent()=runBlocking<Unit>{exercise(false)}
 @Test fun cancelledOuterJobAndDiscardDeliveriesRetainOriginalIssuerKnowledgeWithoutReplay()=runBlocking<Unit>{exercise(true)}
 @Test fun healthyRecoveryInputBorrowsNewGenerationOnSameResidentIssuerWithoutReopeningNativeStore()=runBlocking<Unit>{exercise(false,true)}
 @Test fun cancelledAfterActualSealRecoversSameInputThenRequiresExplicitFirstSubmitWithoutNewProduction()=runBlocking<Unit>{exercise(false,false,true)}
 @Test fun explicitNeverAdmittedDiscardReleasesOriginalSourceOnlyAfterNativeInputRetirementEvent()=runBlocking<Unit>{exercise(false,false,true,true)}
 private suspend fun exercise(lostDelivery:Boolean,reopen:Boolean=false,recoverPreparation:Boolean=false,abandonPreparation:Boolean=false){
  val path=Files.createTempDirectory("app-archive-managed-");val script=Script(path)
  val cancelled=CancellationException("Actual prepared capability captured; cancel before source-scope return")
  var preparedCaptures=0
  val owner=ApplicationInfrastructure({path.resolve("runtime")},Keys(),privateIoRoot={path},remoteFactory={connections->
   RuntimeRemotes(connections,RemoteBackendFactory{prepared->OwnedRemoteBackend.canonical(script.backend(prepared.webDav!!))},ownedMutationRouting=true)
  },archiveInputPreparedObserver={preparedCaptures++;if(recoverPreparation)throw cancelled})
  val external=NativeArchiveSourceBackend();val custody=ApplicationJobCustody();var borrow=owner.borrow{}
  var lease:ApplicationResidentJobs.Lease?=null;var actor:RuntimeArchives?=null
  try{
   lease=owner.residentJobs.borrow(borrow,JobPolicy(),custody,{listOf(external)}){}
   actor=owner.residentArchives.open(borrow,lease,ArchiveLimits(compressedBytes=2*1024*1024,memberBytes=2*1024*1024,expandedBytes=4*1024*1024,cacheBytes=8*1024*1024),JobPolicy()){}
   val source=external.source(kotlin.random.Random(7).nextBytes(70001))
   val output=actor.createOwned(listOf(CreationReadSource.Strict("inside-🐊",StrictReadRequest(source,70002))),ArchiveFormat.ZIP,"结果🐊.zip",ArchiveConsent.EXPLICIT_STAGING)
   val pool=owner.residentJobs.archiveContents(borrow)
   var saved=borrow.connections.create(dev.muntedcrocodile.filexplorer.connections.ConnectionSpec(RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()
   saved=ConnectionCredentials("fixture",charArrayOf('p')).use{borrow.connections.replaceCredentials(saved.id,saved.revision,it).ok()}
   borrow.remotes.connect(saved.context).ok()
   val destination=Location.Remote(RemoteEndpoint(saved.context.endpointId,RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443),AbsolutePath("/"))
   val parent=lease.files.inspect(destination).ok()
   val choice=ObservedPathConsent(emptyList(),ObservedPathDirectory(destination,PathObservation.from(parent)),Instant.EPOCH,
    ObservedPathLimits(maxBytes=2*1024*1024,maxFiles=1),ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION,ObservedParentPolicy.DAV_SINGLE_CHILD_CREATION_TIME_RISK)
   val actualActor=actor
   val id=if(recoverPreparation){
    try{actor.submitObservedCopy(output,destination,choice);fail("Actual captured-seal cancellation required")}
    catch(actual:CancellationException){assertTrue(generateSequence<Throwable>(actual){it.cause}.any{it===cancelled})}
    assertEquals(0,script.methods.count{it=="PUT"});assertTrue(lease.jobs().ok().isEmpty())
    assertEquals(AdmissionPhase.UNKNOWN,actor.retained().single().phase)
    val originalRef=actor.retained().single().managed!!.inputRef
    assertTrue(actor.reconcile(output) is Outcome.Failed) // Never automatically queue a prepared input.
    val recovered=actor.recoverPreparedInput(output).ok()
    assertEquals(AdmissionPhase.MANAGED_READY,recovered.phase);assertEquals(originalRef,recovered.managed!!.inputRef)
    assertEquals(0,script.methods.count{it=="PUT"});assertEquals(1,preparedCaptures)
    if(abandonPreparation){
     assertTrue(actor.releaseUnsubmitted(output) is Outcome.Failed)
     val review=actor.reviewRecoveryInput(output).ok()
     assertEquals(ManagedDiscardEligibility.NEVER_ADMITTED,review.facts.eligibility)
     assertTrue(actor.discardRecoveryInput(output,review,ManagedInputDiscardChoice(Instant.now(),false)) is Outcome.Failed)
     actor.discardRecoveryInput(output,review,ManagedInputDiscardChoice(Instant.now(),true)).ok()
     assertTrue(actor.inspectRecoveryInputs().single().retired)
     assertFalse(actor.inspectRecoveryInputs().single().recoveryBytesCharged)
     assertNull(lease.inspectManagedInputDiscard(originalRef!!).ok().actualJob)
     actor.releaseUnsubmitted(output).ok()
     assertTrue(actor.inspectRecoveryInputs().isEmpty());assertTrue(actor.retained().isEmpty())
     assertTrue(lease.jobs().ok().isEmpty());assertEquals(0,script.methods.count{it=="PUT"})
     return
    }
    actor.submitPreparedRecoveryCopy(output).ok()
   }else if(!lostDelivery)actor.submitObservedCopy(output,destination,choice).ok() else coroutineScope{
    val completed=CompletableDeferred<Unit>();val delivery=CompletableDeferred<Unit>();var delivered=false
    val caller=launch{withContext(Dispatchers.IO){
     actualActor.submitObservedCopy(output,destination,choice).ok();completed.complete(Unit);withContext(NonCancellable){delivery.await()}
    };delivered=true}
    withTimeout(10000){completed.await()};caller.cancel(CancellationException("Discard Copy result"));delivery.complete(Unit);caller.join()
    assertFalse(delivered);checkNotNull(actualActor.reconcile(output).ok().job)
   }
   val job=withTimeout(10000){while(true){val actual=lease.jobs().ok().single{it.id==id};if(actual.state !in setOf(JobState.QUEUED,JobState.RUNNING))return@withTimeout actual;delay(2)};error("unreachable")}
   assertEquals(job.toString(),JobState.COMPLETED,job.state)
   assertEquals("结果🐊.zip",(job.request as OperationRequest.Copy).destinationRawName)
   assertEquals(1,script.methods.count{it=="PUT"})
   val record=actor.retained().single();assertEquals(AdmissionPhase.TRACKING,record.phase)
   assertEquals(choice,record.request.observedPath);assertNotEquals(record.managed!!.originalSource.location,record.request.sources.single().location)
   assertEquals(record.managed!!.sha256,java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(script.payload)).joinToString(""){"%02x".format(it)})
   assertEquals(12,java.nio.ByteBuffer.wrap(Files.readAllBytes(path.resolve("runtime/jobs/jobs.bin")),32,4).int)
   assertTrue(actor.inspectRecoveryInputs().single().recoveryBytesCharged)
   assertTrue(actor.submitObservedCopy(output,destination,choice) is Outcome.Failed) // No replay.
   assertTrue(actor.submitPreparedRecoveryCopy(output) is Outcome.Failed)
   assertTrue(actor.recoverPreparedInput(output) is Outcome.Failed)
   actor.releaseCompleted(output).ok()
   assertTrue(actor.ownedResources().any{it.kind==OwnedArchiveKind.MANAGED_INPUT&&it.id==output})
   if(reopen){
    val oldActor=actor;val oldLease=lease;val originalOpening=owner.residentJobs.openingSnapshot()!!.id
    val unused=actor.reviewRecoveryInput(output).ok();assertSame(unused,actor.reviewRecoveryInput(output).ok())
    assertFalse((unused as Any) is ManagedInputDiscardReview) // Cannot bypass App DISPOSING ordering through FileWorkspace.
    try{actor.shutdown();fail("Original unused review must retain its generation") }catch(_:IllegalStateException){}
    assertFalse(actor.locallyReleased());assertTrue(actor.closeRecoveryInputReview(output,unused).ok())
    actor.shutdown();owner.residentArchives.retire(actor);actor=null
    owner.residentJobs.release(lease);lease=null;owner.release(borrow.generation)
    assertFalse(owner.residentJobs.archiveInputs.inspect(64).ok().single().attachedToFileGeneration)
    borrow=owner.borrow{}
    lease=owner.residentJobs.borrow(borrow,JobPolicy(dev.muntedcrocodile.filexplorer.storage.MutationGuarantee.CHECKED),custody,{error("No replacement backend or Native Engine")}){}
    actor=owner.residentArchives.open(borrow,lease,ArchiveLimits(cacheBytes=8*1024*1024),JobPolicy()){}
    assertSame(pool,owner.residentJobs.archiveContents(borrow));assertEquals(originalOpening,owner.residentJobs.openingSnapshot()!!.id)
    assertTrue(oldActor.inspectRecoveryInputs().isEmpty());assertEquals(output,actor.inspectRecoveryInputs().single().id)
    assertTrue(actor.inspectRecoveryInputs().single().attachedToFileGeneration)
    assertTrue(oldLease.jobs() is Outcome.Failed)
    assertEquals(record.request,actor.retained().single().request)
    assertEquals(record.attemptPolicy,actor.retained().single().attemptPolicy)
    assertTrue(actor.ownedResources().any{it.kind==OwnedArchiveKind.MANAGED_INPUT&&it.id==output})
   }
   assertTrue(pool.closeAndJoin() is Outcome.Failed) // Actual distinct recovery bytes still charged.
   // Saved COMPLETED byte outcome precedes actual consumer/task settlement. The
   // original read-only review must positively qualify; never infer it from state.
   val review=withTimeout(5000){
    while(true){
     val reviewing=actor.reviewRecoveryInput(output)
     if(reviewing is Outcome.Success)return@withTimeout reviewing.value
     val refused=(reviewing as Outcome.Failed).failure
     if(refused.code !in setOf(FailureCode.UNSUPPORTED,FailureCode.CONFLICT))
      error("Original review refused ${refused.code}: ${refused.message}; actual owner=${custody.inspect().ok().owner}")
     delay(2)
    }
    error("unreachable")
   }
   assertEquals(ManagedDiscardEligibility.VERIFIED_COMPLETED_JOB,review.facts.eligibility)
   if(!lostDelivery)actor.discardRecoveryInput(output,review,ManagedInputDiscardChoice(Instant.now(),true)).ok()
   else coroutineScope{
    val completed=CompletableDeferred<Unit>();val delivery=CompletableDeferred<Unit>();var delivered=false
    val caller=launch{withContext(Dispatchers.IO){
     actualActor.discardRecoveryInput(output,review,ManagedInputDiscardChoice(Instant.now(),true)).ok()
     completed.complete(Unit);withContext(NonCancellable){delivery.await()}
    };delivered=true}
    withTimeout(10000){completed.await()};caller.cancel(CancellationException("Discard Native receipt delivery"));delivery.complete(Unit);caller.join();assertFalse(delivered)
   }
   assertTrue(actor.inspectRecoveryInputs().isEmpty());assertTrue(actor.retained().isEmpty())
   assertTrue(lease.inspectManagedInputDiscard(record.managed!!.inputRef!!).ok().sizeBytes>70001)
   actor.shutdown();owner.residentArchives.retire(actor);actor=null
   owner.residentJobs.release(lease);lease=null;owner.release(borrow.generation)
   owner.closeAndJoin().ok();assertEquals(1,script.methods.count{it=="PUT"})
  }finally{
   actor?.let{try{it.shutdown();owner.residentArchives.retire(it)}catch(_:Throwable){}}
   lease?.let{try{owner.residentJobs.release(it)}catch(_:Throwable){}}
   if(owner.snapshot().generations!=0)try{owner.release(borrow.generation)}catch(_:Throwable){}
   if(owner.closeAndJoin() is Outcome.Success){external.cleanup();script.cleanup();path.toFile().deleteRecursively()}else held.addAll(listOf(owner,external,script))
  }
 }
 companion object{private val held=mutableListOf<Any>()}
}
