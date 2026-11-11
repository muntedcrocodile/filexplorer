// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.sshhelper

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** H1 test source only. No authority is inferred from framing or child terminal bytes. */
internal data class HelperFrame(val type:Int,val serial:Long,val body:ByteArray)
internal object H1 {
    const val HELLO=1;const val START=2;const val INPUT=3;const val CONTROL=4;const val RESIZE=5;const val INPUT_ACK=6;const val TEST_CONTROL_LOSS=7
    const val HELLO_REPLY=101;const val DATA=102;const val NATIVE=103;const val INPUT_RESULT=104;const val ERROR=105;const val EXIT=106
    const val RESIZE_RESULT=107;const val CONTROL_RESULT=108;const val START_RESULT=109;const val INPUT_CONSUMED=110;const val CONTROL_LOST=111
    const val MAX=32768;const val LIMIT=999999999L
    private fun valid(type:Int,n:Int,server:Boolean):Boolean {
        if(n !in 0..MAX)return false
        return if(server)when(type){
            HELLO_REPLY->n==64;DATA->n in 1..16384;NATIVE->n in 1..20000;INPUT_RESULT->n==41
            ERROR,CONTROL_LOST->n in 1..79;EXIT->n==37;RESIZE_RESULT->n==33;CONTROL_RESULT->n in 41..119
            START_RESULT->n==56;INPUT_CONSUMED->n==40;else->false
        }else when(type){HELLO->n==36;START,RESIZE,INPUT_ACK->n==40;INPUT->n in 41..16424;CONTROL->n in 41..14040;TEST_CONTROL_LOSS->n==32;else->false}
    }
    fun encode(type:Int,serial:Long,body:ByteArray):ByteArray {
        require(serial in 1..LIMIT && valid(type,body.size,false))
        return ByteBuffer.allocate(20+body.size).order(ByteOrder.BIG_ENDIAN).put("FXH1".toByteArray()).putShort(1).putShort(type.toShort()).putInt(body.size).putLong(serial).put(body).array()
    }
    fun payload(capability:ByteArray,id:Long?=null,tail:ByteArray=byteArrayOf()):ByteArray {
        require(capability.size==32 && tail.size<=20000 && (id==null || id in 0..LIMIT))
        val b=ByteBuffer.allocate(32+(if(id==null)0 else 8)+tail.size).put(capability)
        if(id!=null)b.putLong(id);return b.put(tail).array()
    }
    fun long(bytes:ByteArray,offset:Int)=ByteBuffer.wrap(bytes,offset,8).long
    class Decoder(private val server:Boolean=true) {
        private val header=ByteArray(20);private var headerSize=0;private var body:ByteArray?=null;private var bodySize=0
        private var type=0;private var serial=0L;private var previous=0L;private var broken=false
        fun accept(bytes:ByteArray,emit:(HelperFrame)->Unit) {
            if(broken)throw IOException("H1 decoder remains lost; no resync")
            if(bytes.size>16384){broken=true;throw IOException("H1 ingress chunk bound")}
            var at=0
            try {
                while(at<bytes.size){
                    if(body==null){
                        val n=minOf(20-headerSize,bytes.size-at);bytes.copyInto(header,headerSize,at,at+n);at+=n;headerSize+=n
                        if(headerSize<20)continue
                        val h=ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
                        val magic=ByteArray(4);h.get(magic);val version=h.short.toInt() and 65535;type=h.short.toInt() and 65535
                        val nBytes=h.int.toLong() and 0xffffffffL;serial=h.long
                        if(!magic.contentEquals("FXH1".toByteArray())||version!=1||serial!=previous+1||serial !in 1..LIMIT||nBytes>MAX||!valid(type,nBytes.toInt(),server))throw IOException("H1 header/type/size/order")
                        body=ByteArray(nBytes.toInt()) // all checks precede variable allocation
                    }
                    val target=body!!;val n=minOf(target.size-bodySize,bytes.size-at);bytes.copyInto(target,bodySize,at,at+n);at+=n;bodySize+=n
                    if(bodySize==target.size){previous=serial;body=null;bodySize=0;headerSize=0;emit(HelperFrame(type,serial,target))}
                }
            }catch(failure:Exception){broken=true;throw failure}
        }
    }
}
