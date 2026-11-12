package dev.muntedcrocodile.filexplorer.remote

import kotlinx.coroutines.*
import java.io.InputStream
import java.io.OutputStream
import java.io.IOException
import java.net.*

/** Actual raw DAV socket. Public close only signals an owned IO task; its return is NOT
 * confirmation. TLS providers can bypass Java raw streams: their work is counted separately.
 */
internal open class OwnedDavSocket(private val host: String, private val port: Int, private val timeout: Int) : Socket(Proxy.NO_PROXY) {
    enum class RawClose { UNATTEMPTED, IN_PROGRESS, CONFIRMED, FAILED }
    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var revoked = false
    private var state = RawClose.UNATTEMPTED
    private var task: Deferred<Unit>? = null
    private var outputCalls = 0
    private val outputSettled = CompletableDeferred<Unit>()
    private var output: OutputStream? = null
    private var input: InputStream? = null
    @Volatile private var closeObserver: (() -> Unit)? = null
    @Volatile private var observerFailed = false
    fun captureCloseObserver(observer: () -> Unit) {
        val already = synchronized(lock) { check(closeObserver == null); closeObserver = observer; revoked }
        if (already) observer()
    }
    private val streams = Any()
    fun rawCloseState() = synchronized(lock) { state }
    fun nativeOutputCalls() = synchronized(lock) { outputCalls }
    fun outputRevoked() = synchronized(lock) { revoked }
    fun revokeOutput() = synchronized(lock) { revoked = true; if (outputCalls == 0) outputSettled.complete(Unit); Unit }
    private fun <T> outputCall(action: () -> T): T {
        synchronized(lock) { if (revoked) throw IOException("Owned DAV raw output revoked"); outputCalls++ }
        try { return action() } catch (failure: Throwable) { close(); throw failure }
        finally { synchronized(lock) { outputCalls--; if (revoked && outputCalls == 0) outputSettled.complete(Unit) } }
    }
    override fun bind(address: SocketAddress?) { throw IOException("Owned DAV local bind refused") }
    override fun sendUrgentData(value: Int) { throw IOException("Owned DAV urgent data refused") }
    override fun connect(address: SocketAddress) = connect(address, timeout)
    override fun connect(address: SocketAddress, timeout: Int) {
        val actual = address as? InetSocketAddress ?: throw IOException("DAV endpoint type refused")
        if (actual.hostString != host || actual.port != port || outputRevoked()) throw IOException("Owned DAV endpoint/closed scope refused")
        super.connect(address, timeout.coerceIn(1, this.timeout))
    }
    final override fun close() {
        // Raw close can originate inside OkHttp timeout/cancel, not only its TLS wrapper.
        try { closeObserver?.invoke() } catch (_: Throwable) { observerFailed = true }
        revokeOutput()
        val active = synchronized(lock) {
            if (state != RawClose.UNATTEMPTED) null else {
                state = RawClose.IN_PROGRESS
                scope.async(start = CoroutineStart.LAZY) {
                    try { closeNativeSocket(); synchronized(lock) { state = if (observerFailed) RawClose.FAILED else RawClose.CONFIRMED } }
                    catch (_: Throwable) { synchronized(lock) { state = RawClose.FAILED } }
                }.also { task = it }
            }
        }
        active?.start()
    }
    suspend fun awaitRawClose(): RawClose = withContext(NonCancellable) {
        close(); synchronized(lock) { task }!!.join(); outputSettled.await(); scope.cancel(); rawCloseState()
    }
    final override fun shutdownInput() { close() }
    final override fun shutdownOutput() { close() }
    final override fun getOutputStream(): OutputStream = synchronized(streams) {
        if (outputRevoked()) throw IOException("Owned DAV raw output revoked")
        output ?: nativeOutputStream().let { actual -> object : OutputStream() {
            override fun write(value: Int) { outputCall { actual.write(value) } }
            override fun write(bytes: ByteArray, offset: Int, length: Int) { checkBounds(bytes, offset, length); outputCall { actual.write(bytes, offset, length) } }
            override fun flush() { outputCall { actual.flush() } }
            override fun close() { this@OwnedDavSocket.close() }
        }.also { output = it } }
    }
    final override fun getInputStream(): InputStream = synchronized(streams) {
        input ?: nativeInputStream().let { actual -> object : InputStream() {
            override fun read() = actual.read()
            override fun read(bytes: ByteArray, offset: Int, length: Int) = actual.read(bytes, offset, length)
            override fun available() = actual.available()
            override fun close() { this@OwnedDavSocket.close() }
        }.also { input = it } }
    }
    protected open fun closeNativeSocket() = super.close()
    protected open fun nativeOutputStream(): OutputStream = super.getOutputStream()
    protected open fun nativeInputStream(): InputStream = super.getInputStream()
}
