// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.ssh

import java.io.IOException
import java.nio.ByteBuffer

/** Authenticated stream framing ONLY, no authority from these public-value-like records.
 * Prefix receipt issuance belongs to the actual remote channel, native ownership to its
 * actual terminal issuer. This codec cannot accept a namespace/owner into a registry. */
internal data class HelperFrame(val type:Int,val serial:Long,val body:ByteArray)
internal object HelperWire {
    const val HELLO=1;const val START=2;const val INPUT=3;const val CONTROL=4;const val RESIZE=5;const val INPUT_ACK=6
    const val HELLO_REPLY=101;const val DATA=102;const val NATIVE=103;const val INPUT_RESULT=104;const val ERROR=105
    const val EXIT=106;const val RESIZE_RESULT=107;const val CONTROL_RESULT=108;const val START_RESULT=109
    const val INPUT_CONSUMED=110;const val CONTROL_LOST=111
    const val LIMIT=999999999L;const val MAX=32768
    fun valid(type:Int,size:Int,server:Boolean):Boolean {
        if(size !in 0..MAX)return false
        return if(server)when(type){
            HELLO_REPLY->size==64;DATA->size in 1..16384;NATIVE->size in 1..20000;INPUT_RESULT->size==41
            ERROR,CONTROL_LOST->size in 1..79;EXIT->size==37;RESIZE_RESULT->size==33;CONTROL_RESULT->size in 41..119
            START_RESULT->size==56;INPUT_CONSUMED->size==40;else->false
        }else when(type){HELLO->size==36;START,RESIZE,INPUT_ACK->size==40;INPUT->size in 41..16424;CONTROL->size in 41..14040;else->false}
    }
    fun encode(type:Int,serial:Long,body:ByteArray):ByteArray {
        require(serial in 1..LIMIT&&valid(type,body.size,false))
        if(type==HELLO)require(body.copyOfRange(32,36).all{it==0.toByte()}) // no fixture flags
        return ByteBuffer.allocate(20+body.size).putInt(0x46584831).putShort(1).putShort(type.toShort()).putInt(body.size).putLong(serial).put(body).array()
    }
    fun payload(incarnation:ByteArray,id:Long?=null,tail:ByteArray=byteArrayOf()):ByteArray {
        require(incarnation.size==32&&tail.size<=20000&&(id==null||id in 0..LIMIT))
        return ByteBuffer.allocate(32+(if(id==null)0 else 8)+tail.size).put(incarnation).also{if(id!=null)it.putLong(id)}.put(tail).array()
    }
    class Decoder {
        private val header=ByteArray(20);private var headerSize=0;private var body:ByteArray?=null;private var bodySize=0
        private var previous=0L;private var type=0;private var serial=0L;private var broken=false
        internal var largestBody=0;private set
        fun accept(bytes:ByteArray,emit:(HelperFrame)->Unit){
            if(broken)throw IOException("Helper framing lost; no resync")
            if(bytes.size>16384){broken=true;throw IOException("Helper ingress chunk bound")}
            var at=0
            try { while(at<bytes.size){
                if(body==null){
                    val n=minOf(20-headerSize,bytes.size-at);bytes.copyInto(header,headerSize,at,at+n);at+=n;headerSize+=n
                    if(headerSize<20)continue
                    val h=ByteBuffer.wrap(header)
                    if(h.int!=0x46584831||h.short.toInt()!=1)throw IOException("Helper protocol version")
                    type=h.short.toInt() and 65535;val size=h.int.toLong() and 0xffffffffL;serial=h.long
                    if(size>MAX||serial !in 1..LIMIT||serial!=previous+1||!valid(type,size.toInt(),true))throw IOException("Helper type/length/sequence")
                    body=ByteArray(size.toInt());largestBody=maxOf(largestBody,size.toInt()) // AFTER all bounds
                }
                val target=checkNotNull(body);val n=minOf(target.size-bodySize,bytes.size-at)
                bytes.copyInto(target,bodySize,at,at+n);at+=n;bodySize+=n
                if(bodySize==target.size){previous=serial;body=null;bodySize=0;headerSize=0;emit(HelperFrame(type,serial,target))}
            }}catch(e:Exception){broken=true;throw e}
        }
        fun eof(){broken=true;if(headerSize!=0||body!=null)throw IOException("Helper partial frame lost")}
    }
}
