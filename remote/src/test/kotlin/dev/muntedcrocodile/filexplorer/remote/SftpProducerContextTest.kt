package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.util.Base64
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.ContinuationInterceptor

/** Actual independent SFTP Runnable/native socket + original retained private channel.
 * No network or caller-created admission/namespace authority. */
class SftpProducerContextTest {
 private class Denial:AbstractCoroutineContextElement(Key),NegativeRetirementContext {companion object Key:CoroutineContext.Key<Denial>}
 private class Positive:AbstractCoroutineContextElement(Key) {companion object Key:CoroutineContext.Key<Positive>}
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.code.name)}
 private fun profile():SftpProfile {
  val bytes=ByteArrayOutputStream().also{out->DataOutputStream(out).use{it.writeInt(11);it.writeBytes("ssh-ed25519");it.writeInt(32);it.write(ByteArray(32))}}.toByteArray()
  return SftpProfile(RemoteEndpoint(EndpointId("negative-sftp"),RemoteProtocol.SFTP,"example.invalid",22),"fixture",
   listOf(SftpHostKey.fromOpenSshPublicKey("ssh-ed25519 "+Base64.getEncoder().encodeToString(bytes))),SftpCredentials{error("No network credential acquisition")})
 }
 @Test fun actualOwnedRunnableAndBlockingCallbackRetainNegativeThenRestoreNull()=runBlocking<Unit>{
  val path=Files.createTempFile("sftp-negative-", ".private");Files.write(path,byteArrayOf(73))
  val held=SftpOwnedCustody();val opening=SftpClientOpenings(1).reserve();val c=SftpConnection.owned(profile(),{},held,opening,{})
  val manager=CanonicalIoOwners("negative-sftp",OwnedIoRegistry("negative-sftp"))
  val loc=Location.Remote(profile().endpoint,AbsolutePath("/fixture"))
  val owner=manager.reserve(CanonicalIoRequest(CanonicalIoKind.INSPECT,loc)).ok();var actual:FileChannel?=null
  try{
   try{c.ownedCallbackContext();fail("Unregistered callback") }catch(_:IllegalStateException){}
   withTimeout(3000){owner.call {
    actual=acquire({FileChannel.open(path,StandardOpenOption.READ)},{it.close()})
    c.io {
     val negative=c.ownedCallbackContext()[CanonicalProducer];assertNotNull(negative);assertSame(negative,CanonicalProducer.onThread())
     runBlocking(NonCancellable+c.ownedCallbackContext()){
      assertNotNull(manager.globalRetirementRefusal());assertTrue(actual!!.isOpen)
     }
     val buffer=ByteBuffer.allocate(1);assertEquals(1,actual!!.read(buffer));assertEquals(73,buffer.array()[0].toInt())
    }
   }}
   assertNull(manager.globalRetirementRefusal());manager.retire(owner).ok();assertFalse(actual!!.isOpen)
   assertNull(c.io{c.ownedCallbackContext()[CanonicalProducer]}) // null/default calls unchanged, no stale thread marker
   try{c.ownedCallbackContext();fail("Actual call ended") }catch(_:IllegalStateException){}
  }finally{
   actual?.close();c.close();assertEquals(SftpClientOpening.Phase.RETIRED,withTimeout(3000){opening.awaitRetirement()}.phase)
   assertEquals(0,held.reservedCount());Files.delete(path)
  }
 }
 @Test fun actualSftpRunnableCopiesOnlyNegativeElementsToExplicitBlockingCallback()=runBlocking<Unit>{
  val held=SftpOwnedCustody();val opening=SftpClientOpenings(1).reserve();val c=SftpConnection.owned(profile(),{},held,opening,{})
  val denial=Denial();val positive=Positive()
  try{
   withContext(denial+positive){
    c.io {
     val captured=c.ownedCallbackContext()
     assertSame(denial,captured[Denial]);assertNull(captured[Positive]);assertNull(captured[Job]);assertNull(captured[ContinuationInterceptor])
     runBlocking(NonCancellable+captured){assertSame(denial,currentCoroutineContext()[Denial]);assertNull(currentCoroutineContext()[Positive])}
    }
   }
   assertNull(c.io{c.ownedCallbackContext()[Denial]})
  }finally{c.close();assertEquals(SftpClientOpening.Phase.RETIRED,withTimeout(3000){opening.awaitRetirement()}.phase);assertEquals(0,held.reservedCount())}
 }

}
