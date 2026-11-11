// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import java.io.IOException
import java.nio.ByteBuffer
import java.security.SecureRandom

/** Namespace facts only: never content identity, SAFE, a ShellBinding or a tab token. */
class NamespaceObservation internal constructor(private val wire:ByteArray) {
 val method:String get()="PINNED_EXEC_FORK_INHERITANCE"
 val policyGeneration:Long get()=ByteBuffer.wrap(wire,136,8).long
 internal fun sameNamespace(other:NamespaceObservation)=wire.copyOfRange(144,200).contentEquals(other.wire.copyOfRange(144,200))&&wire.copyOfRange(120,144).contentEquals(other.wire.copyOfRange(120,144))
 internal fun policyBytes()=wire.copyOfRange(120,136)
 internal fun encoded()=wire.copyOf()
 override fun toString()="NamespaceObservation([private ordered facts])"
}
internal object SftpNamespaceWire {
 const val NAME="namespace-v1@filexplorer.invalid"
 fun nonce()=ByteArray(32).also{SecureRandom().nextBytes(it)}
 fun request(helperNonce:ByteArray,policy:ByteArray,generation:Long):ByteArray {
  require(helperNonce.size==32&&policy.size==16&&generation>0)
  return ByteBuffer.allocate(96).putInt(1).put(helperNonce).put(nonce()).put(policy).putLong(generation).putInt(1).array()
 }
 fun decode(frame:ByteArray,request:ByteArray):NamespaceObservation {
  if(frame.size!=213||request.size!=96||frame[0]!=201.toByte()||ByteBuffer.wrap(frame,1,4).int!=1)throw IOException("Namespace reply framing")
  val wire=frame.copyOfRange(5,213);val b=ByteBuffer.wrap(wire)
  if(b.int!=1||b.int!=0||b.long!=255L||b.int!=1||b.int!=0)throw IOException("Namespace version/status/method/mask")
  val echo=ByteArray(64).also{b.get(it)}
  if(!echo.contentEquals(request.copyOfRange(4,68))||!wire.copyOfRange(120,144).contentEquals(request.copyOfRange(68,92))||ByteBuffer.wrap(wire,200,8).long!=1L)throw IOException("Namespace correlation")
  return NamespaceObservation(wire)
 }
 fun hex(bytes:ByteArray):String=bytes.joinToString(""){"%02x".format(it.toInt() and 255)}
}
