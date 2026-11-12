// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.ssh

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer

class HelperWireTest {
    private fun frame(type:Int=HelperWire.DATA,size:Int=3,serial:Long=1)=ByteBuffer.allocate(20+maxOf(0,minOf(size,3))).putInt(0x46584831).putShort(1).putShort(type.toShort()).putInt(size).putLong(serial).apply{while(hasRemaining())put(65)}.array()
    @Test fun fragmentedFramesHaveExactTypeAndSerialWithoutControlFromData(){
        val d=HelperWire.Decoder();val events=mutableListOf<HelperFrame>();val bytes=frame()+frame(HelperWire.DATA,3,2)
        bytes.forEach{d.accept(byteArrayOf(it)){events.add(it)}}
        assertEquals(listOf(1L,2L),events.map{it.serial});assertEquals(listOf(HelperWire.DATA,HelperWire.DATA),events.map{it.type})
        assertEquals(3,d.largestBody)
    }
    @Test fun oversizedUnsignedUnknownReorderedAndPartialFramesPoisonBeforeAllocation(){
        for(bytes in listOf(frame(size=-1),frame(size=0x40000000),frame(type=999),frame(serial=2))){
            val d=HelperWire.Decoder()
            try{d.accept(bytes){};fail("Header")}catch(_:IOException){}
            assertEquals(0,d.largestBody)
            try{d.accept(frame()){};fail("No resync")}catch(_:IOException){}
        }
        val d=HelperWire.Decoder();d.accept(frame().copyOfRange(0,21)){}
        try{d.eof();fail("Partial")}catch(_:IOException){}
    }
    @Test fun outboundForbidsFixtureFlagsEmptyInputAndUnknownType(){
        for(action in listOf<()->Unit>(
            {HelperWire.encode(7,1,ByteArray(32))},
            {HelperWire.encode(HelperWire.HELLO,1,ByteArray(36).also{it[35]=1})},
            {HelperWire.encode(HelperWire.INPUT,1,ByteArray(40))}
        ))try{action();fail("Forbidden")}catch(_:IllegalArgumentException){}
        assertEquals(56,HelperWire.encode(HelperWire.HELLO,1,ByteArray(36)).size)
    }
}
