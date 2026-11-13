package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.remote.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

/** Actual native member/owner binding and concrete canonical backends. Engine
 * publication is a controlled callback here, no real image/protocol/network claim. */
private fun <T> Outcome<T>.effectFixtureValue():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
class RuntimeRemoteEffectsTest {
 private class Fixture {
  val path=Files.createTempDirectory("root-effect-member-");val gate=PrivateIoGate.open{}
  val member=gate.enrollRoot(path){};val ownerLock=member.claimFile("owner",PrivateIoFilePurpose.OWNER_LOCK){}
  val store=Any();val actualOwner=Any();val root=Any()
  val session=JobEffectSession.open(member,member.bindStore(ownerLock,store),store,actualOwner){}
  val issuer=session.reserveBackendIssuer(root);val effects=RuntimeRemoteEffects(root)
  suspend fun close(){session.close(actualOwner).effectFixtureValue();ownerLock.closeAndJoin().effectFixtureValue();gate.closeAndJoin().effectFixtureValue();path.toFile().deleteRecursively()}
 }
 @Test fun actualLazyMembersCaptureOnlyOriginalScopeAndRetireThroughActualCanonicalCloser()=runBlocking<Unit>{
  val f=Fixture();f.effects.install(f.issuer);f.session.start(f.actualOwner)
  val sftp=OwnedRemoteBackend.canonical(SftpStorageBackend.configuredCanonical(emptyList()))
  val smb=OwnedRemoteBackend.canonical(SmbStorageBackend.configuredCanonical(emptyList()))
  val dav=OwnedRemoteBackend.canonical(WebDavStorageBackend.configuredCanonical(emptyList()))
  try{
   for(owned in listOf(sftp,smb,dav)){
    f.effects.bind(owned)
    assertNull(f.effects.capture(owned).effectFixtureValue())
    assertEquals(FailureCode.UNSUPPORTED,(f.effects.capture(owned,true) as Outcome.Failed).failure.code)
    lateinit var use:JobEffectUse;lateinit var actualScope:Job
    coroutineScope{
     actualScope=currentCoroutineContext()[Job]!!
     use=f.session.begin(f.actualOwner,Any(),JobId("original-job"),ItemId("unit"),actualScope)
     withContext(use){
      val captured=f.effects.capture(owned,true).effectFixtureValue();assertNotNull(captured)
      assertTrue(captured!!.belongsTo(f.session))
      val other=CoroutineScope(SupervisorJob()+Dispatchers.IO)
      try{assertEquals(FailureCode.CHANGED,(other.async(use){f.effects.capture(owned,true)}.await() as Outcome.Failed).failure.code)}finally{other.cancel()}
     }
    }
    f.session.publish(f.actualOwner,use,actualScope){}.effectFixtureValue() // explicitly controlled publication, no engine image
    assertTrue((owned.backend as OwnedIoInspection).inspectOwnedIo().effectFixtureValue().entries.isEmpty())
    f.effects.closeAndRetire(owned).effectFixtureValue()
    assertTrue(f.effects.capture(owned) is Outcome.Failed)
   }
  }finally{for(owned in listOf(sftp,smb,dav))owned.closeAndJoin();f.close()}
 }
 @Test fun foreignRootAndWrapperAliasCannotSubstituteForTheActualIssuedBinding()=runBlocking<Unit>{
  val f=Fixture();f.effects.install(f.issuer);f.session.start(f.actualOwner)
  val backend=SftpStorageBackend.configuredCanonical(emptyList());val original=OwnedRemoteBackend.canonical(backend)
  val alias=OwnedRemoteBackend.canonical(backend)
  try{
   f.effects.bind(original)
   assertTrue(f.effects.capture(alias) is Outcome.Failed)
   try{f.effects.bind(alias);fail("Same backend cannot become a second holder binding") }catch(_:IllegalStateException){}
   val foreign=RuntimeRemoteEffects(Any());foreign.install(f.issuer)
   val neverClient=OwnedRemoteBackend.canonical(SmbStorageBackend.configuredCanonical(emptyList()))
   try{
    try{foreign.bind(neverClient);fail("Issuer requires its original actual Root") }catch(_:IllegalArgumentException){}
    assertTrue(foreign.capture(neverClient) is Outcome.Failed)
    assertTrue(foreign.closeAndRetire(neverClient) is Outcome.Failed) // opaque registration failure cannot infer unused capacity
    assertTrue((neverClient.backend as OwnedIoInspection).inspectOwnedIo().effectFixtureValue().entries.isEmpty())
   }finally{neverClient.closeAndJoin();held+=foreign}
   f.effects.closeAndRetire(original).effectFixtureValue()
  }finally{original.closeAndJoin();f.close()}
 }
 companion object{private val held=mutableListOf<RuntimeRemoteEffects>()}
}
