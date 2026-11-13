package dev.muntedcrocodile.filexplorer.remote

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.*
import com.hierynomus.protocol.transport.*
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smb.*
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.auth.NtlmAuthenticator
import com.hierynomus.smbj.common.SmbPath
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.event.SMBEventBus
import com.hierynomus.smbj.paths.PathResolver
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.TreeConnect
import com.hierynomus.smbj.share.StatusHandler
import com.hierynomus.smbj.transport.tcp.direct.DirectTcpTransport
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.slf4j.LoggerFactory
import org.slf4j.helpers.NOPLoggerFactory
import java.io.IOException
import java.net.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory

class SmbIoException(val failure: Failure) : IOException(failure.message)
internal fun smbReject(code: FailureCode, message: String): Nothing = throw SmbIoException(Failure(code, message))
internal fun smbUnsupported(message: String): Nothing = smbReject(FailureCode.UNSUPPORTED, message)
internal fun smbFailure(error: Exception, mutation: Boolean): Failure = when (error) {
    is SmbIoException -> error.failure
    is SMBApiException -> when (error.status) {
        NtStatus.STATUS_OBJECT_NAME_NOT_FOUND, NtStatus.STATUS_OBJECT_PATH_NOT_FOUND, NtStatus.STATUS_NO_SUCH_FILE ->
            Failure(FailureCode.NOT_FOUND, "SMB object not found")
        NtStatus.STATUS_LOGON_FAILURE, NtStatus.STATUS_ACCESS_DENIED, NtStatus.STATUS_ACCOUNT_DISABLED ->
            Failure(FailureCode.DENIED, "SMB account or access denied")
        NtStatus.STATUS_OBJECT_NAME_COLLISION -> Failure(FailureCode.CONFLICT, "SMB destination exists")
        NtStatus.STATUS_SHARING_VIOLATION -> Failure(FailureCode.CONFLICT, "SMB handle sharing conflict")
        NtStatus.STATUS_STOPPED_ON_SYMLINK, NtStatus.STATUS_PATH_NOT_COVERED,
        NtStatus.STATUS_NOT_SUPPORTED, NtStatus.STATUS_IO_REPARSE_TAG_NOT_HANDLED ->
            Failure(FailureCode.UNSUPPORTED, "SMB link, referral or operation is unsupported")
        else -> Failure(if (mutation) FailureCode.AMBIGUOUS_OUTCOME else FailureCode.IO, "SMB request failed")
    }
    is IllegalArgumentException -> Failure(FailureCode.INVALID_INPUT, "Invalid SMB argument")
    else -> Failure(if (mutation) FailureCode.AMBIGUOUS_OUTCOME else FailureCode.DISCONNECTED, "SMB connection or protected exchange failed")
}
internal suspend fun <T> smbOutcome(mutation: Boolean = false, action: suspend () -> T): Outcome<T> = try {
    currentCoroutineContext().ensureActive()
    Outcome.Success(action())
} catch (e: CancellationException) { throw e
} catch (e: Exception) { Outcome.Failed(smbFailure(e, mutation)) }

/** Every resolver invocation must retain the exact approved server AND share. Unlike SMBJ's
 * default SymlinkPathResolver this never interprets a server-supplied substitute pathname. */
internal class SmbScopeResolver(private val endpoint: RemoteEndpoint) : PathResolver {
    internal fun check(path: SmbPath) {
        if (path.hostname != endpoint.host || path.shareName != endpoint.share)
            smbReject(FailureCode.DENIED, "SMB referral outside the approved host/share refused")
    }
    override fun <T> resolve(session: Session, path: SmbPath, action: PathResolver.ResolveAction<T>): T {
        check(path)
        return PathResolver.LOCAL.resolve(session, path, action)
    }
    override fun <T> resolve(session: Session, response: SMB2Packet, path: SmbPath, action: PathResolver.ResolveAction<T>): T {
        check(path)
        return PathResolver.LOCAL.resolve(session, response, path, action)
    }
    override fun statusHandler(): StatusHandler = StatusHandler.SUCCESS
}

