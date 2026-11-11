// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import java.io.IOException
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** A native Socket, not a partially delegated Socket wrapper. Production creates this exact
 * type. Protected native-boundary hooks let module tests inject actual before/after-close
 * faults; no public force-close/retry or raw output escape is provided.
 *
 * Revocation is an atomic admission boundary, never a network-write lock. A raw call admitted
 * before revocation may already be in progress; its outcome remains UNKNOWN. Every later
 * write/flush admission fails, including SSHJ's own peer/channel/disconnect cleanup. */
internal open class OwnedSshSocket : Socket() {
    enum class RawClose { UNATTEMPTED, IN_PROGRESS, CONFIRMED, FAILED }
    private val revoked=AtomicBoolean()
    private val retirement=AtomicReference(RawClose.UNATTEMPTED)
    private val streamInit=Any()
    @Volatile private var output:OutputStream?=null

    fun revokeOutput() {revoked.set(true)}
    fun outputRevoked()=revoked.get()
    fun rawCloseState():RawClose=retirement.get()
    fun rawCloseConfirmed()=retirement.get()==RawClose.CONFIRMED
    private fun admitOutput() {if(revoked.get())throw IOException("Owned SSH output irrevocably revoked")}

    final override fun getOutputStream():OutputStream {
        admitOutput()
        return output ?: synchronized(streamInit) {
            admitOutput()
            output ?: run {
                val raw=nativeOutputStream()
                object:OutputStream() {
                    override fun write(value:Int) {admitOutput();try {raw.write(value)} catch(failure:IOException){revokeOutput();throw failure}}
                    override fun write(bytes:ByteArray,offset:Int,length:Int) {
                        require(offset>=0 && length>=0 && offset<=bytes.size-length && length<=MAX_ENCRYPTED_WRITE) {"Bounded SSH socket write required"}
                        admitOutput();try {raw.write(bytes,offset,length)} catch(failure:IOException){revokeOutput();throw failure}
                    }
                    override fun flush() {admitOutput();try {raw.flush()} catch(failure:IOException){revokeOutput();throw failure}}
                    // Never call raw.close(): that can flush or bypass recorded retirement.
                    override fun close() {this@OwnedSshSocket.close()}
                }.also {output=it}
            }
        }
    }
    /** At most ONE native close attempt. Neither isClosed nor a later no-op is evidence.
     * Failure (even after super.close actually retired the socket) is irrevocably uncertain. */
    @Throws(IOException::class)
    final override fun close() {
        revokeOutput() // also covers library-originated close, before any close-state/IO wait
        if(!retirement.compareAndSet(RawClose.UNATTEMPTED,RawClose.IN_PROGRESS)) {
            if(retirement.get()==RawClose.CONFIRMED)return
            throw IOException("Owned SSH socket close remains unconfirmed; no raw retry")
        }
        try {closeNativeSocket();retirement.set(RawClose.CONFIRMED)}
        catch(failure:Throwable) {retirement.set(RawClose.FAILED);throw failure}
    }
    protected open fun nativeOutputStream():OutputStream=super.getOutputStream()
    protected open fun closeNativeSocket() {super.close()}
    companion object {
        // Bounded encrypted packet admission; larger requests refuse, never split/replay.
        const val MAX_ENCRYPTED_WRITE=256*1024
    }
}
