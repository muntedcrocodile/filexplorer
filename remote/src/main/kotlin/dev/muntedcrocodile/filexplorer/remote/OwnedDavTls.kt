package dev.muntedcrocodile.filexplorer.remote

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.*
import java.net.*
import java.nio.channels.SocketChannel
import javax.net.SocketFactory
import javax.net.ssl.*

/** Holds actual TLS delegate/factory before getters/handshake. Public close paths SIGNAL
 * only. Unknown raw close never calls actual TLS close (which may emit close_notify).
 */
internal class DavTlsCustody(val raw: OwnedDavSocket) {
    private val lock = Any()
    private val closing = Mutex()
    private var revoked = false
    private var active = 0
    private val settled = CompletableDeferred<Unit>()
    private var creationAttempted = false
    private var creationUnknown = false
    private var cleanupAttempted = false
    private var cleanupComplete = false
    private var cleanupFailed = false
    private var actual: SSLSocket? = null
    init { raw.captureCloseObserver(::revokeAdmission) }
    private fun revokeAdmission() = synchronized(lock) { revoked = true; if (active == 0) settled.complete(Unit); Unit }
    fun revoked() = synchronized(lock) { revoked }
    fun actualCalls() = synchronized(lock) { active }
    fun cleanupComplete() = synchronized(lock) { cleanupComplete }
    fun failed() = synchronized(lock) { creationUnknown || cleanupFailed || raw.rawCloseState() == OwnedDavSocket.RawClose.FAILED }
    /** Nonthrowing and nonblocking: revoke before even registering the raw close task. */
    fun signalClose() {
        revokeAdmission()
        raw.revokeOutput(); raw.close()
    }
    fun <T> call(action: () -> T): T {
        synchronized(lock) { if (revoked || raw.outputRevoked()) throw IOException("Owned DAV TLS admission revoked"); active++ }
        try { return action() } catch (error: Throwable) { signalClose(); throw error }
        finally { synchronized(lock) { active--; if (revoked && active == 0) settled.complete(Unit) } }
    }
    fun create(factory: SSLSocketFactory, host: String, port: Int): SSLSocket = call {
        synchronized(lock) { check(!creationAttempted); creationAttempted = true }
        try {
            val value = factory.createSocket(raw, host, port, true)
            if (value !is SSLSocket) {
                // Retain incompatible return without adopting its unknown transport for cleanup.
                synchronized(lock) { incompatible = value; creationUnknown = true }
                throw IOException("Owned DAV factory did not return a public TLS socket")
            }
            synchronized(lock) { actual = value } // BEFORE any socket getter/handshake/wrapper return.
            OwnedDavTls(value, this)
        } catch (failure: Throwable) { synchronized(lock) { creationUnknown = actual == null }; throw failure }
    }
    private var incompatible: Socket? = null
    suspend fun awaitTlsCleanup(): Boolean = withContext(NonCancellable + Dispatchers.IO) { closing.withLock {
        signalClose()
        val rawState = raw.awaitRawClose()
        settled.await()
        if (rawState != OwnedDavSocket.RawClose.CONFIRMED) return@withLock false
        val toClose = synchronized(lock) {
            if (cleanupAttempted) null else { cleanupAttempted = true; actual }
        }
        if (toClose != null) try { toClose.close(); synchronized(lock) { cleanupComplete = true } }
        catch (_: Throwable) { synchronized(lock) { cleanupFailed = true } }
        else synchronized(lock) { if (!creationAttempted) cleanupComplete = true }
        synchronized(lock) { cleanupComplete && !creationUnknown && !cleanupFailed }
    } }
}

