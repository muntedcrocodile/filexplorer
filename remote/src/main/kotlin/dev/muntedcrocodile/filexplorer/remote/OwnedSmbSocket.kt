package dev.muntedcrocodile.filexplorer.remote

import kotlinx.coroutines.CompletableDeferred
import java.io.InputStream
import java.io.OutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.atomic.AtomicReference

/** Actual SMB socket. Revocation stops future write/flush admission, including leased
 * streams. A call admitted earlier remains UNKNOWN until its actual completion. */
internal open class OwnedSmbSocket(private val host: String, private val port: Int,
    private val timeout: Int) : Socket(java.net.Proxy.NO_PROXY) {
    enum class RawClose { UNATTEMPTED, IN_PROGRESS, CONFIRMED, FAILED }
    private val retirement = AtomicReference(RawClose.UNATTEMPTED)
    private val lock = Any()
    private var revoked = false
    private var nativeWrites = 0
    private val writesSettled = CompletableDeferred<Unit>()
    private val streams = Any()
    private var output: OutputStream? = null
    private var input: InputStream? = null
    fun revokeOutput() = synchronized(lock) { revoked = true; if (nativeWrites == 0) writesSettled.complete(Unit); Unit }
    fun outputRevoked() = synchronized(lock) { revoked }
    fun nativeOutputCalls() = synchronized(lock) { nativeWrites }
    fun rawCloseState() = retirement.get()
    suspend fun awaitNativeOutputSettlement() { writesSettled.await() }
    private fun <T> outputCall(action: () -> T): T {
        synchronized(lock) { if (revoked) throw IOException("Owned SMB output revoked"); nativeWrites++ }
        try { return action() }
        catch (error: Throwable) { revokeOutput(); throw error }
        finally { synchronized(lock) { nativeWrites--; if (revoked && nativeWrites == 0) writesSettled.complete(Unit) } }
    }
    override fun connect(address: SocketAddress) = connect(address, timeout)
    override fun connect(address: SocketAddress, timeout: Int) {
        val actual = address as? InetSocketAddress ?: throw IOException("SMB endpoint type refused")
        if (actual.hostString != host || actual.port != port || outputRevoked()) throw IOException("SMB endpoint/closed scope refused")
        super.connect(address, timeout.coerceIn(1, this.timeout))
    }
    final override fun getOutputStream(): OutputStream = synchronized(streams) {
        if (outputRevoked()) throw IOException("Owned SMB output revoked")
        output ?: nativeOutputStream().let { raw -> object : OutputStream() {
            override fun write(value: Int) { outputCall { raw.write(value) } }
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                try { checkBounds(bytes, offset, length) } catch (failure: Throwable) { revokeOutput(); throw failure }
                if (length > MAX_NATIVE_WRITE) { revokeOutput(); throw IOException("Owned SMB native write exceeds bound") }
                outputCall { raw.write(bytes, offset, length) }
            }
            override fun flush() { outputCall { raw.flush() } }
            override fun close() { this@OwnedSmbSocket.close() } // Never close/flush raw stream.
        }.also { output = it } }
    }
    final override fun getInputStream(): InputStream = synchronized(streams) {
        input ?: nativeInputStream().let { raw -> object : InputStream() {
            override fun read() = raw.read()
            override fun read(bytes: ByteArray, offset: Int, length: Int) = raw.read(bytes, offset, length)
            override fun available() = raw.available()
            override fun close() { this@OwnedSmbSocket.close() } // Record library-originated socket close too.
        }.also { input = it } }
    }
    final override fun close() {
        revokeOutput()
        if (!retirement.compareAndSet(RawClose.UNATTEMPTED, RawClose.IN_PROGRESS)) {
            if (retirement.get() == RawClose.CONFIRMED) return
            throw IOException("Owned SMB raw close remains unconfirmed; no retry")
        }
        try { closeNativeSocket(); retirement.set(RawClose.CONFIRMED) }
        catch (error: Throwable) { retirement.set(RawClose.FAILED); throw error }
    }
    protected open fun nativeOutputStream(): OutputStream = super.getOutputStream()
    protected open fun nativeInputStream(): InputStream = super.getInputStream()
    protected open fun closeNativeSocket() = super.close()
    companion object { const val MAX_NATIVE_WRITE = 256 * 1024 }
}
