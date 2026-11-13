package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.IdentityHashMap

/** Actual producer access, never exposed in inspection. Acquisition captures INSIDE the
 * registered producer before await/delivery. A protocol closer MUST await typed actual
 * retirement; passing a signal-only AutoCloseable is not a valid protocol integration. */
internal interface CanonicalIoCapture<T : Any> {
    /** Trusted actual producer callback: attach BEFORE query/suspension/await delivery. */
    fun capture(actual: T): T
    fun acquisitionFailed()
}
internal interface CanonicalIoProducer {
    suspend fun <T : Any> claim(retire: suspend (T) -> Unit, signal: (T) -> Unit = {}): CanonicalIoCapture<T>
    suspend fun <T : Any> acquire(factory: suspend () -> T, retire: suspend (T) -> Unit, signal: (T) -> Unit = {}): T
    fun returnedAddress(address: Location.Remote)
}
internal interface CanonicalIoOwner {
    val id: OwnedIoOwnerId
    suspend fun <T> call(produce: suspend CanonicalIoProducer.() -> T): T
    fun signalClose()
}

/** SAME backend registry is injected. No replacement quota/registry, no journal dependency.
 * Unknown entries never evict. Healthy graphs release capacity; effect facts remain bounded. */
internal class CanonicalIoOwners(private val backendId: String, private val registry: OwnedIoRegistry,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO) : CanonicalRemoteIoInspection {
    private val lock = Any()
    private val owners = IdentityHashMap<Owner, Unit>()
    private val effects = LinkedHashMap<OwnedIoOwnerId, CanonicalEffectFact>()
    private val issuer = Any()
    private val jobEffects=CanonicalJobEffects(registry)
    fun bindJobEffects(actualBackend:StorageBackend,member:JobEffectBackendMember)=jobEffects.bind(actualBackend,member)
    suspend fun captureJobUse(actualBackend:StorageBackend)=jobEffects.capture(actualBackend)
    /** Negative precheck before any backend-global NonCancellable/join. Absence grants
     * no retirement authority: the backend must still settle SAME actual private owners. */
    suspend fun globalRetirementRefusal(): Failure? =
        if(currentCoroutineContext()[CanonicalProducer]?.deniesManager(issuer)==true || CanonicalProducer.onThread()?.deniesManager(issuer)==true)
            Failure(FailureCode.AMBIGUOUS_OUTCOME,"Canonical producer cannot retire its backend") else null
    fun reserve(request: CanonicalIoRequest,originalUse:CanonicalJobUse?=null,
        retainActualOwner:(CanonicalIoOwner)->Unit={},releaseUntouchedOwner:(CanonicalIoOwner)->Unit={}): Outcome<CanonicalIoOwner> {
        val original = try { request.owned() } catch (_: Exception) {
            return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Invalid bounded canonical request"))
        }
        when(val admission=jobEffects.admit(original,originalUse)){is Outcome.Failed->return admission;is Outcome.Success->Unit}
        val actual = synchronized(lock) {
            if (original.effect && effects.size >= 64) return Outcome.Failed(Failure(FailureCode.UNSUPPORTED, "Canonical effect custody capacity retained"))
            val slot = when(val answer = registry.reserve(original.operation)) {
                is Outcome.Failed -> return answer
                is Outcome.Success -> answer.value
            }
            val actual = Owner(slot, original,releaseUntouchedOwner)
            owners[actual] = Unit
            registry.attach(slot) { actual.registryFact() }
            if (original.effect) effects[actual.id] = CanonicalEffectFact(actual.id, backendId, original, null)
            actual
        }
        // The actual slot, owner and provisional effect are indexed before any
        // foreign retention/reservation callback. No backend/manager monitor is held.
        val constructing=CanonicalProducer.issued(issuer,actual,CanonicalProducer.onThread())
        try{
            withCanonicalProducerOnThread(constructing){retainActualOwner(actual);actual.bindJobUse(originalUse)}
            actual.bindingAccepted()
            return Outcome.Success(actual)
        }catch(primary:Throwable){
            val refusal=actual.bindingRejected()
            if(primary is CancellationException)throw primary
            if(primary !is Exception)throw primary
            return refusal
        }finally{
            actual.bindingSettled()
        }
    }
    /** Requires the SAME actual private owner, never an id/snapshot/caller Boolean. */
    suspend fun retire(owner: CanonicalIoOwner): Outcome<CanonicalIoRetirement> {
        val actual = owner as? Owner
        if (actual == null || actual.issuer !== issuer) return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Foreign canonical owner"))
        return actual.retire()
    }
    override fun inspectCanonicalIo(limit: Int): Outcome<CanonicalIoSnapshot> {
        if (limit !in 1..1000) return Outcome.Failed(Failure(FailureCode.INVALID_INPUT, "Invalid canonical inspection limit"))
        val selected = synchronized(lock) {
            val list = ArrayList<Owner>()
            val it = owners.keys.iterator()
            while(it.hasNext() && list.size <= limit) list += it.next()
            val known = ArrayList<CanonicalEffectFact>()
            val ei = effects.values.iterator()
            while(ei.hasNext() && list.size + known.size <= limit) known += ei.next()
            list to known
        }
        val facts = selected.first.take(limit).map { it.fact() }
        val known = selected.second.take(limit - facts.size)
        return Outcome.Success(CanonicalIoSnapshot(facts, known, selected.first.size + selected.second.size > limit))
    }
    private inner class Owner(private val slot: OwnedIoRegistry.Slot, private val request: CanonicalIoRequest,
        private val releaseUntouchedOwner:(CanonicalIoOwner)->Unit) : CanonicalIoOwner {
        val issuer = this@CanonicalIoOwners.issuer
        override val id = slot.id
        private val state = Any()
        private val calls = Mutex()
        private val closing = Mutex()
        private val root = SupervisorJob()
        private val scope = CoroutineScope(root + dispatcher)
        private var task: Deferred<*>? = null
        private var phase = ObservedReadState.OPENING
        private var failure: Failure? = null
        private val resources = ArrayList<Resource>()
        private var acquisitionFailed = false
        private var closedReceipt: CanonicalIoRetirement? = null
        private var jobEntry:JobEffectEntry?=null
        private val binding=CompletableDeferred<Unit>()
        private var bound=false
        fun bindJobUse(original:CanonicalJobUse?){jobEffects.reserve(original,slot,request,{
            synchronized(state){check(phase==ObservedReadState.CLOSED&&closedReceipt!=null)}
            synchronized(lock){check(effects.remove(id)!=null)} // Actual original issuer callback; metadata ONLY.
        },{actual->synchronized(state){check(jobEntry==null);jobEntry=actual}})}
        fun bindingAccepted(){synchronized(state){bound=true}}
        fun bindingSettled(){binding.complete(Unit)}
        fun bindingRejected():Outcome.Failed{
            val indexed=synchronized(state){check(task==null&&resources.isEmpty());jobEntry!=null}
            if(indexed){
                synchronized(state){if(phase!=ObservedReadState.CLOSE_FAILED)phase=ObservedReadState.CLOSING}
                return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original effect entry retained after partial reservation callback"))
            }
            // Only an actual no-entry, never-exposed producer can use this path.
            // A registered entry must instead receive its SAME positive close receipt.
            try{
                synchronized(state){phase=ObservedReadState.CLOSED}
                registry.closedWithReceipt(slot)
                synchronized(state){closedReceipt=CanonicalIoRetirement(id,true,0,0,0,0)}
                root.complete();releaseUntouchedOwner(this)
                synchronized(lock){owners.remove(this);effects.remove(id)}
            }catch(_:Throwable){
                synchronized(state){closedReceipt=null;failed()}
                return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Untouched canonical reservation release remains unconfirmed"))
            }
            return Outcome.Failed(Failure(FailureCode.CHANGED,"Original job execution no longer admits this untouched canonical producer"))
        }
        private fun failed() { failure = Failure(FailureCode.AMBIGUOUS_OUTCOME, "Canonical local ownership remains unconfirmed"); phase = ObservedReadState.CLOSE_FAILED }
        fun fact(): CanonicalIoFact = synchronized(state) {
            CanonicalIoFact(id, backendId, request, phase, task?.isCompleted == false, resources.count { it.value != null && !it.closed }, resources.count { it.value == null }, failure)
        }
        fun registryFact(): OwnedIoCustodyFact = synchronized(state) {
            OwnedIoCustodyFact(id, backendId, request.operation, request.operationId, null, null, null,
                request.location, phase, failure)
        }
        private inner class Resource {
            var value: Any? = null
            var signal: (() -> Unit)? = null
            var close: (suspend () -> Unit)? = null
            var signalled = false
            var attempted = false
            var closed = false
            var failed = false
        }
        private inner class Producer : CanonicalIoProducer {
            var live = true // Cleared only AFTER all structured producer children have joined.
            @OptIn(ExperimentalCoroutinesApi::class)
            override suspend fun <T : Any> claim(retire: suspend (T) -> Unit, signal: (T) -> Unit): CanonicalIoCapture<T> {
                val actualTask = synchronized(state) { task }
                var caller = currentCoroutineContext()[Job]
                var depth = 0
                while(caller != null && caller !== actualTask && depth++ < 64) caller = caller.parent
                check(actualTask != null && caller === actualTask) { "Acquisition requires the actual structured producer task" }
                val held = synchronized(state) {
                    check(live && phase !in setOf(ObservedReadState.CLOSING, ObservedReadState.CLOSED, ObservedReadState.CLOSE_FAILED))
                    if (resources.size >= 128) throw CanonicalIoException(Failure(FailureCode.UNSUPPORTED, "Canonical resource bound exceeded before acquisition"))
                    Resource().also { resources += it }
                }
                return object : CanonicalIoCapture<T> {
                    override fun capture(actual: T): T {
                        val actualSignal: () -> Unit = { signal(actual) }
                        val actualRetire: suspend () -> Unit = { retire(actual) }
                        val stop = synchronized(state) {
                            // Even an unexpected late first result is retained before rejecting
                            // delivery; an unfulfilled claim could never have acknowledged CLOSED.
                            check(held.value == null) { "Actual resource claim already captured" }
                            held.value = actual; held.signal = actualSignal; held.close = actualRetire
                            !live || phase in setOf(ObservedReadState.CLOSING, ObservedReadState.CLOSE_FAILED)
                        }
                        if(stop) this@Owner.signal(held)
                        return actual
                    }
                    override fun acquisitionFailed() { synchronized(state) { acquisitionFailed = true; failed() } }
                }
            }
            override suspend fun <T : Any> acquire(factory: suspend () -> T, retire: suspend (T) -> Unit, signal: (T) -> Unit): T {
                val capture = claim(retire, signal)
                return try { capture.capture(factory()) } catch(error: Throwable) {
                    capture.acquisitionFailed(); throw error
                }
            }
            override fun returnedAddress(address: Location.Remote) {
                val owned = CanonicalIoRequest(CanonicalIoKind.INSPECT, address).owned().location
                // Capture reported attribution BEFORE rejecting its context. It remains
                // untrusted metadata and is never followed as another IO target.
                // Pure bounded metadata capture is atomic with the producer's live gate:
                // even an external known-result callback cannot add facts after CLOSED.
                synchronized(state) {
                    check(live && phase != ObservedReadState.CLOSED)
                    synchronized(lock) {
                        val before = effects[id] ?: error("No effect reservation")
                        check(before.returnedAddress == null || before.returnedAddress == owned) { "One canonical effect per owner" }
                        effects[id] = before.copy(returnedAddress = owned)
                    }
                    jobEntry?.returnedAddress(owned) // Exact same issued entry before caller query/delivery/rejection.
                }
                require(owned.endpoint == request.location.endpoint)
            }
        }
        override suspend fun <T> call(produce: suspend CanonicalIoProducer.() -> T): T = calls.withLock {
            currentCoroutineContext().ensureActive()
            val caller=currentCoroutineContext()
            val negative = caller.negativeRetirementContext() + CanonicalProducer.issued(issuer, this, caller[CanonicalProducer] ?: CanonicalProducer.onThread())
            val producer = Producer()
            val actual = synchronized(state) {
                check(binding.isCompleted&&bound&&phase in setOf(ObservedReadState.OPENING, ObservedReadState.OPEN)) { "Canonical owner stopped or binding unsettled" }
                scope.async(context = negative, start = CoroutineStart.LAZY) {
                    try {
                        synchronized(state) { check(phase !in setOf(ObservedReadState.CLOSING, ObservedReadState.CLOSE_FAILED, ObservedReadState.CLOSED)) }
                        coroutineScope { producer.produce() }
                    } finally { synchronized(state) { producer.live = false } }
                }.also { task = it; phase = ObservedReadState.OPEN }
            }
            actual.start()
            try {
                actual.await().also {
                    synchronized(state) {
                        if(resources.any { held -> held.value == null }) { acquisitionFailed = true; failed() }
                        failure?.let { failed -> throw CanonicalIoException(failed) }
                        if(phase != ObservedReadState.OPEN) throw CanonicalIoException(Failure(FailureCode.DISCONNECTED, "Canonical owner stopped before result delivery"))
                    }
                }
            }
            catch(error: Throwable) {
                requestStop(cancelActual = true)
                withContext(NonCancellable) {
                    actual.join()
                    if(retire() is Outcome.Failed) error.addSuppressed(IllegalStateException("Actual canonical owner retained; retirement unconfirmed"))
                }
                throw error // Includes the original cancellation; never convert to Outcome.Failed.
            } finally { withContext(NonCancellable) { actual.join() } }
        }
        private fun signal(held: Resource) {
            val action = synchronized(state) {
                if(held.signalled || held.signal == null) null else { held.signalled = true; held.signal }
            }
            if(action != null) try { action() } catch (_: Throwable) { synchronized(state) { held.failed = true; failed() } }
        }
        // Backend negative preflight uses this synchronous path for ALL its owners.
        // A same-manager producer may only signal; cancelling its own dependency here
        // would invalidate the explicit refusal before the caller can observe it.
        override fun signalClose() = requestStop(cancelActual = CanonicalProducer.onThread()?.deniesManager(issuer) != true)
        private fun requestStop(cancelActual: Boolean) {
            val pending = synchronized(state) {
                if(phase == ObservedReadState.CLOSED) return
                if(phase != ObservedReadState.CLOSE_FAILED) phase = ObservedReadState.CLOSING
                task to resources.toList()
            }
            pending.second.forEach(::signal)
            pending.first?.start() // A retained LAZY task must settle its pre-effect gate too.
            if(cancelActual)pending.first?.cancel() // Nonblocking request; actual join remains retirement authority.
        }
        @OptIn(ExperimentalCoroutinesApi::class)
        suspend fun retire(): Outcome<CanonicalIoRetirement> {
            if(currentCoroutineContext()[CanonicalProducer]?.deniesOwner(this)==true || CanonicalProducer.onThread()?.deniesOwner(this)==true) {
                requestStop(cancelActual = false)
                return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Canonical producer cannot join its actual dependency"))
            }
            // Check BEFORE NonCancellable changes the Job context. Joining from the
            // actual producer (or one of its children) would wait on that same task.
            val actual = synchronized(state) { task }
            if (actual != null) {
                var caller = currentCoroutineContext()[Job]
                var depth = 0
                while (caller != null && depth++ < 64) {
                    if (caller === actual) {
                        requestStop(cancelActual = false)
                        return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Canonical producer cannot join itself"))
                    }
                    caller = caller.parent
                }
                if (caller != null) {
                    requestStop(cancelActual = false)
                    return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Canonical caller ancestry is unresolved"))
                }
            }
            return withContext(NonCancellable) { closing.withLock {
            binding.await() // Same reservation hook must settle before no-resource close can be certified.
            synchronized(state) { closedReceipt }?.let { return@withLock Outcome.Success(it) }
            requestStop(cancelActual = true)
            synchronized(state) { task }?.join()
            // No producer/structured callback can acquire after this join. Do not hold state during IO.
            val held = synchronized(state) { resources.asReversed().toList() }
            for(resource in held) {
                val close = synchronized(state) {
                    if(resource.attempted) null else { resource.attempted = true; resource.close }
                }
                if(close != null) try { withContext(dispatcher) { close() }; synchronized(state) { resource.closed = true } }
                catch (_: Throwable) { synchronized(state) { resource.failed = true; failed() } }
            }
            val success = synchronized(state) { !acquisitionFailed && failure == null && resources.all { it.closed && !it.failed } }
            root.complete()
            if(!success) {
                synchronized(state) { failed() }
                return@withLock Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Actual canonical retirement unconfirmed"))
            }
            val receipt = CanonicalIoRetirement(id, true, 0, 0, 0, synchronized(lock) { if(effects.containsKey(id)) 1 else 0 })
            synchronized(state) { phase = ObservedReadState.CLOSED }
            try {
                val closed=registry.closedWithReceipt(slot)
                synchronized(state){closedReceipt=receipt}
                jobEntry?.localRetirementConfirmed(closed)
            } catch (_: Throwable) {
                synchronized(state){closedReceipt=null}
                synchronized(state) { failed() }
                return@withLock Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME, "Actual canonical registry release unconfirmed"))
            }
            synchronized(state) { resources.clear(); task = null }
            synchronized(lock) { owners.remove(this@Owner) }
            Outcome.Success(receipt)
            } }
        }
    }
}