internal class OwnedDavSocketFactory(private val raw: OwnedDavSocket) : SocketFactory() {
    private var issued = false
    @Synchronized override fun createSocket(): Socket {
        if (issued || raw.outputRevoked()) throw IOException("Owned DAV permits one raw candidate only")
        issued = true; return raw
    }
    override fun createSocket(host: String, port: Int): Socket = throw IOException("Owned DAV connected factory overload refused")
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = throw IOException("Owned DAV local bind refused")
    override fun createSocket(host: InetAddress, port: Int): Socket = throw IOException("Owned DAV alternate address refused")
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = throw IOException("Owned DAV local bind refused")
}
internal class OwnedDavTlsFactory(private val factory: SSLSocketFactory, private val owner: DavTlsCustody,
    private val host: String, private val port: Int) : SSLSocketFactory() {
    override fun getDefaultCipherSuites(): Array<String> = factory.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = factory.supportedCipherSuites
    override fun createSocket(socket: Socket, host: String, port: Int, autoClose: Boolean): Socket {
        if (socket !== owner.raw || host != this.host || port != this.port || !autoClose)
            throw IOException("Owned DAV exact layered TLS scope refused")
        return owner.create(factory, host, port)
    }
    override fun createSocket(): Socket = throw IOException("Owned DAV unlayered TLS refused")
    override fun createSocket(host: String, port: Int): Socket = throw IOException("Owned DAV unlayered TLS refused")
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = throw IOException("Owned DAV TLS bind refused")
    override fun createSocket(host: InetAddress, port: Int): Socket = throw IOException("Owned DAV alternate TLS address refused")
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = throw IOException("Owned DAV TLS bind refused")
}

/** Every public close-capable path converges on owner.signalClose; no delegate stream/
 * channel escapes. Counts actual calls through TLS, not wire bytes/provider-native writes.
 */
