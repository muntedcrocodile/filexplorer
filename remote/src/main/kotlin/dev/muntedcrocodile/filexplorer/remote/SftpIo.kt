package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import net.schmizz.sshj.DefaultSecurityProviderConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.LoggerFactory
import net.schmizz.sshj.sftp.*
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import org.slf4j.helpers.NOPLogger
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.PublicKey
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resumeWithException

/** Safe typed stream failure. No library exception/cause (which can include remote text). */
class SftpIoException(val failure: Failure) : IOException(failure.message)
internal fun reject(code: FailureCode, message: String): Nothing = throw SftpIoException(Failure(code, message))
internal fun unsupported(message: String): Nothing = reject(FailureCode.UNSUPPORTED, message)
internal fun checkBounds(buffer: ByteArray, offset: Int, length: Int) {
    require(offset >= 0 && length >= 0 && offset <= buffer.size - length) { "Invalid buffer range" }
}
internal fun safeFailure(error: Exception, mutation: Boolean): Failure = when (error) {
    is SftpIoException -> error.failure
    is SFTPException -> when (error.statusCode) {
        Response.StatusCode.NO_SUCH_FILE -> Failure(FailureCode.NOT_FOUND, "SFTP object not found")
        Response.StatusCode.PERMISSION_DENIED -> Failure(FailureCode.DENIED, "SFTP access denied")
        Response.StatusCode.OP_UNSUPPORTED -> Failure(FailureCode.UNSUPPORTED, "SFTP operation unsupported")
        Response.StatusCode.FILE_ALREADY_EXISTS -> Failure(FailureCode.CONFLICT, "SFTP destination exists")
        else -> Failure(if (mutation) FailureCode.AMBIGUOUS_OUTCOME else FailureCode.IO, "SFTP request failed")
    }
    is IllegalArgumentException -> Failure(FailureCode.INVALID_INPUT, "Invalid SFTP argument")
    else -> Failure(if (mutation) FailureCode.AMBIGUOUS_OUTCOME else FailureCode.DISCONNECTED, "SFTP connection failed")
}
internal suspend fun <T> outcome(location: Location?, mutation: Boolean = false, action: suspend () -> T): Outcome<T> = try {
    currentCoroutineContext().ensureActive()
    Outcome.Success(action())
} catch (e: CancellationException) { throw e
} catch (e: Exception) { Outcome.Failed(safeFailure(e, mutation).copy(location = location)) }

/** Close socket immediately on cancellation, including while connecting/authenticating.
 * If cancellation wins resource delivery, release that resource too. */
internal suspend fun <T> blocking(cancel: () -> Unit, action: () -> T): T = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { runCatching(cancel) }
    Dispatchers.IO.dispatch(EmptyCoroutineContext, Runnable {
        if (!continuation.isActive) return@Runnable
        try {
            continuation.resume(action()) { _, lost, _ -> (lost as? AutoCloseable)?.let { runCatching { it.close() } } }
        } catch (e: Exception) { continuation.resumeWithException(e) }
    })
}

/** Internal observation seam, fixed no-op in production. Never an admission issuer. */
internal fun interface SftpOpeningHook {
    fun captured(actual: SftpConnection, state: SftpOwnedState, socket: OwnedSshSocket)
    /** Internal scripted boundary only; canonical App admission must require NONE. */
    fun ownedSsh(config:DefaultSecurityProviderConfig):SSHClient = SSHClient(config)
    companion object { val NONE = SftpOpeningHook { _, _, _ -> } }
}

/** Null is deliberately the original legacy branch, never owned/witness authority. */
private sealed class OwnedSftpMode(val state: SftpOwnedState) {
    class OwnedIo(val custody: SftpOwnedCustody.Reservation, state: SftpOwnedState,
        val opening: SftpClientOpening? = null, val capture: ((SftpConnection) -> Unit)? = null,
        val hook: SftpOpeningHook = SftpOpeningHook.NONE) : OwnedSftpMode(state)
    class WitnessedOwned(val required: SftpNamespaceOwner.Required,
        val custody: SftpOwnedCustody.Reservation, state: SftpOwnedState,
        val opening: SftpClientOpening, val capture: (SftpConnection) -> Unit,
        val hook: SftpOpeningHook) : OwnedSftpMode(state)
    class Witnessed(val required: SftpNamespaceOwner.Required, state: SftpOwnedState) : OwnedSftpMode(state)
}

