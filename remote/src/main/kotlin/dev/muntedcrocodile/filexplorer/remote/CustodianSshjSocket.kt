// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import java.io.IOException
import java.io.InputStream

/** NEW custodian selection only. SSHJ finishOff closes both streams itself.
 * Route input-stream close through the SAME recorded raw closer, independent of
 * platform SocketInputStream implementation details. No direct raw stream escape
 * or close; old OwnedSshSocket/raw/SFTP behavior is untouched. */
internal open class CustodianSshjSocket:OwnedSshSocket() {
    private val inputInit=Any()
    @Volatile private var input:InputStream?=null
    final override fun getInputStream():InputStream {
        if(rawCloseState()!=RawClose.UNATTEMPTED)throw IOException("Custodian socket input retired")
        return input?:synchronized(inputInit){
            if(rawCloseState()!=RawClose.UNATTEMPTED)throw IOException("Custodian socket input retired")
            input?:run {
                val raw=nativeInputStream()
                object:InputStream(){
                    override fun read()=raw.read()
                    override fun read(bytes:ByteArray,offset:Int,length:Int)=raw.read(bytes,offset,length)
                    override fun skip(count:Long)=raw.skip(count)
                    override fun available()=raw.available()
                    override fun close(){this@CustodianSshjSocket.close()}
                }.also{input=it}
            }
        }
    }
    protected open fun nativeInputStream():InputStream=super.getInputStream()
}