/** Covers both SocketFactory overloads and the unconnected Socket.connect API. No proxy,
 * alternate host/port or local-bind fallback. One TCP socket per owned connection. */
internal class SmbSocketFactory(private val endpoint: RemoteEndpoint, private val timeout: Int, private val owned: OwnedSmbSocket? = null) : SocketFactory(), AutoCloseable {
    internal val socket = owned ?: object : Socket(Proxy.NO_PROXY) {
        override fun connect(address: SocketAddress) = connect(address, timeout)
        override fun connect(address: SocketAddress, timeoutMillis: Int) {
            val inet = address as? InetSocketAddress
            if (inet == null || inet.hostString != endpoint.host || inet.port != endpoint.port)
                smbReject(FailureCode.DENIED, "SMB socket outside the approved endpoint refused")
            super.connect(address, timeoutMillis.coerceIn(1, timeout))
        }
    }
    override fun createSocket(): Socket = socket
    override fun createSocket(host: String, port: Int): Socket {
        if (host != endpoint.host || port != endpoint.port)
            smbReject(FailureCode.DENIED, "SMB socket outside the approved endpoint refused")
        socket.connect(InetSocketAddress(host, port), timeout)
        return socket
    }
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
        smbUnsupported("SMB local binding is unsupported")
    override fun createSocket(host: InetAddress, port: Int): Socket = smbUnsupported("SMB alternate address routing is unsupported")
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
        smbUnsupported("SMB local binding is unsupported")
    override fun close() { socket.close() }
}

/** Negotiated facts only; no credential/session key/handle values. */
data class SmbProtection(val dialect: String, val encryptionActive: Boolean, val authenticatedIntegrity: Boolean)

private class SmbOwnedMode(val state: SmbOwnedState, val reservation: SmbOwnedCustody.Reservation,
    val opening: SmbClientOpening? = null, val capture: ((SmbConnection)->Unit)? = null)