internal class SftpConnection private constructor(private val profile: SftpProfile, private val released: (SftpConnection) -> Unit,
                                                private val mode: OwnedSftpMode?) : AutoCloseable {
    constructor(profile:SftpProfile,released:(SftpConnection)->Unit):this(profile,released,null)
    companion object {
        /** held must outlive every call/close waiter. No witness, mapping or file authority. */
        internal fun owned(profile:SftpProfile,released:(SftpConnection)->Unit,held:SftpOwnedCustody):SftpConnection {
            val reservation=held.reserve() // BEFORE socket/connection/SSHJ allocation
            val state=try { SftpOwnedState(held.socket()) } catch(failure:Exception) { reservation.retire();throw failure }
            try { return SftpConnection(profile,released,OwnedSftpMode.OwnedIo(reservation,state)) }
            catch(failure:Exception) { state.constructionFailed(reservation::held,reservation::retire);throw failure }
        }
        /** Central allocator's already-reserved actual opening, not another allocator.
         * Partial construction is HELD even when old state cleanup reports retired. */
        internal fun owned(profile: SftpProfile, released: (SftpConnection) -> Unit,
            held: SftpOwnedCustody, opening: SftpClientOpening,
            capture: (SftpConnection) -> Unit, hook: SftpOpeningHook = SftpOpeningHook.NONE): SftpConnection {
            val reservation = when (val admitted = held.reserveForOpening()) {
                is SftpOwnedCustody.OpeningAdmission.Admitted -> admitted.reservation
                SftpOwnedCustody.OpeningAdmission.Full -> {
                    opening.requestClose() // typed definite no socket/library allocation stage
                    throw IOException("Owned SFTP custody capacity")
                }
            }
            try { opening.beginAcquisition() } catch (primary: Throwable) {
                reservation.retire() // actual pure reservation only, no allocator invoked
                throw primary
            }
            var state: SftpOwnedState? = null
            try {
                val actualReservation = reservation
                val socket = held.socket().also { opening.captureSocket(it) }
                val actualState = SftpOwnedState(socket, SftpOwnedResources(socket)).also { state = it; opening.captureState(it) }
                val actual = SftpConnection(profile, released,
                    OwnedSftpMode.OwnedIo(actualReservation, actualState, opening, capture, hook))
                opening.constructorReturned(actual)
                return actual
            } catch (primary: Throwable) {
                // Never replace the original cancellation/failure with cleanup failure.
                try { opening.constructionFailed(primary) }
                catch (_: Throwable) { /* primary and captured refs precede close scheduling */ }
                val actualState = state
                val actualReservation = reservation
                if (actualState != null) {
                    try { actualState.constructionFailed(actualReservation::held, actualReservation::retire) }
                    catch (_: Throwable) { /* opening retains original actual refs and primary */ }
                }
                // No no-effect inference from a throwing allocator without an actual ref.
                throw primary
            }
        }
        /** Unselected dual primitive; no backend factory is installed. Required is an
         * actual original issuer member already reserved before allocation/issuer work. */
        internal fun witnessedOwned(profile:SftpProfile,released:(SftpConnection)->Unit,
            required:SftpNamespaceOwner.Required,held:SftpOwnedCustody,opening:SftpClientOpening,
            capture:(SftpConnection)->Unit,hook:SftpOpeningHook=SftpOpeningHook.NONE):SftpConnection {
            val reservation=when(val admission=held.reserveForOpening()) {
                is SftpOwnedCustody.OpeningAdmission.Admitted->admission.reservation
                SftpOwnedCustody.OpeningAdmission.Full->{
                    opening.requestClose();required.noAllocationOwned()
                    throw IOException("Owned SFTP custody capacity")
                }
            }
            var state:SftpOwnedState?=null
            var binding:SftpNamespaceOwner.Dual?=null
            try {
                required.bindOwned(profile,opening,reservation).also{binding=it}
                opening.beginAcquisition()
                val socket=required.allocateOwnedSocket()
                val actualState=SftpOwnedState(socket,SftpOwnedResources(socket)).also{state=it;opening.captureState(it)}
                required.bindOwnedState(actualState)
                val actual=SftpConnection(profile,released,
                    OwnedSftpMode.WitnessedOwned(required,reservation,actualState,opening,capture,hook))
                opening.constructorReturned(actual);required.returnedOwned(actual)
                return actual
            } catch(primary:Throwable) {
                try{opening.constructionFailed(primary)}catch(_:Throwable){}
                val capturedBinding=binding
                if(capturedBinding!=null)try{required.failedOwned(capturedBinding,primary)}catch(_:Throwable){}
                else reservation.retire() // pure binding refusal, BEFORE any socket allocator
                state?.let { actualState ->
                    try{actualState.constructionFailed({facts->
                        runCatching{reservation.held(facts)}
                    },{ /* actual reservation stays until namespace publication */ })}catch(_:Throwable){}
                }
                throw primary
            }
        }
        internal fun witnessed(profile:SftpProfile,released:(SftpConnection)->Unit,required:SftpNamespaceOwner.Required):SftpConnection {
            val state=SftpOwnedState(required.newSocket())
            try { return SftpConnection(profile,released,OwnedSftpMode.Witnessed(required,state)) }
            catch(failure:Exception) { state.constructionFailed({required.lost()},required::constructionRetired);throw failure }
        }
    }
    // Canonical actual-object registration is pure and precedes SSHJ construction/network.
    init {
        (mode as? OwnedSftpMode.WitnessedOwned)?.let { selected ->
            selected.custody.attach(this)
            selected.opening.captureConnection(this)
            selected.required.captureOwned(this) // pure canonical capture before callbacks
            selected.hook.captured(this,selected.state,selected.state.socket)
            selected.capture(this)
        }
        (mode as? OwnedSftpMode.OwnedIo)?.let { selected ->
            selected.custody.attach(this)
            selected.opening?.let { opening ->
                opening.captureConnection(this)
                selected.hook.captured(this, selected.state, selected.state.socket)
                selected.capture?.invoke(this)
            }
        }
    }
    /** Pure check against this FINAL client's private constructor mode, not caller facts.
     * The first-init hook precedes socket val initialization; use mode.state.socket. */
    internal fun requireOpeningState(expected: SftpOwnedState, socket: OwnedSshSocket) {
        check(mode != null && mode.state === expected && mode.state.socket === socket)
    }
    internal fun requireWitnessedOwned(required:SftpNamespaceOwner.Required,state:SftpOwnedState,
        opening:SftpClientOpening,reservation:SftpOwnedCustody.Reservation) {
        val selected=mode as? OwnedSftpMode.WitnessedOwned ?: throw IOException("Foreign witnessed mode")
        check(selected.required===required&&selected.state===state&&selected.opening===opening&&
            selected.custody===reservation&&state.socket===required.socket&&state.resources!=null)
    }
    internal fun requireOwnedChannel(required:SftpNamespaceOwner.Required,resources:SftpOwnedResources,ssh:SSHClient) {
        val selected=mode as? OwnedSftpMode.WitnessedOwned ?: throw IOException("Foreign witnessed channel")
        check(selected.required===required&&selected.state.resources===resources&&this.ssh===ssh)
    }
    internal fun requireCanonicalOwnedWitness() {
        val selected=mode as? OwnedSftpMode.WitnessedOwned ?: throw IOException("Historical witness is not canonical")
        check(selected.hook===SftpOpeningHook.NONE)
        requireWitnessedOwned(selected.required,selected.state,selected.opening,selected.custody)
        selected.required.requireCanonicalOwned(this,profile)
    }
    internal suspend fun requireJointRetirement(opening:SftpClientOpening,state:SftpOwnedState) {
        val selected=mode as? OwnedSftpMode.WitnessedOwned ?: return
        selected.required.awaitOwned(this,state,opening)
    }
    private val socket:Socket = mode?.state?.socket ?: Socket()
    private val requiredWitness get()=when(mode){
        is OwnedSftpMode.Witnessed->mode.required
        is OwnedSftpMode.WitnessedOwned->mode.required
        else->null
    }
    private val closed = AtomicBoolean()
    /** Admission latch only; owned consumers MUST await actual local retirement. */
    val isClosed: Boolean get() = mode?.state?.closing() ?: closed.get()
    fun closeDisposition(): SftpLocalDisposition {
        return mode?.state?.disposition() ?: throw IllegalStateException("Legacy SFTP has no owned retirement authority")
    }
    suspend fun awaitLocalRetirement(): SftpLocalDisposition {
        return mode?.state?.awaitRetirement() ?: throw IllegalStateException("Legacy SFTP has no owned retirement authority")
    }
    private val trustRejected = AtomicBoolean()
    private val ssh: SSHClient
    lateinit var sftp: SFTPClient
        private set
    init {
        (mode as? OwnedSftpMode.Witnessed)?.required?.attach(this,socket as OwnedSshSocket)
        // This SSHJ config disables BC registration, using the platform JCA selection.
        // It does NOT remove/replace any process security provider.
        val config = DefaultSecurityProviderConfig()
        config.loggerFactory = object : LoggerFactory {
            override fun getLogger(name: String) = NOPLogger.NOP_LOGGER
            override fun getLogger(clazz: Class<*>) = NOPLogger.NOP_LOGGER
        }
        config.keyExchangeFactories = config.keyExchangeFactories.filter {
            it.name in setOf("curve25519-sha256", "ecdh-sha2-nistp256", "kex-strict-c-v00@openssh.com", "ext-info-c")
        }
        config.cipherFactories = config.cipherFactories.filter {
            it.name in setOf("aes128-ctr", "aes256-ctr", "aes128-gcm@openssh.com", "aes256-gcm@openssh.com")
        }
        config.macFactories = config.macFactories.filter {
            it.name in setOf("hmac-sha2-256-etm@openssh.com", "hmac-sha2-512-etm@openssh.com", "hmac-sha2-256", "hmac-sha2-512")
        }
        config.keyAlgorithms = config.keyAlgorithms.filter {
            it.name in setOf("ssh-ed25519", "ecdsa-sha2-nistp256", "ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521", "rsa-sha2-256", "rsa-sha2-512")
        }
        val resources = mode?.state?.resources
        ssh = if (resources == null) SSHClient(config) else resources.ssh {
            if(mode is OwnedSftpMode.WitnessedOwned) mode.hook.ownedSsh(config) else SSHClient(config)
        }
        ssh.connectTimeout = profile.timeoutMillis
        ssh.timeout = profile.timeoutMillis
        ssh.socketFactory = object : SocketFactory() {
            override fun createSocket() = socket
            override fun createSocket(host: String, port: Int): Socket = throw UnsupportedOperationException()
            override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()
            override fun createSocket(host: InetAddress, port: Int): Socket = throw UnsupportedOperationException()
            override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()
        }
        ssh.addHostKeyVerifier(object : HostKeyVerifier {
            override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
                val valid = hostname == profile.endpoint.host && port == profile.endpoint.port &&
                    profile.hostKeys.any { MessageDigest.isEqual(it.wire, Buffer.PlainBuffer().putPublicKey(key).compactData) }
                if (!valid) trustRejected.set(true)
                return valid
            }
            override fun findExistingAlgorithms(hostname: String, port: Int) = profile.hostKeys.map { it.algorithm }
        })
        mode?.state?.configured(
            cleanup={
                ssh.close() // only after actual raw CONFIRMED and actual calls settled
                (mode as? OwnedSftpMode.Witnessed)?.required?.let { check(it.close(this)) }
            },
            held={facts->
                when(val selected=mode) {
                    is OwnedSftpMode.OwnedIo -> selected.custody.held(facts)
                    is OwnedSftpMode.Witnessed -> selected.required.lost()
                    is OwnedSftpMode.WitnessedOwned -> runCatching { selected.custody.held(facts) }
                }
            },
            retired={
                released(this)
                (mode as? OwnedSftpMode.Witnessed)?.required?.localReleased(this)
                (mode as? OwnedSftpMode.OwnedIo)?.custody?.retire()
            },
        )
    }
    fun connect() {
        mode?.state?.requireAdmittedCall()
        requiredWitness?.beforeConnect(this)
        try { ssh.connect(profile.endpoint.host, profile.endpoint.port) }
        catch (_: Exception) {
            if (trustRejected.get()) reject(FailureCode.DENIED, "SFTP host key not approved")
            reject(FailureCode.DISCONNECTED, "SFTP connection or secure negotiation failed")
        }
        requiredWitness?.beforeConnect(this)
        try {
            profile.credentials.acquire().use { credential ->
                when (credential) {
                    is SftpCredential.Password -> ssh.auth(profile.username,
                        net.schmizz.sshj.userauth.method.AuthPassword(object : net.schmizz.sshj.userauth.password.PasswordFinder {
                            override fun reqPassword(resource: net.schmizz.sshj.userauth.password.Resource<*>?) = credential.chars.copyOf()
                            override fun shouldRetry(resource: net.schmizz.sshj.userauth.password.Resource<*>?) = false
                        }))
                    is SftpCredential.PrivateKey -> {
                        val pass = credential.passphrase
                        val finder = if (pass == null) null else object : net.schmizz.sshj.userauth.password.PasswordFinder {
                            override fun reqPassword(resource: net.schmizz.sshj.userauth.password.Resource<*>?) = pass.copyOf()
                            override fun shouldRetry(resource: net.schmizz.sshj.userauth.password.Resource<*>?) = false
                        }
                        val keys = ssh.loadKeys(credential.pem.toString(Charsets.UTF_8), null, finder)
                        ssh.authPublickey(profile.username, keys)
                    }
                }
            }
        } catch (_: Exception) { reject(FailureCode.DENIED, "SFTP authentication or private key unlock failed") }
        if(mode==null) {
            sftp = ssh.newSFTPClient()
            sftp.sftpEngine.timeoutMs = profile.timeoutMillis
            if (sftp.sftpEngine.operativeProtocolVersion != 3) unsupported("Only negotiated SFTP v3 is supported")
        } else if(mode is OwnedSftpMode.OwnedIo) {
            val resources = mode.state.resources
            if (resources == null) sftp=SFTPClient(ownedSftpSessions(ssh,mode.state.socket))
            else {
                val captured = ownedSftpSessions(ssh, mode.state.socket, resources)
                val engine = resources.engine { OwnedSftpEngine(boundedSftpSessions(captured, mode.state), resources) }
                engine.timeoutMs = profile.timeoutMillis
                engine.init()
                sftp = resources.client(engine) { SFTPClient(engine) }
            }
            sftp.sftpEngine.timeoutMs=profile.timeoutMillis
            if(sftp.sftpEngine.operativeProtocolVersion!=3)unsupported("Only negotiated SFTP v3 is supported")
        } else if(mode is OwnedSftpMode.WitnessedOwned) {
            sftp=mode.required.startOwned(ssh,this,profile.timeoutMillis,checkNotNull(mode.state.resources))
        } else {
            sftp=checkNotNull(requiredWitness).start(ssh,this,profile.timeoutMillis)
        }
    }
    /** NEGATIVE dependency context only, available solely inside SAME registered IO.
     * Explicit runBlocking callbacks must pass this alongside NonCancellable. */
    internal fun ownedCallbackContext():kotlin.coroutines.CoroutineContext =
        checkNotNull(mode).state.callbackContext()
    suspend fun <T> io(mutation: Boolean = false, action: () -> T): T = try {
        if(mode==null) blocking({ close() }) { check(!closed.get()); action() }
        else mode.state.call(action)
    } catch (e: CancellationException) { throw e
    } catch (e: Exception) {
        if(mode!=null&&(socket as OwnedSshSocket).outputRevoked())requiredWitness?.let { required ->
            withContext(NonCancellable+Dispatchers.IO) { required.lost() }
        }
        throw SftpIoException(safeFailure(e, mutation))
    }
    override fun close() {
        if(mode!=null) { mode.state.requestClose(); return }
        if (closed.compareAndSet(false, true)) {
            try { socket.close() } finally {
                // Socket closure invalidates every server handle, even if CLOSE cannot be sent.
                runCatching { ssh.close() }
                released(this)
            }
        }
    }
}
