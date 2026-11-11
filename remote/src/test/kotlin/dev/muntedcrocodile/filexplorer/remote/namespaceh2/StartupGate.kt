// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote.namespaceh2

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** BEFORE PacketReader: unsigned lengths checked before any body allocation.
 * VERSION and witness bytes returned verbatim. No generic cap after admission.
 * Bound exact first response ID BEFORE engine construction/reader startup. */
internal class StartupGate(private val raw:InputStream,private val request:ByteArray):InputStream(){
    private var phase=0
    private var packet=ByteArray(0)
    private var cursor=0
    @Volatile private var failure:IOException?=null
    private val released=CountDownLatch(1)
    @Volatile var facts:Witness.Facts?=null;private set
    var maximumAllocated=0;private set
    fun releaseToLegacy(){check(facts!=null&&failure==null);released.countDown()}
    private fun refuse(reason:String):Nothing{val e=IOException(reason);failure=e;released.countDown();throw e}
    private fun boundedFrame(cap:Int):ByteArray{
        val header=ByteArray(4);DataInputStream(raw).readFully(header)
        val n=ByteBuffer.wrap(header).int.toLong() and 0xffffffffL
        if(n<1||n>cap)refuse("H2 startup length")
        maximumAllocated=maxOf(maximumAllocated,n.toInt())
        val body=ByteArray(n.toInt());DataInputStream(raw).readFully(body)
        if(phase==0){
            if(n<5||body[0]!=2.toByte()||ByteBuffer.wrap(body,1,4).int!=3)refuse("H2 VERSION")
            var at=5
            while(at<body.size){repeat(2){
                if(body.size-at<4)refuse("H2 VERSION TLV")
                val len=ByteBuffer.wrap(body,at,4).int.toLong() and 0xffffffffL;at+=4
                if(len>body.size-at)refuse("H2 VERSION TLV bound");at+=len.toInt()
            }}
        }else{
            if(n<5||ByteBuffer.wrap(body,1,4).int!=1)refuse("H2 first request ID")
            // Even bounded STATUS OK is not a report; stock OP_UNSUPPORTED refuses.
            if(body[0]!=201.toByte()||n!=213L)refuse("H2 missing witness")
            facts=try{Witness.decode(body.copyOfRange(5,body.size),request)}catch(e:IOException){failure=e;released.countDown();throw e}
        }
        phase++;return header+body
    }
    override fun read():Int {val one=ByteArray(1);return if(read(one,0,1)<0)-1 else one[0].toInt() and 255}
    @Synchronized override fun read(dst:ByteArray,off:Int,len:Int):Int{
        require(off>=0&&len>=0&&off<=dst.size-len);failure?.let{throw it};if(len==0)return 0
        try{
            if(cursor==packet.size){
                if(phase==2){
                    if(!released.await(5,TimeUnit.SECONDS))refuse("H2 issuer did not release")
                    failure?.let{throw it};return raw.read(dst,off,len)
                }
                packet=boundedFrame(if(phase==0)4096 else 512);cursor=0
            }
            val n=minOf(len,packet.size-cursor);System.arraycopy(packet,cursor,dst,off,n);cursor+=n;return n
        }catch(e:Exception){val io=if(e is IOException)e else IOException("H2 startup interrupted",e);failure=io;released.countDown();throw io}
    }
    override fun skip(n:Long):Long {if(n<=0)return 0;val b=ByteArray(minOf(n,4096).toInt());val k=read(b);return if(k<0)0 else k.toLong()}
    override fun markSupported()=false
    override fun reset():Nothing=throw IOException("H2 no mark/reset")
    override fun close(){failure=IOException("H2 stream closed");released.countDown();raw.close()}
}
