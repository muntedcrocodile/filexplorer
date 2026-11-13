@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.remote.*
import dev.muntedcrocodile.filexplorer.storage.*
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

/** Actual resident native journal/controller/engine/Root/canonical DAV ownership.
 * Existing internal SCRIPTED HTTP constructor accessed only by test source; no
 * production bypass, network, auth, TLS or remote-server acceptance is claimed. */
class ResidentRootEffectIntegrationTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("${failure.code}:${failure.message}")}
 private fun <T> ConnectionResult<T>.ok():T=when(this){is ConnectionResult.Success->value;is ConnectionResult.Failed->error(code.name)}
 private class Keys:CredentialKeys{
  val keys=mutableMapOf<String,SecretKey>()
  override fun create(id:String)=KeyGenerator.getInstance("AES").apply{init(256)}.generateKey().also{keys[id]=it}
  override fun existing(id:String)=keys.getValue(id)
 }
 private class Raw(private val fault:Boolean):OwnedDavSocket("example.invalid",443,1000){
  var attempts=0
  override fun closeNativeSocket(){attempts++;super.closeNativeSocket();if(fault)throw java.io.IOException("Fixture after actual native close")}
 }
 private class Script(val path:Path,val faultReadClose:Boolean=false){
  val raws=CopyOnWriteArrayList<Raw>()
  val methods=CopyOnWriteArrayList<String>();val clients=CopyOnWriteArrayList<OkHttpClient>()
  var created=false;var backend:WebDavStorageBackend?=null
  val payload=path.resolve("actual-output")
  fun body(location:String,children:Boolean):String{
   fun row(name:String,directory:Boolean)="<d:response><d:href>$name</d:href><d:propstat><d:prop><d:resourcetype>${if(directory)"<d:collection/>"else ""}</d:resourcetype><d:getcontentlength>${if(directory)0 else Files.size(payload)}</d:getcontentlength><d:getetag>\"original\"</d:getetag><d:resource-id><d:href>urn:uuid:${if(directory)"root"else "file"}</d:href></d:resource-id></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
   return "<d:multistatus xmlns:d=\"DAV:\">"+row(location,location=="/")+(if(location=="/"&&children&&created)row("/result",false)else "")+"</d:multistatus>"
  }
  fun create(profile:WebDavProfile):WebDavStorageBackend=WebDavStorageBackend.canonicalForTests(listOf(profile),WebDavStorageBackend.CanonicalRequestFactory{p,loc,method,headers,_,requestBody->
   methods+=method
   val base=OkHttpClient.Builder().addInterceptor{chain->
    if(method=="PUT"){
     val data=Buffer();checkNotNull(chain.request().body).writeTo(data)
     Files.write(payload,data.readByteArray());created=true
    }
    val data=if(method=="PROPFIND")body(loc.path.value,headers["Depth"]=="1").toResponseBody("application/xml".toMediaType())
     else if(method=="GET")Files.readAllBytes(payload).toResponseBody() else ByteArray(0).toResponseBody()
    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if(method=="PROPFIND")207 else if(method=="PUT")201 else 200).message("Scripted only").header("ETag","\"original\"").body(data).build()
   }.build().also{clients+=it}
   DavOwnedTransport(p,base,{Request.Builder().url("https://example.invalid"+loc.path.value).method(method,requestBody).build()},{Raw(faultReadClose&&method=="GET").also{raws+=it}})
  }).also{backend=it}
  fun cleanup(){clients.forEach{it.connectionPool.evictAll();it.dispatcher.executorService.shutdown()}}
 }
 @Test fun actualResidentRootSaveAcknowledgesOnlyOriginalEntryAndClosesAfterTypedIo()=runBlocking<Unit>{exercise(false)}
 internal suspend fun exercise(fault:Boolean){
  val path=Files.createTempDirectory("resident-root-effect-");val script=Script(path,fault)
  val owner=ApplicationInfrastructure({path.resolve("runtime")},Keys(),privateIoRoot={path},remoteFactory={connections->
   RuntimeRemotes(connections,RemoteBackendFactory{prepared->OwnedRemoteBackend.canonical(script.create(prepared.webDav!!))},ownedMutationRouting=true)
  })
  val custody=ApplicationJobCustody();val borrow=owner.borrow{};var lease:ApplicationResidentJobs.Lease?=null
  try{
   lease=owner.residentJobs.borrow(borrow,JobPolicy(),custody,{emptyList()}){}
   val spec=dev.muntedcrocodile.filexplorer.connections.ConnectionSpec(RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443)
   var saved=borrow.connections.create(spec,TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()
   saved=ConnectionCredentials("fixture",charArrayOf('p')).use{borrow.connections.replaceCredentials(saved.id,saved.revision,it).ok()}
   val handle=borrow.remotes.connect(saved.context).ok()
   val location=Location.Remote(RemoteEndpoint(saved.context.endpointId,RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443),AbsolutePath("/"))
   val parent=lease.files.inspect(location).ok()
   val request=OperationRequest.Create(location,"result",CreationKind.EMPTY_FILE,observedPath=ObservedPathConsent(emptyList(),ObservedPathDirectory(location,PathObservation.from(parent)),Instant.EPOCH,ObservedPathLimits(maxBytes=1024),ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION))
   val id=lease.submit(request).ok()
   val finished=withTimeout(10000){while(true){val job=lease.jobs().ok().single{it.id==id};if(job.state !in setOf(JobState.RUNNING,JobState.QUEUED))return@withTimeout job;delay(2)};error("unreachable")}
   assertEquals(finished.toString(),if(fault)JobState.NEEDS_ATTENTION else JobState.COMPLETED,finished.state)
   assertEquals(1,script.methods.count{it=="PUT"});assertTrue(Files.exists(script.payload))
   if(!fault)withTimeout(5000){while(borrow.remotes.states.value.getValue(handle).attempts.isNotEmpty())delay(2)}
   else {
    assertEquals(1,borrow.remotes.states.value.getValue(handle).attempts.size)
    assertEquals(RemoteRoutePhase.CLOSE_FAILED,borrow.remotes.states.value.getValue(handle).phase)
   }
   val image=JournalCodec.decodeImage(Files.readAllBytes(path.resolve("runtime/jobs/jobs.bin")))
   assertTrue(image.effects.any{it.job==id&&it.request.kind=="CREATE"&&it.localRetirementConfirmed&&it.executionScopeJoined})
   if(!fault)assertTrue(script.backend!!.inspectCanonicalIo(100).ok().effects.isEmpty())
   else assertTrue(script.backend!!.inspectCanonicalIo(100).ok().entries.isNotEmpty())
   owner.residentJobs.release(lease);lease=null;owner.release(borrow.generation)
   if(!fault){owner.closeAndJoin().ok();assertEquals("CLOSED",owner.snapshot().phase)}
   else {
    repeat(2){assertTrue(owner.closeAndJoin() is Outcome.Failed)}
    assertEquals("QUIESCED",custody.inspect().ok().owner?.let{if(it.quiescent&&!it.journalCloseConfirmed)"QUIESCED"else "unexpected"})
    assertTrue(Files.exists(path.resolve("runtime/jobs/jobs.bin")))
    assertTrue(script.raws.all{it.attempts==1}) // failed after-close never retries/no-op upgrades
   }
   assertEquals(1,script.methods.count{it=="PUT"})

  }finally{
   lease?.let{owner.residentJobs.release(it)}
   if(owner.snapshot().generations>0)try{owner.release(borrow.generation)}catch(_:Throwable){}
   if(owner.closeAndJoin() is Outcome.Success){script.cleanup();path.toFile().deleteRecursively()}else held+=owner to script
  }
 }
 companion object{private val held=mutableListOf<Any>()}
}

/** Separate forkEvery1 class: deliberate held Native/root fault fixtures are not
 * cleared to make another test pass. Production ownership stays sticky. */
class ResidentRootEffectFaultTest {
 @Test fun actualReadbackCloseUncertaintyKeepsOriginalRootAttemptAndJournalWithoutReplay()=runBlocking<Unit>{
  ResidentRootEffectIntegrationTest().exercise(true)
 }
}
