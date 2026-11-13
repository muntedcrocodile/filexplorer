// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import kotlinx.coroutines.*
import net.schmizz.sshj.common.LoggerFactory
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.connection.channel.direct.SessionFactory
import net.schmizz.sshj.sftp.PacketReader
import org.junit.Assert.*
import org.junit.Test
import org.slf4j.helpers.NOPLogger
import java.io.*
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Actual public SSHJ PacketReader + real unconnected native socket/owner lifecycle;
 * channels are scripted public interfaces. No network/authentication/heap-wide claim. */
class SftpFrameIngressTest {
 private fun packet(body:ByteArray)=ByteBuffer.allocate(body.size+4).putInt(body.size).put(body).array()
 private class Fragmented(private val bytes:ByteArray,private val fragment:Int=1):InputStream(){
  var at=0;var bodyCalls=0
  override fun read():Int=if(at==bytes.size)-1 else bytes[at++].toInt() and 255
  override fun read(b:ByteArray,off:Int,len:Int):Int{
   if(len==0)return 0
   if(at>=bytes.size){bodyCalls++;return -1}
   val n=minOf(fragment,len,bytes.size-at);bytes.copyInto(b,off,at,at+n);at+=n;return n
  }
 }
 @Test fun allFourHeaderBytesAreWithheldEvenWhenConsumerRequestsOneByte(){
  val atFourth=CountDownLatch(1);val release=CountDownLatch(1);var at=0
  val raw=object:InputStream(){
   val bytes=packet(byteArrayOf(2,0,0,0,3))
   override fun read()=error("Bulk only")
   override fun read(b:ByteArray,off:Int,len:Int):Int{
    if(at==3){atFourth.countDown();check(release.await(3,TimeUnit.SECONDS))}
    b[off]=bytes[at++];return 1
   }
  }
  val executor=Executors.newSingleThreadExecutor();val target=byteArrayOf(90)
  val guard=SftpFrameIngress(raw){error("Valid header")}
  try{
   val future=executor.submit<Int>{guard.read(target,0,1)}
   assertTrue(atFourth.await(2,TimeUnit.SECONDS));assertFalse(future.isDone);assertEquals(90,target[0].toInt())
   release.countDown();assertEquals(1,future.get(2,TimeUnit.SECONDS));assertEquals(0,target[0].toInt());assertEquals(4,at)
  }finally{release.countDown();executor.shutdownNow();assertTrue(executor.awaitTermination(3,TimeUnit.SECONDS))}
 }
 @Test fun oversizedZeroAndTruncatedHeadersNeverExposeLengthOrReadBody(){
  for(header in listOf(ByteBuffer.allocate(4).putInt(1 shl 30).array(),ByteBuffer.allocate(4).putInt(SftpFrameIngress.MAX_BODY_BYTES+1).array(),ByteArray(4),byteArrayOf(0,1))){
   val raw=Fragmented(header);val losses=AtomicInteger();val guard=SftpFrameIngress(raw){losses.incrementAndGet()};val target=ByteArray(4){90}
   try{guard.read(target);fail("Bound before length exposure") }catch(_:IOException){}
   assertArrayEquals(ByteArray(4){90},target);assertEquals(header.size,raw.at);assertTrue(losses.get()>0)
   if(header.size==4)assertEquals(0,raw.bodyCalls)
   val before=raw.at;try{guard.read(target);fail("Sticky framing loss") }catch(_:IOException){};assertEquals(before,raw.at)
  }
 }
 @Test fun validFramesAndUnknownPacketTypesAreByteIdenticalAcrossFragments(){
  val bytes=packet(byteArrayOf(2,0,0,0,3))+packet(byteArrayOf(244.toByte(),0,0,0,9,3,4))+packet(byteArrayOf(101,0,0,0,2))
  for(fragment in listOf(1,3,32768)){
   val raw=Fragmented(bytes,fragment);val guard=SftpFrameIngress(raw){}
   assertArrayEquals(bytes,guard.readBytes())
  }
 }
 @Test fun zeroProgressInvalidCountAndTruncatedBodyFailWithoutSpin(){
  for(value in listOf(0,-2,5)){
   val calls=AtomicInteger();val raw=object:InputStream(){override fun read()=value;override fun read(b:ByteArray,off:Int,len:Int):Int{calls.incrementAndGet();return value}}
   try{SftpFrameIngress(raw){}.read(ByteArray(4));fail("Invalid input count") }catch(_:IOException){}
   assertEquals(1,calls.get())
  }
  val guard=SftpFrameIngress(ByteArrayInputStream(byteArrayOf(0,0,0,2,101))){}
  assertEquals(4,guard.read(ByteArray(4)));assertEquals(1,guard.read(ByteArray(2)))
  try{guard.read();fail("Truncated frame") }catch(_:IOException){}
 }
 private val logger=object:LoggerFactory {
  override fun getLogger(name:String)=NOPLogger.NOP_LOGGER
  override fun getLogger(clazz:Class<*>)=NOPLogger.NOP_LOGGER
 }
 private fun channel(input:InputStream):SessionFactory {
  lateinit var actual:Any
  actual=Proxy.newProxyInstance(Session::class.java.classLoader,arrayOf(Session::class.java,Session.Subsystem::class.java)){_,method,_->when(method.name){
   "startSubsystem"->actual;"getInputStream"->input;"getOutputStream"->ByteArrayOutputStream();"getLoggerFactory"->logger
   "getRemoteCharset"->Charsets.UTF_8;"close"->null;"toString"->"Scripted SFTP channel";else->error("Unexpected ${method.name}")
  }}
  return Proxy.newProxyInstance(SessionFactory::class.java.classLoader,arrayOf(SessionFactory::class.java)){_,method,_->when(method.name){
   "startSession"->actual;"getRemoteSocketAddress"->InetSocketAddress("127.0.0.1",22);else->error("Unexpected ${method.name}")
  }} as SessionFactory
 }
 private suspend fun actualReader(raw:InputStream,action:(PacketReader,OwnedSshSocket)->Unit){
  val socket=OwnedSshSocket();val resources=SftpOwnedResources(socket);val state=SftpOwnedState(socket,resources)
  try{
   val captured=ownedSftpSessions(channel(raw),socket,resources)
   val engine=resources.engine{OwnedSftpEngine(boundedSftpSessions(captured,state),resources)}
   // Actual public reader API, synchronously registered. Neither this reader object nor
   // the protected engine reader starts a Thread in this test; no hidden join surrogate.
   val reader=PacketReader(engine);state.configured({}, {}, {})
   state.call{action(reader,socket)}
  }finally{assertTrue(withTimeout(3000){state.awaitRetirement()}.retired)}
 }
 @Test fun actualPublicPacketReaderCannotReceiveGiantLengthBeforeGuardRevokes()=runBlocking<Unit>{
  val raw=Fragmented(ByteBuffer.allocate(4).putInt(1 shl 30).array())
  actualReader(raw){reader,socket->
   try{reader.readPacket();fail("SSHJ must not allocate/read declared giant body") }catch(_:IOException){}
   assertTrue(socket.outputRevoked());assertEquals(4,raw.at);assertEquals(0,raw.bodyCalls)
  }
 }
 @Test fun actualPublicPacketReaderReceivesUnchangedUnknownBodyWithinCap()=runBlocking<Unit>{
  val body=byteArrayOf(244.toByte(),0,0,0,9,8,7)
  actualReader(Fragmented(packet(body))){reader,socket->
   assertArrayEquals(body,reader.readPacket().compactData);assertFalse(socket.outputRevoked())
  }
 }
 @Test fun exactMaximumFramePassesAndNextByteOverRefusesBeforeExposure(){
  val body=ByteArray(SftpFrameIngress.MAX_BODY_BYTES){3}
  val guard=SftpFrameIngress(ByteArrayInputStream(packet(body))){}
  assertArrayEquals(packet(body),guard.readBytes())
  val raw=Fragmented(ByteBuffer.allocate(4).putInt(body.size+1).array());val target=ByteArray(4){90}
  try{SftpFrameIngress(raw){}.read(target);fail("Frame includes 4byte header") }catch(_:IOException){}
  assertArrayEquals(ByteArray(4){90},target);assertEquals(0,raw.bodyCalls)
 }
}
