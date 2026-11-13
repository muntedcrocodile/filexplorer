@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")
package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.connections.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.jobs.*
import dev.muntedcrocodile.filexplorer.remote.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Files
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Actual native resident/issuer/Root; all three canonical delegates intentionally
 * lack registered profiles so each probe refuses before client/network acquisition. */
class ResidentEffectFactoryTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
 private fun <T> ConnectionResult<T>.ok():T=when(this){is ConnectionResult.Success->value;is ConnectionResult.Failed->error(code.name)}
 private class Keys:CredentialKeys{
  val keys=mutableMapOf<String,SecretKey>()
  override fun create(id:String)=KeyGenerator.getInstance("AES").apply{init(256)}.generateKey().also{keys[id]=it}
  override fun existing(id:String)=keys.getValue(id)
 }
 @Test fun sameActualResidentIssuerCoversThreeRefusedCanonicalFactoriesWithoutEffectOrReplacement()=runBlocking<Unit>{
  val root=Files.createTempDirectory("resident-refused-factories-")
  var factories=0
  val owner=ApplicationInfrastructure({root.resolve("runtime")},Keys(),privateIoRoot={root},remoteFactory={connections->
   RuntimeRemotes(connections,RemoteBackendFactory{prepared->factories++;when(prepared.endpoint.protocol){
    RemoteProtocol.SFTP->OwnedRemoteBackend.canonical(SftpStorageBackend.configuredCanonical(emptyList()))
    RemoteProtocol.SMB3->OwnedRemoteBackend.canonical(SmbStorageBackend.configuredCanonical(emptyList()))
    RemoteProtocol.HTTPS_WEBDAV->OwnedRemoteBackend.canonical(WebDavStorageBackend.configuredCanonical(emptyList()))
   }})
  })
  val custody=ApplicationJobCustody();var borrow=owner.borrow{};var lease:ApplicationResidentJobs.Lease?=null
  try{
   lease=owner.residentJobs.borrow(borrow,JobPolicy(),custody,{emptyList()}){}
   for(protocol in RemoteProtocol.entries){
    val wire=ByteArrayOutputStream();DataOutputStream(wire).apply{writeInt(11);write("ssh-ed25519".toByteArray());writeInt(32);write(ByteArray(32))}
    val spec=ConnectionSpec(protocol,"example.invalid",if(protocol==RemoteProtocol.SFTP)22 else if(protocol==RemoteProtocol.SMB3)445 else 443,
     if(protocol==RemoteProtocol.SMB3)"files"else null,sshPins=if(protocol==RemoteProtocol.SFTP)listOf("ssh-ed25519 "+java.util.Base64.getEncoder().encodeToString(wire.toByteArray()))else emptyList())
    val initial=borrow.connections.create(spec,TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()
    val saved=ConnectionCredentials("fixture",charArrayOf('p')).use{borrow.connections.replaceCredentials(initial.id,initial.revision,it).ok()}
    assertTrue(borrow.remotes.connect(saved.context) is Outcome.Failed)
    assertTrue(borrow.remotes.states.value.isEmpty())
   }
   assertEquals(3,factories)
   val bytes=Files.readAllBytes(root.resolve("runtime/jobs/jobs.bin"))
   assertEquals(11,java.nio.ByteBuffer.wrap(bytes,32,4).int)
   assertTrue(JournalCodec.decodeImage(bytes).effects.isEmpty())
   val originalOpening=owner.residentJobs.openingSnapshot()
   owner.residentJobs.release(lease);lease=null;owner.release(borrow.generation)
   borrow=owner.borrow{}
   lease=owner.residentJobs.borrow(borrow,JobPolicy(),custody,{error("No new engine/backend cohort")}){}
   assertEquals(originalOpening!!.id,owner.residentJobs.openingSnapshot()!!.id)
   assertTrue(lease.jobs().ok().isEmpty());assertEquals(3,factories)
   owner.residentJobs.release(lease);lease=null;owner.release(borrow.generation)
   owner.closeAndJoin().ok();assertEquals("CLOSED",owner.snapshot().phase)
  }finally{
   lease?.let{owner.residentJobs.release(it)}
   if(owner.snapshot().generations>0)try{owner.release(borrow.generation)}catch(_:Throwable){}
   if(owner.closeAndJoin() is Outcome.Success)root.toFile().deleteRecursively()else held+=owner
  }
 }
 companion object{private val held=mutableListOf<Any>()}
}
