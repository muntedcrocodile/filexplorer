// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicInteger

/** Real private FileChannel at the input boundary + actual unconnected native
 * Socket close. No network, platform SocketInputStream or authenticated SSH proof. */
class CustodianSshjSocketTest {
    @Test fun inputLibraryCloseUsesSameRawCloserAndNeverRawStreamCloseEvenAfterFailure(){
        for(failAfterClose in listOf(false,true)){
            val path=Files.createTempFile("fx-custodian-input-",".bin")
            Files.write(path,byteArrayOf(4,5,6))
            FileChannel.open(path,StandardOpenOption.READ).use{channel->
                val stream=Channels.newInputStream(channel);val directCloses=AtomicInteger();val rawCloses=AtomicInteger()
                val socket=object:CustodianSshjSocket(){
                    override fun nativeInputStream()=object:InputStream(){
                        override fun read()=stream.read()
                        override fun read(bytes:ByteArray,offset:Int,length:Int)=stream.read(bytes,offset,length)
                        override fun close(){directCloses.incrementAndGet();stream.close()}
                    }
                    override fun closeNativeSocket(){rawCloses.incrementAndGet();super.closeNativeSocket();if(failAfterClose)throw IOException("fixture-post-close")}
                }
                val input=socket.getInputStream();assertSame(input,socket.getInputStream())
                assertEquals(4,input.read());val rest=ByteArray(2);assertEquals(2,input.read(rest));assertArrayEquals(byteArrayOf(5,6),rest)
                try{input.close();assertFalse(failAfterClose)}catch(_:IOException){assertTrue(failAfterClose)}
                assertTrue(socket.outputRevoked());assertEquals(1,rawCloses.get());assertEquals(0,directCloses.get());assertTrue(channel.isOpen)
                repeat(2){try{input.close();assertFalse(failAfterClose)}catch(_:IOException){assertTrue(failAfterClose)}}
                assertEquals(1,rawCloses.get());assertEquals(0,directCloses.get())
                assertEquals(if(failAfterClose)OwnedSshSocket.RawClose.FAILED else OwnedSshSocket.RawClose.CONFIRMED,socket.rawCloseState())
                try{socket.getInputStream();fail("Input getter after raw retirement admitted") }catch(_:IOException){}
            }
            Files.delete(path) // explicit fixture file teardown, not socket evidence
        }
    }
}
