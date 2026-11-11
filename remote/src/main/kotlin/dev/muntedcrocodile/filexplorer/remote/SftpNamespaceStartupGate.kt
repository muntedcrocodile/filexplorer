// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import java.io.DataInputStream
import java.io.InputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Registered BEFORE PacketReader construction: no large header reaches its allocator.
 * Startup bytes are preserved; after issuer admission the SAME legacy stream is released.
 * No generic file-packet cap or default-client replacement. */
internal class SftpNamespaceStartupGate(private val raw:InputStream,request:ByteArray,private val ingress:(SftpNamespaceStartupGate,NamespaceObservation)->Unit,private val onLoss:()->Unit={}):InputStream(){
 private val expected=request.also{require(it.size==96)}.copyOf()
 private var phase=0;private var packet=ByteArray(0);private var cursor=0
 private val released=CountDownLatch(1)
 @Volatile private var failure:IOException?=null
 @Volatile private var received=false
 internal var maximumAllocated=0;private set
 private fun refuse(reason:String):Nothing{val e=IOException(reason);failure=e;released.countDown();throw e}
 private fun frame(cap:Int):ByteArray{
  val h=ByteArray(4);DataInputStream(raw).readFully(h);val n=ByteBuffer.wrap(h).int.toLong() and 0xffffffffL
  if(n<1||n>cap)refuse("Namespace startup bound")
  maximumAllocated=maxOf(maximumAllocated,n.toInt());val body=ByteArray(n.toInt());DataInputStream(raw).readFully(body)
  if(phase==0){
   if(n<5||body[0]!=2.toByte()||ByteBuffer.wrap(body,1,4).int!=3)refuse("Namespace VERSION required")
   var at=5
   while(at<body.size)repeat(2){
    if(body.size-at<4)refuse("Namespace VERSION TLV")
    val length=ByteBuffer.wrap(body,at,4).int.toLong() and 0xffffffffL;at+=4
    if(length>body.size-at)refuse("Namespace VERSION nested bound");at+=length.toInt()
   }
  }else{
   val observation=SftpNamespaceWire.decode(body,expected)
   ingress(this,observation) // actual canonical gate membership checked by registry
   received=true
  }
  phase++;return h+body
 }
 fun releaseToLegacy(){check(received&&failure==null);released.countDown()}
 fun failed():Boolean=failure!=null
 override fun read():Int{val b=ByteArray(1);return if(read(b,0,1)<0)-1 else b[0].toInt() and 255}
 @Synchronized override fun read(b:ByteArray,offset:Int,length:Int):Int{
  require(offset>=0&&length>=0&&offset<=b.size-length);failure?.let{throw it};if(length==0)return 0
  try{
   if(cursor==packet.size){
    if(phase==2){if(!released.await(5,TimeUnit.SECONDS))refuse("Namespace issuer release missing");failure?.let{throw it};val n=raw.read(b,offset,length);if(n<0)onLoss();return n}
    packet=frame(if(phase==0)4096 else 512);cursor=0
   }
   val n=minOf(length,packet.size-cursor);packet.copyInto(b,offset,cursor,cursor+n);cursor+=n;return n
  }catch(e:Exception){val io=if(e is IOException)e else IOException("Namespace startup lost");failure=io;released.countDown();onLoss();throw io}
 }
 override fun skip(n:Long):Long{if(n<=0)return 0;val b=ByteArray(minOf(n,4096).toInt());val size=read(b);return if(size<0)0 else size.toLong()}
 override fun markSupported()=false
 override fun reset():Nothing=throw IOException("Namespace startup does not support reset")
 override fun close(){failure=IOException("Namespace stream closed");released.countDown();raw.close()}
}