internal class SmbConnection private constructor(private val profile: SmbProfile, private val released: (SmbConnection) -> Unit,
    private val mode: SmbOwnedMode?) : AutoCloseable {
    constructor(profile: SmbProfile, released: (SmbConnection) -> Unit) : this(profile, released, null)
    init { mode?.reservation?.attach(this); mode?.opening?.captureClient(this); mode?.capture?.invoke(this) }
    companion object {
        fun owned(profile: SmbProfile, released: (SmbConnection) -> Unit, held: SmbOwnedCustody): SmbConnection {
            val reservation = held.reserve()
            val state = SmbOwnedState(held.socket(profile))
            try { return SmbConnection(profile, released, SmbOwnedMode(state, reservation)) }
            catch (failure: Throwable) { state.constructionFailed(reservation::retire); throw failure }
        }
        /** Explicit canonical constructor: caller retained actual opening/task BEFORE this
         * call. The original owned overload and public two-argument path stay unchanged. */
        fun owned(profile:SmbProfile,released:(SmbConnection)->Unit,held:SmbOwnedCustody,
            opening:SmbClientOpening,capture:(SmbConnection)->Unit):SmbConnection {
            val reservation=try{when(val admitted=held.reserveForOpening()){
                is SmbOwnedCustody.OpeningAdmission.Admitted->admitted.reservation
                SmbOwnedCustody.OpeningAdmission.Full->{opening.noAllocation();throw IOException("Owned SMB capacity retained")}
            }}catch(primary:Throwable){opening.seal();throw primary}
            if(!opening.begin()){
                // Actual constructor gate refused BEFORE socket/state/library work.
                // Release only the pure reservation just acquired by this invocation.
                try{reservation.retire();opening.noAllocation()}
                catch(primary:Throwable){opening.failed();opening.seal();throw primary}
                opening.seal();throw IOException("Actual SMB opening admission stopped")
            }
            var state:SmbOwnedState?=null
            try{
                val raw=held.socket(profile).also{opening.captureSocket(it)}
                val actualState=SmbOwnedState(raw).also{state=it;opening.captureState(it)}
                return SmbConnection(profile,released,SmbOwnedMode(actualState,reservation,opening,capture)).also{opening.returned(it)}
            }catch(primary:Throwable){
                opening.failed();state?.constructionFailed(reservation::retire)
                throw primary
            }finally{opening.seal()}
        }

    }
    fun closeDisposition(): SmbOwnedCloseDisposition = mode?.state?.disposition() ?: error("Legacy SMB has no owned retirement authority")
    suspend fun awaitLocalRetirement(): SmbOwnedCloseDisposition = mode?.state?.awaitRetirement() ?: error("Legacy SMB has no owned retirement authority")
    /** Negative lifetime only; same actual registered IO call, never admission authority. */
    internal fun ownedCallbackContext():kotlin.coroutines.CoroutineContext = mode?.state?.ownedCallbackContext()?:kotlin.coroutines.EmptyCoroutineContext
    private val closed = AtomicBoolean()
    val isClosed: Boolean get() = closed.get()
    private val requireEncryptedResponses = AtomicBoolean()
    private val sockets = SmbSocketFactory(profile.endpoint, profile.timeoutMillis, mode?.state?.socket)
    private val client: SMBClient
    private val config: SmbConfig
    private val bus = SMBEventBus()
    private var connection: Connection? = null
    lateinit var share: DiskShare
        private set
    lateinit var protection: SmbProtection
        private set
    init {
        // SMBJ has static SLF4J loggers, including NTLM token logging. Do not silently rely
        // on a future application logger's redaction or change its global configuration.
        if (LoggerFactory.getILoggerFactory() !is NOPLoggerFactory)
            smbUnsupported("SMB requires the reviewed no-op SLF4J configuration")
        config = SmbConfig.builder()
            .withDialects(SMB2Dialect.SMB_3_1_1, SMB2Dialect.SMB_3_0_2, SMB2Dialect.SMB_3_0)
            .withMultiProtocolNegotiate(false).withDfsEnabled(false).withDirectoryLeasingEnabled(false)
            .withSigningEnabled(true).withSigningRequired(true).withEncryptData(true)
            .withAuthenticators(NtlmAuthenticator.Factory())
            // Lightweight BC primitives, not a JCA provider registration or replacement.
            .withSecurityProvider(BCSecurityProvider()).withSocketFactory(sockets)
            .withBufferSize(65536).withTimeout(profile.timeoutMillis.toLong(), TimeUnit.MILLISECONDS)
            .withSoTimeout(profile.timeoutMillis.toLong(), TimeUnit.MILLISECONDS)
            .withTransportLayerFactory { handlers, cfg ->
                val receiver = object : PacketReceiver<SMBPacketData<*>> {
                    override fun handle(packet: SMBPacketData<*>) {
                        // SMBJ's signing policy alone can accept unsigned plaintext when the
                        // server requests session encryption. Enforce the stronger profile at
                        // the encrypted-envelope boundary; library still authenticates/decrypts.
                        if (requireEncryptedResponses.get() && packet !is SMB3EncryptedPacketData)
                            throw TransportException("SMB encrypted response required")
                        handlers.receiver.handle(packet)
                    }
                    override fun handleError(error: Throwable) = handlers.receiver.handleError(error)
                }
                val serializer = if (mode == null) handlers.serializer else object : PacketSerializer<SMBPacket<*, *>, SMBBuffer> {
                    override fun write(packet: SMBPacket<*, *>): SMBBuffer = try {
                        val actual = handlers.serializer.write(packet) as? SMBBuffer ?: throw IOException("Owned SMB serializer buffer type refused")
                        // Runs INSIDE DirectTcpTransport's actual write lock, before header buffering.
                        val count = actual.available(); val start = actual.rpos()
                        if (count !in 1..(1024 * 1024) || start < 0 || start > actual.array().size - count)
                            throw IOException("Owned SMB serialized packet bounds refused")
                        actual
                    } catch (failure: Throwable) { mode.state.socket.revokeOutput(); throw failure }
                }
                DirectTcpTransport<SMBPacketData<*>, SMBPacket<*, *>>(cfg.socketFactory, cfg.soTimeout,
                    PacketHandlers(serializer, receiver, handlers.packetFactory))
            }.build()
        client = SMBClient(config, bus)
        mode?.state?.configured(cleanup = {
            // NEVER run this on raw-close UNKNOWN. Attempt all actual local library resources.
            var failure: Throwable? = null
            try { connection?.close(true) } catch (error: Throwable) { failure = error }
            try { client.close() } catch (error: Throwable) { if (failure == null) failure = error }
            if (failure != null) throw IOException("Owned SMB library cleanup remains unconfirmed")
        }, release = { released(this); mode.reservation.retire() })
    }
    fun connect() {
        mode?.state?.requireCall()
        check(!closed.get())
        val c = client.connect(profile.endpoint.host, profile.endpoint.port)
        connection = c
        if (mode != null && mode.state.socket.outputRevoked()) smbReject(FailureCode.DISCONNECTED, "Owned SMB connection revoked")
        if (mode == null && closed.get()) { c.close(true); smbReject(FailureCode.DISCONNECTED, "SMB connection closed") }
        if (!c.negotiatedProtocol.dialect.isSmb3x || !c.connectionContext.supportsEncryption())
            smbReject(FailureCode.DENIED, "SMB3 encryption was not negotiated")
        val session = profile.credentials.acquire().use { credential ->
            val auth = AuthenticationContext(credential.username, credential.password, credential.domain)
            try { c.authenticate(auth) } finally { auth.password.fill('\u0000') }
        }
        if (session.isGuest || session.isAnonymous || session.sessionContext.signingKey == null ||
            !session.shouldEncryptData() || session.sessionContext.encryptionKey == null || session.sessionContext.decryptionKey == null)
            smbReject(FailureCode.DENIED, "SMB authenticated encryption was not established")
        requireEncryptedResponses.set(true)
        // Do not call Session.connectShare: its resolver is constructed internally and
        // includes SymlinkPathResolver even with DFS disabled. Build exactly one tree with
        // the library request/response API and never resolve/retry a referral response.
        val path = SmbPath(profile.endpoint.host, profile.endpoint.share)
        val resolver = SmbScopeResolver(profile.endpoint)
        resolver.check(path)
        val request = com.hierynomus.mssmb2.messages.SMB2TreeConnectRequest(c.negotiatedProtocol.dialect, path, session.sessionId)
        val response = session.send<com.hierynomus.mssmb2.messages.SMB2TreeConnectResponse>(request)
            .get(profile.timeoutMillis.toLong(), TimeUnit.MILLISECONDS)
        if (response.header.statusCode != NtStatus.STATUS_SUCCESS.value)
            throw SMBApiException(response.header, "SMB approved share connection refused")
        if (!response.isDiskShare || response.capabilities.contains(SMB2ShareCapabilities.SMB2_SHARE_CAP_DFS) ||
            response.capabilities.contains(SMB2ShareCapabilities.SMB2_SHARE_CAP_ASYMMETRIC))
            smbReject(FailureCode.DENIED, "SMB share is not an approved ordinary disk share")
        val tree = TreeConnect(response.header.treeId, path, session, response.capabilities, config,
            c.connectionContext, bus, response.maximalAccess, response.shareFlags)
        share = DiskShare(path, tree, resolver)
        protection = SmbProtection(c.negotiatedProtocol.dialect.name, true, true)
    }
    suspend fun <T> io(mutation: Boolean = false, action: () -> T): T = try {
        if (mode == null) blocking({ close() }) { if (closed.get()) smbReject(FailureCode.DISCONNECTED, "SMB connection closed"); action() }
        else mode.state.call(action)
    } catch (e: CancellationException) { throw e
    } catch (e: Exception) { throw SmbIoException(smbFailure(e, mutation)) }
    override fun close() {
        if (mode != null) { mode.state.close(); return }
        if (closed.compareAndSet(false, true)) {
            try { sockets.close() } finally {
                // Abort TCP first: never wait for LOGOFF/CLOSE on a cancelled/paused peer.
                runCatching { connection?.close(true) }
                runCatching { client.close() }
                released(this)
            }
        }
    }
}
