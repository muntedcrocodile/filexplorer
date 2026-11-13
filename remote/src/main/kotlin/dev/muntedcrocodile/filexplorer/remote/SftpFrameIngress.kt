// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.connection.channel.direct.SessionFactory
import java.io.IOException
import java.io.InputStream

/** NEW opening/dual modes only. Holds ALL four length bytes until the application cap
 * passes, before SSHJ PacketReader can observe a length or call ensureCapacity. Valid
 * bytes/types remain identical; this is neither a negotiated limit nor a heap budget. */
internal class SftpFrameIngress(private val raw:InputStream,private val onLoss:()->Unit):InputStream() {
    companion object {const val MAX_FRAME_BYTES=1024*1024;const val MAX_BODY_BYTES=MAX_FRAME_BYTES-4}
    private val header=ByteArray(4)
    private var headerOut=4
    private var remaining=0
    private var ended=false
    @Volatile private var failure:IOException?=null
    private fun failed(primary:IOException?=null):Nothing {
        val actual=failure?:(primary?:IOException("Owned SFTP framing unavailable or application frame bound exceeded")).also{failure=it}
        // Production callback is actual state.requestClose: atomic output revoke + pure
        // owner signal only, no issuer/journal/library cleanup under this stream monitor.
        try{onLoss()}catch(_:Throwable){}
        throw actual
    }
    @Synchronized override fun read(target:ByteArray,offset:Int,length:Int):Int {
        checkBounds(target,offset,length);if(length==0)return 0
        failure?.let{failed(it)};if(ended)return -1
        try{
            if(headerOut==4&&remaining==0){
                var filled=0
                while(filled<4){
                    val n=raw.read(header,filled,4-filled)
                    failure?.let{throw it}
                    if(n==-1){if(filled==0){ended=true;try{onLoss()}catch(_:Throwable){};return -1};failed()}
                    if(n !in 1..(4-filled))failed()
                    filled+=n
                }
                var size=0L;for(byte in header)size=(size shl 8) or (byte.toLong() and 255)
                if(size !in 1..MAX_BODY_BYTES.toLong())failed()
                remaining=size.toInt();headerOut=0
            }
            if(headerOut<4){
                val n=minOf(length,4-headerOut);header.copyInto(target,offset,headerOut,headerOut+n);headerOut+=n;return n
            }
            val requested=minOf(length,remaining)
            val n=raw.read(target,offset,requested)
            if(n !in 1..requested)failed() // truncated/zero/invalid count, never spin/resync
            failure?.let{throw it};remaining-=n;return n
        }catch(cancel:java.util.concurrent.CancellationException){try{onLoss()}catch(_:Throwable){};throw cancel}
         catch(primary:IOException){failed(primary)}
         catch(_:Exception){failed()}
    }
    override fun read():Int {val one=ByteArray(1);return if(read(one,0,1)<0)-1 else one[0].toInt() and 255}
    override fun skip(n:Long):Long {if(n<=0)return 0;val bytes=ByteArray(minOf(n,4096).toInt());val read=read(bytes);return if(read<0)0 else read.toLong()}
    override fun markSupported()=false
    override fun reset():Nothing=throw IOException("Owned SFTP framing does not support reset")
    override fun close(){failure=IOException("Owned SFTP ingress closed");try{onLoss()}catch(_:Throwable){}}
}

/** Layer ABOVE B1 actual resource capture. Required startup guard stays outside this
 * stream and retains its stricter VERSION/witness limits until admitted release. */
internal fun boundedSftpSessions(factory:SessionFactory,state:SftpOwnedState):SessionFactory = object:SessionFactory by factory {
    override fun startSession():Session {
        val actual=factory.startSession()
        return object:Session by actual {
            override fun startSubsystem(name:String):Session.Subsystem {
                check(name=="sftp")
                val actualSub=actual.startSubsystem(name)
                val ingress=SftpFrameIngress(actualSub.inputStream,state::requestClose)
                return object:Session.Subsystem by actualSub {override fun getInputStream()=ingress}
            }
        }
    }
}