internal class OwnedDavTls(private val actual: SSLSocket, private val owner: DavTlsCustody) : SSLSocket() {
    private val streams = Any()
    private var input: InputStream? = null
    private var output: OutputStream? = null
    override fun getInputStream(): InputStream = synchronized(streams) {
        input ?: owner.call { actual.inputStream }.let { stream -> object : InputStream() {
            override fun read() = owner.call { stream.read() }
            override fun read(bytes: ByteArray, offset: Int, length: Int) = owner.call { stream.read(bytes, offset, length) }
            override fun skip(count: Long) = owner.call { stream.skip(count) }
            override fun available() = owner.call { stream.available() }
            override fun close() = owner.signalClose()
        }.also { input = it } }
    }
    override fun getOutputStream(): OutputStream = synchronized(streams) {
        output ?: owner.call { actual.outputStream }.let { stream -> object : OutputStream() {
            override fun write(value: Int) = owner.call { stream.write(value) }
            override fun write(bytes: ByteArray, offset: Int, length: Int) = owner.call { stream.write(bytes, offset, length) }
            override fun flush() = owner.call { stream.flush() }
            override fun close() = owner.signalClose()
        }.also { output = it } }
    }
    override fun close() = owner.signalClose()
    override fun shutdownInput() = owner.signalClose()
    override fun shutdownOutput() = owner.signalClose()
    override fun getChannel(): SocketChannel? = null // Never expose a close-capable delegate channel.
    override fun connect(address: SocketAddress) { throw IOException("Owned DAV TLS reconnect refused") }
    override fun connect(address: SocketAddress, timeout: Int) { throw IOException("Owned DAV TLS reconnect refused") }
    override fun bind(address: SocketAddress?) { throw IOException("Owned DAV TLS bind refused") }
    override fun startHandshake() = owner.call { actual.startHandshake() }
    override fun getSession(): SSLSession = owner.call { actual.session }
    override fun getHandshakeSession(): SSLSession? = owner.call { actual.handshakeSession }
    override fun getSupportedCipherSuites() = owner.call { actual.supportedCipherSuites }
    override fun getEnabledCipherSuites() = owner.call { actual.enabledCipherSuites }
    override fun setEnabledCipherSuites(suites: Array<String>) = owner.call { actual.enabledCipherSuites = suites }
    override fun getSupportedProtocols() = owner.call { actual.supportedProtocols }
    override fun getEnabledProtocols() = owner.call { actual.enabledProtocols }
    override fun setEnabledProtocols(protocols: Array<String>) = owner.call { actual.enabledProtocols = protocols }
    override fun addHandshakeCompletedListener(listener: HandshakeCompletedListener) { throw UnsupportedOperationException("Owned DAV asynchronous TLS listeners unavailable") }
    override fun removeHandshakeCompletedListener(listener: HandshakeCompletedListener) { throw UnsupportedOperationException("Owned DAV asynchronous TLS listeners unavailable") }
    override fun setUseClientMode(mode: Boolean) = owner.call { actual.useClientMode = mode }
    override fun getUseClientMode() = owner.call { actual.useClientMode }
    override fun setNeedClientAuth(need: Boolean) = owner.call { actual.needClientAuth = need }
    override fun getNeedClientAuth() = owner.call { actual.needClientAuth }
    override fun setWantClientAuth(want: Boolean) = owner.call { actual.wantClientAuth = want }
    override fun getWantClientAuth() = owner.call { actual.wantClientAuth }
    override fun setEnableSessionCreation(flag: Boolean) = owner.call { actual.enableSessionCreation = flag }
    override fun getEnableSessionCreation() = owner.call { actual.enableSessionCreation }
    override fun getSSLParameters(): SSLParameters = owner.call { actual.sslParameters }
    override fun setSSLParameters(parameters: SSLParameters) = owner.call { actual.sslParameters = parameters }
    override fun getApplicationProtocol(): String? = owner.call { actual.applicationProtocol }
    override fun getHandshakeApplicationProtocol(): String? = owner.call { actual.handshakeApplicationProtocol }
    override fun setHandshakeApplicationProtocolSelector(selector: java.util.function.BiFunction<SSLSocket, List<String>, String>?) { throw UnsupportedOperationException("Owned DAV TLS selector callbacks unavailable") }
    override fun getHandshakeApplicationProtocolSelector(): java.util.function.BiFunction<SSLSocket, List<String>, String>? = owner.call { if (actual.handshakeApplicationProtocolSelector != null) throw UnsupportedOperationException("Owned DAV preconfigured TLS selector unavailable"); null }
    override fun getInetAddress(): InetAddress? = actual.inetAddress
    override fun getLocalAddress(): InetAddress = actual.localAddress
    override fun getPort() = actual.port
    override fun getLocalPort() = actual.localPort
    override fun getRemoteSocketAddress(): SocketAddress? = actual.remoteSocketAddress
    override fun getLocalSocketAddress(): SocketAddress? = actual.localSocketAddress
    override fun isConnected() = actual.isConnected
    override fun isBound() = actual.isBound
    override fun isClosed() = owner.revoked() // Admission state ONLY, never retirement authority.
    override fun isInputShutdown() = owner.revoked()
    override fun isOutputShutdown() = owner.revoked()
    override fun setSoTimeout(timeout: Int) = owner.call { actual.soTimeout = timeout }
    override fun getSoTimeout() = owner.call { actual.soTimeout }
    override fun setTcpNoDelay(on: Boolean) = owner.call { actual.tcpNoDelay = on }
    override fun getTcpNoDelay() = owner.call { actual.tcpNoDelay }
    override fun setKeepAlive(on: Boolean) = owner.call { actual.keepAlive = on }
    override fun getKeepAlive() = owner.call { actual.keepAlive }
    override fun setSoLinger(on: Boolean, linger: Int) = owner.call { actual.setSoLinger(on, linger) }
    override fun getSoLinger() = owner.call { actual.soLinger }
    override fun setSendBufferSize(size: Int) = owner.call { actual.sendBufferSize = size }
    override fun getSendBufferSize() = owner.call { actual.sendBufferSize }
    override fun setReceiveBufferSize(size: Int) = owner.call { actual.receiveBufferSize = size }
    override fun getReceiveBufferSize() = owner.call { actual.receiveBufferSize }
    override fun setReuseAddress(on: Boolean) = owner.call { actual.reuseAddress = on }
    override fun getReuseAddress() = owner.call { actual.reuseAddress }
    override fun setOOBInline(on: Boolean) = owner.call { actual.oobInline = on }
    override fun getOOBInline() = owner.call { actual.oobInline }
    override fun setTrafficClass(value: Int) = owner.call { actual.trafficClass = value }
    override fun getTrafficClass() = owner.call { actual.trafficClass }
    // Inheriting Socket's generic option methods would address the wrapper's own socket
    // implementation, potentially allocating a second untracked descriptor. Never return
    // the delegate from fluent setters; it would bypass every admission/close wrapper.
    override fun <T : Any?> setOption(name: SocketOption<T>, value: T): Socket = owner.call {
        actual.setOption(name, value); this
    }
    override fun <T : Any?> getOption(name: SocketOption<T>): T = owner.call { actual.getOption(name) }
    override fun supportedOptions(): Set<SocketOption<*>> = owner.call { actual.supportedOptions() }
    override fun sendUrgentData(value: Int) { throw IOException("Owned DAV TLS urgent data refused") }
    override fun setPerformancePreferences(connectionTime: Int, latency: Int, bandwidth: Int) = owner.call { actual.setPerformancePreferences(connectionTime, latency, bandwidth) }
}
