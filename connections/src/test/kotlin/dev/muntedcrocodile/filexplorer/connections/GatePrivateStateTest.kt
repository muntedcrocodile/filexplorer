package dev.muntedcrocodile.filexplorer.connections

import dev.muntedcrocodile.filexplorer.storage.*
import dev.muntedcrocodile.filexplorer.core.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import javax.crypto.SecretKey
import kotlin.coroutines.*

/** Real Linux native metadata/channel/lock, actual store codec. Not Android execution
 * or a full graph seal. No scripted positive custody/member token. */
class GatePrivateStateTest {
 private val keys=object:CredentialKeys {
  override fun create(id:String):SecretKey=error("No secret/key acquisition")
  override fun existing(id:String):SecretKey=error("No secret/key acquisition")
 }
 private fun <T> ConnectionResult<T>.ok():T=when(this){is ConnectionResult.Success->value;is ConnectionResult.Failed->error(code.name)}
 private fun <T> await(block:suspend()->T):T {
  val result=java.util.concurrent.CompletableFuture<T>()
  block.startCoroutine(object:Continuation<T>{override val context=EmptyCoroutineContext
   override fun resumeWith(value:Result<T>){value.fold(result::complete,result::completeExceptionally)}})
  return result.get(5,java.util.concurrent.TimeUnit.SECONDS)
 }
 private fun close(gate:PrivateIoGate){assertTrue(await{gate.closeAndJoin()} is Outcome.Success)}
 private fun remove(path:Path){Files.walk(path).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
 @Test fun actualGateStorePreservesSchemaAndLegacyReadsAfterConfirmedRelease(){
  val root=Files.createTempDirectory("connections-gate-")
  val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){}.child("profiles",true){}
  val owner=ConnectionsOwner();val opened=owner.open(member,root.resolve("profiles"),keys) as ConnectionsOwnedOpen.Ready
  try{
   val actual=opened.service
   val binding=actual.privateIoBinding().ok();gate.validateStoreBinding(binding,actual)
   repeat(8){actual.create(ConnectionSpec(RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443,root="/folder$it/"),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()}
   val facts=actual.list().ok().map{it.id to it.revision}
   assertEquals(8,facts.size);assertFalse(Files.exists(root.resolve("profiles/profiles.pending")))
   assertEquals(ConnectionCode.LOCKED,(Connections.open(root.resolve("profiles"),keys) as ConnectionResult.Failed).code)
   assertEquals(1,owner.inspect().single().resources)
   assertEquals(ConnectionServiceRelease.ReleasedService,owner.release(opened.lease));close(gate)
   val legacy=Connections.open(root.resolve("profiles"),keys).ok()
   try{assertEquals(facts.toSet(),legacy.list().ok().map{it.id to it.revision}.toSet());assertEquals(ConnectionCode.UNSUPPORTED,(legacy.privateIoBinding() as ConnectionResult.Failed).code)}finally{legacy.close()}
  }finally{if(owner.inspect().isNotEmpty())assertEquals(ConnectionServiceRelease.ReleasedService,owner.release(opened.lease));close(gate);remove(root)}
 }
 @Test fun sameMemberReopenReadsActualBytesAndRejectsDifferentStoreBinding(){
  val root=Files.createTempDirectory("connections-gate-reopen-")
  val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){}.child("profiles",true){}
  val owner=ConnectionsOwner()
  try{
   val first=owner.open(member,root.resolve("profiles"),keys) as ConnectionsOwnedOpen.Ready
   val saved=first.service.create(ConnectionSpec(RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()
   val binding=first.service.privateIoBinding().ok()
   try{gate.validateStoreBinding(binding,Any());fail("Foreign concrete store") }catch(_:IllegalArgumentException){}
   assertEquals(ConnectionServiceRelease.ReleasedService,owner.release(first.lease))
   try{gate.validateStoreBinding(binding,first.service);fail("Closed native owner") }catch(_:IllegalStateException){}
   val next=owner.open(member,root.resolve("profiles"),keys) as ConnectionsOwnedOpen.Ready
   assertNotSame(first.service,next.service);assertEquals(saved.id,next.service.list().ok().single().id)
   assertEquals(ConnectionServiceRelease.ReleasedService,owner.release(next.lease));assertTrue(owner.inspect().isEmpty())
  }finally{close(gate);remove(root)}
 }
 @Test fun pendingAndMissingInitializedSnapshotRefuseWithoutFreshStateReset(){
  for(pending in listOf(true,false)){
   val root=Files.createTempDirectory("connections-gate-recovery-")
   val path=Files.createDirectory(root.resolve("profiles"));Files.setPosixFilePermissions(path,java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"))
   Files.write(path.resolve("owner.lock"),byteArrayOf());Files.setPosixFilePermissions(path.resolve("owner.lock"),java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
   if(pending){Files.write(path.resolve("profiles.pending"),byteArrayOf(1,2));Files.setPosixFilePermissions(path.resolve("profiles.pending"),java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))}
   val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){}.child("profiles"){};val owner=ConnectionsOwner()
   try{
    val answer=owner.open(member,path,keys) as ConnectionsOwnedOpen.Refused
    assertEquals(if(pending)ConnectionCode.RECOVERY_REQUIRED else ConnectionCode.CORRUPT,answer.code)
    assertFalse(Files.exists(path.resolve("profiles.bin")));assertTrue(owner.inspect().isEmpty())
    if(pending)assertArrayEquals(byteArrayOf(1,2),Files.readAllBytes(path.resolve("profiles.pending")))
   }finally{close(gate);remove(root)}
  }
 }
}
