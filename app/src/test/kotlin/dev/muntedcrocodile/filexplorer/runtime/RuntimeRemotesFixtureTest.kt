package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import java.nio.file.*
import javax.crypto.SecretKey

/** Explicit opt-in, actual retained OWNED fixture services. Never run against user servers.
 * No protocol mock, shell, mounts, device or new global trust/provider. */
class RuntimeRemotesFixtureTest {
 private lateinit var state:Path;private lateinit var temp:Path;private lateinit var store:Connections;private lateinit var remotes:RuntimeRemotes;private lateinit var files:FileWorkspace
 private fun <T> ConnectionResult<T>.ok():T=when(this){is ConnectionResult.Success->value;is ConnectionResult.Failed->error("Fixture profile failure $code")}
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture route failure ${failure.code}")}
 @Before fun open(){
  val supplied=System.getenv("FILEXPLORER_FIXTURE_STATE");Assume.assumeTrue("Explicit owned fixture handoff required",!supplied.isNullOrBlank());state=Path.of(supplied!!)
  require(Files.isRegularFile(state.resolve("initialized")));temp=Files.createTempDirectory("actual-routes-")
  store=Connections.open(temp.resolve("profiles"),object:CredentialKeys{override fun create(id:String):SecretKey=error("No implicit saved key");override fun existing(id:String):SecretKey=error("No implicit saved key")}).ok()
  remotes=RuntimeRemotes(store);files=BackendFileWorkspace(BackendRegistry(remotes.backends))
 }
 @After fun close(){if(::remotes.isInitialized)try{runBlocking{remotes.shutdown()}}catch(_:RemoteRouteException){/* Exact conservative close outcome asserted by lifecycle case. */};if(::store.isInitialized)store.close();if(::temp.isInitialized)Files.walk(temp).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
 private fun spec(protocol:RemoteProtocol,pinWrong:Boolean=false,trusted:Boolean=true,key:Boolean=false)=ConnectionSpec(protocol,
  if(protocol==RemoteProtocol.HTTPS_WEBDAV)"localhost"else "127.0.0.1",when(protocol){RemoteProtocol.SFTP->22222;RemoteProtocol.SMB3->24445;RemoteProtocol.HTTPS_WEBDAV->24443},
  share=if(protocol==RemoteProtocol.SMB3)"files"else null,authentication=if(key)Authentication.PRIVATE_KEY else Authentication.PASSWORD,
  sshPins=if(protocol==RemoteProtocol.SFTP)listOf(Files.readString(state.resolve("trust/${if(pinWrong)"sftp-only"else"ssh"}-host.pub")))else emptyList(),privateCa=if(protocol==RemoteProtocol.HTTPS_WEBDAV&&trusted)Files.readAllBytes(state.resolve("trust/ca.crt"))else null)
 private fun credentials(protocol:RemoteProtocol,wrong:Boolean=false,key:Boolean=false):ConnectionCredentials {
  val password=if(wrong)"deliberately-wrong".toCharArray()else Files.readString(state.resolve("secrets/password")).trim().toCharArray()
  val bytes=if(key)Files.readAllBytes(state.resolve("secrets/client_key_encrypted"))else null;val phrase=if(key)Files.readString(state.resolve("secrets/key-passphrase")).trim().toCharArray()else null
  try{return ConnectionCredentials("fixture",if(key)charArrayOf()else password,if(protocol==RemoteProtocol.SMB3)"FIXTURE"else "",bytes,phrase)}finally{password.fill('\u0000');bytes?.fill(0);phrase?.fill('\u0000')}
 }
 private fun profile(protocol:RemoteProtocol,wrong:Boolean=false,pinWrong:Boolean=false,trusted:Boolean=true,key:Boolean=false):SavedConnection {
  val p=store.create(spec(protocol,pinWrong,trusted,key),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()
  return credentials(protocol,wrong,key).use{store.replaceCredentials(p.id,p.revision,it).ok()}
 }
 private fun root(p:SavedConnection)=Location.Remote(RemoteEndpoint(p.context.endpointId,p.spec.protocol,p.spec.host,p.spec.port,p.spec.share),AbsolutePath(if(p.spec.protocol==RemoteProtocol.SFTP)"/data"else "/"))
 private suspend fun list(location:Location):List<DirectoryEntry>{val result=mutableListOf<DirectoryEntry>();files.list(location){when(it){is ListingEvent.Entries->result+=it.entries;is ListingEvent.Incomplete->error("Actual fixture listing incomplete: ${it.failure.code}");else->{}}}.ok();return result}
 private suspend fun bytes(entry:DirectoryEntry,offset:Long=0):ByteArray {
  val reader=files.openRead(entry.location,entry.evidence,offset).ok();val out=java.io.ByteArrayOutputStream()
  reader.use{val block=ByteArray(64);while(true){val n=it.read(block);if(n==-1)break;check(n in 1..block.size&&out.size()+n<=4096);out.write(block,0,n)}};return out.toByteArray()
 }
 @Test fun actualThreeProtocolRoutesBrowseUnicodeAndKeepStrictReadGuarantees()=runBlocking{
  for(protocol in RemoteProtocol.entries){
   val p=profile(protocol);val h=remotes.connect(p.context).ok();val checked=remotes.states.value.getValue(h)
   assertEquals(RemoteRoutePhase.ACTIVE,checked.phase);assertEquals(p.context.endpointId,(checked.root!!.location as Location.Remote).endpoint.id);assertNull(checked.root.evidence.objectToken);if(protocol!=RemoteProtocol.HTTPS_WEBDAV)assertNull(checked.root.evidence.revisionToken)
   val entries=list(root(p));assertTrue(entries.any{it.rawName==".hidden"});val hello=entries.single{it.rawName=="hello.txt"}
   if(protocol==RemoteProtocol.HTTPS_WEBDAV){assertEquals("FileXplorer protocol fixture v1\n",String(bytes(hello)));assertEquals("protocol fixture v1\n",String(bytes(hello,12)))}
   else{val refused=files.openRead(hello.location,hello.evidence);assertTrue(refused is Outcome.Failed);assertEquals(FailureCode.UNSUPPORTED,(refused as Outcome.Failed).failure.code)}
   val child=list(entries.single{it.rawName=="space dir"}.location).single{it.rawName=="café 雪 🦎.txt"}
   if(protocol==RemoteProtocol.HTTPS_WEBDAV)assertEquals("Unicode: café 雪 🦎\n",String(bytes(child),Charsets.UTF_8))
   assertEquals(p.context.endpointId,(child.location as Location.Remote).endpoint.id)
   if(protocol==RemoteProtocol.HTTPS_WEBDAV)assertTrue((child.location as Location.Remote).path.value.contains('%'))
   assertTrue(files.parent(checked.root.location).ok() is ParentNavigation.Boundary)
   remotes.disconnect(h).ok()
  };assertTrue(remotes.states.value.isEmpty())
 }
 @Test fun actualEncryptedSftpKeyPassphraseAuthenticatesThroughSavedProfileRoute()=runBlocking{
  val p=profile(RemoteProtocol.SFTP,key=true);val route=remotes.connect(p.context).ok();val hello=list(root(p)).single{it.rawName=="hello.txt"}
  val refused=files.openRead(hello.location,hello.evidence);assertTrue(refused is Outcome.Failed);assertEquals(FailureCode.UNSUPPORTED,(refused as Outcome.Failed).failure.code);remotes.disconnect(route).ok()
 }
 @Test fun actualBadPasswordsAllProtocolsAndDeniedTrustNeverActivateRoute()=runBlocking{
  for(protocol in RemoteProtocol.entries){val p=profile(protocol,wrong=true);assertTrue(remotes.connect(p.context) is Outcome.Failed);assertTrue(remotes.states.value.values.none{it.phase==RemoteRoutePhase.ACTIVE})}
  val pin=profile(RemoteProtocol.SFTP,pinWrong=true);assertTrue(remotes.connect(pin.context) is Outcome.Failed)
  val ca=profile(RemoteProtocol.HTTPS_WEBDAV,trusted=false);assertTrue(remotes.connect(ca.context) is Outcome.Failed)
  assertTrue(remotes.states.value.isEmpty())
 }
 @Test fun actualSameRevisionReconnectRetainsStableAddressAndRejectsChangedOriginalSource()=runBlocking{
  for(protocol in RemoteProtocol.entries){
   val p=profile(protocol);val route=remotes.connect(p.context).ok();val entry=list(list(root(p)).single{it.rawName=="changes"}.location).single{it.rawName=="object.txt"}
   remotes.disconnect(route).ok();val service=when(protocol){RemoteProtocol.SFTP->"ssh";RemoteProtocol.SMB3->"smb";RemoteProtocol.HTTPS_WEBDAV->"webdav"};val path=state.resolve("data/$service/changes/object.txt")
   val original=Files.readAllBytes(path);val time=Files.getLastModifiedTime(path)
   try{
    Files.writeString(path,"changed external fixture source bytes with different length\n")
    val next=remotes.connect(p.context).ok();assertNotEquals(route,next);assertEquals(p.context.endpointId,(entry.location as Location.Remote).endpoint.id)
    val failed=files.openRead(entry.location,entry.evidence);assertTrue(failed is Outcome.Failed);assertEquals(FailureCode.CHANGED,(failed as Outcome.Failed).failure.code);remotes.disconnect(next).ok()
   }finally{Files.write(path,original);Files.setLastModifiedTime(path,time)}
  }
 }
 @Test fun actualAccountEditsBlockOldCallsAndDavLeasedStreamKeepsOriginalHolder()=runBlocking{
  for(protocol in RemoteProtocol.entries){
   val p=profile(protocol);val route=remotes.connect(p.context).ok();val entry=list(root(p)).single{it.rawName=="hello.txt"};val reader=if(protocol==RemoteProtocol.HTTPS_WEBDAV)files.openRead(entry.location,entry.evidence).ok()else null
   val next=credentials(protocol,wrong=true).use{store.replaceCredentials(p.id,p.revision,it).ok()};remotes.refreshContexts();assertEquals(RemoteRoutePhase.NO_NEW_CALLS,remotes.states.value.getValue(route).phase)
   assertTrue(files.inspect(entry.location) is Outcome.Failed);assertTrue(remotes.connect(next.context) is Outcome.Failed)
   reader?.use{val block=ByteArray(64);val n=it.read(block);assertEquals("FileXplorer protocol fixture v1\n",String(block,0,n))};remotes.disconnect(route).ok()
  }
 }
 @Test fun actualDavHeldStreamDisconnectUsesConcreteClientAndTypedAttentionContract()=runBlocking{
  for(protocol in listOf(RemoteProtocol.HTTPS_WEBDAV)){
   val p=profile(protocol);val route=remotes.connect(p.context).ok();val entry=list(root(p)).single{it.rawName=="hello.txt"};val reader=files.openRead(entry.location,entry.evidence).ok()
   val outcome=remotes.disconnect(route)
   val phase=remotes.states.value[route]?.phase
   println("OWNED_ROUTE_CLOSE protocol=$protocol outcome=${if(outcome is Outcome.Success)"CLOSED"else(outcome as Outcome.Failed).failure.code} phase=${phase?:"RELEASED"}")
   when(outcome){is Outcome.Success->{assertNull(phase)};is Outcome.Failed->{assertEquals(FailureCode.IO,outcome.failure.code);assertEquals(RemoteRoutePhase.CLOSE_FAILED,phase);assertTrue(remotes.disconnect(route) is Outcome.Failed)}}
   try{reader.read(ByteArray(16));fail("Disconnected stream read succeeded")}catch(e:RemoteRouteException){assertEquals(FailureCode.DISCONNECTED,e.code)}
  }
 }
}
