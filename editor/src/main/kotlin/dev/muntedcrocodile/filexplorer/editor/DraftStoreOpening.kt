package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.*
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.PosixFilePermissions
import java.util.IdentityHashMap
import java.util.UUID

enum class EditorOpeningState { OPENING, OPEN, CLOSING, CLOSED, CLOSE_FAILED }
enum class EditorStoreExclusion { NOT_ACQUIRED, HELD, RELEASED, UNKNOWN }
/** Facts only; no private root, raw resource, close/retry capability or recovered-path authority. */
data class EditorOpeningSnapshot(val id: String, val state: EditorOpeningState, val ready: Boolean,
    val activeOperations: Int, val retainedQueries: Int, val uncertainQueries: Int,
    val exclusion: EditorStoreExclusion, val failure: Failure?, val ownerChannelRetained: Boolean = false, val processMembershipHeld: Boolean = false)

/** Actual temporary-resource fault seam is internal; production always uses platform NIO. */
internal interface DraftOpeningIo {
    fun owner(path: Path): FileChannel = FileChannel.open(path,CREATE,WRITE,LinkOption.NOFOLLOW_LINKS)
    fun file(path: Path, options: Array<out OpenOption>): FileChannel = FileChannel.open(path,*options)
    fun directory(root: Path, glob: String): DirectoryStream<Path> = Files.newDirectoryStream(root,glob)
    fun closeQuery(resource: AutoCloseable) = resource.close()
    fun closeOwner(channel: FileChannel) = channel.close()
}
internal object NioDraftOpeningIo : DraftOpeningIo

/** Logical process exclusion, not a durable file identity or an input-consumer barrier.
 * Planned spelling is reserved BEFORE FS, canonical aliases before any owner descriptor.
 * Entries with uncertain resources remain strongly held; positive close alone retires them. */
private object DraftStoreMembership {
    private val lock=Any();private val roots=HashMap<Path,DraftStoreOpening>()
    fun reserve(path:Path,owner:DraftStoreOpening)=synchronized(lock){
        val previous=roots[path]
        if(previous!=null&&previous!==owner)fail(FailureCode.CONFLICT,"Private draft root already has a process owner")
        if(previous==null&&roots.values.toSet().size>=128&&owner !in roots.values)fail(FailureCode.UNSUPPORTED,"Private draft process-owner capacity reached")
        roots[path]=owner
    }
    fun release(owner:DraftStoreOpening)=synchronized(lock){roots.entries.removeIf{it.value===owner}}
}

/** Retained actual opening, created BEFORE any root/owner/cursor/manifest IO. Never infer
 * absence/closure from a path or retry a raw close that may already have reused its FD. */
class DraftStoreOpening internal constructor(internal val root: Path,
    private val io: DraftOpeningIo = NioDraftOpeningIo) {
    private val monitor = Any()
    private val closeMonitor = Any()
    private data class Query(val resource: AutoCloseable, var uncertain: Boolean = false)
    private val queries = IdentityHashMap<AutoCloseable,Query>()
    private val operations = IdentityHashMap<Any,Job?>()
    private var reservations = 0
    private var state = EditorOpeningState.OPENING
    private var failure: Failure? = null
    private var stop = false
    private var uncertain = false
    private var ready = false
    private var owner: FileChannel? = null
    private var lock: FileLock? = null
    private var exclusion = EditorStoreExclusion.NOT_ACQUIRED
    private var store: FileDraftStore? = null
    private var factory: Job? = null
    @Volatile private var membershipHeld=false
    val id: String = UUID.randomUUID().toString()
    fun snapshot(): EditorOpeningSnapshot = synchronized(monitor) { EditorOpeningSnapshot(id,state,ready&&state==EditorOpeningState.OPEN&&!stop&&!uncertain,
        operations.size + if(factory?.isActive == true)1 else 0,queries.size,queries.values.count{it.uncertain},exclusion,failure,owner!=null,membershipHeld) }
    internal fun factory(job: Job) = synchronized(monitor) {
        if(stop)fail(FailureCode.IO,"Private store opening already stopped")
        check(factory==null);factory=job
    }
    internal fun attach(value: FileDraftStore) = synchronized(monitor) {
        factory?.ensureActive()
        if(stop)fail(FailureCode.IO,"Private store opening already stopped")
        check(store==null);store=value
    }
    internal fun initializeRoot() {
        synchronized(monitor){factory?.ensureActive();if(stop)fail(FailureCode.IO,"Private store opening stopped before metadata IO")}
        DraftStoreMembership.reserve(root.toAbsolutePath().normalize(),this);membershipHeld=true
        val parent=root.toAbsolutePath().parent
        require(parent!=null&&Files.isDirectory(parent))
        if(!Files.exists(root,LinkOption.NOFOLLOW_LINKS))Files.createDirectory(root)
        require(Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS))
        DraftStoreMembership.reserve(root.toRealPath(),this)
        Files.setPosixFilePermissions(root,PosixFilePermissions.fromString("rwx------"))
        val actual=io.owner(root.resolve("owner.lock"))
        synchronized(monitor){owner=actual} // actual owner FD BEFORE tryLock/query
        synchronized(monitor){exclusion=EditorStoreExclusion.UNKNOWN}
        val acquired=try{actual.tryLock()}catch(error:OverlappingFileLockException){
            // Closing this refused descriptor could release another channel's POSIX process
            // lock. Keep the ACTUAL descriptor; no unsafe cleanup/retry of this overlap.
            synchronized(monitor){uncertain=true;state=EditorOpeningState.CLOSE_FAILED;stop=true}
            throw error
        } ?: run {
            synchronized(monitor){exclusion=EditorStoreExclusion.NOT_ACQUIRED}
            error("Draft store already owned")
        }
        synchronized(monitor){lock=acquired;exclusion=EditorStoreExclusion.HELD}
        queryFile(parent,arrayOf<OpenOption>(READ)){it.force(true)}
    }
    internal fun completed() = synchronized(monitor) {
        factory?.ensureActive();check(!uncertain&&!stop);ready=true;state=EditorOpeningState.OPEN
    }
    internal fun available() = synchronized(monitor) {
        if(stop||uncertain||!ready||operations.size>=128)fail(FailureCode.IO,"Private draft owner is unavailable or full")
    }
    internal fun begin(job: Job?): Any = synchronized(monitor) {
        job?.ensureActive()
        if(stop||uncertain||!ready)fail(FailureCode.IO,"Private draft owner is unavailable")
        if(operations.size>=128)fail(FailureCode.UNSUPPORTED,"Private draft operation capacity reached")
        Any().also{operations[it]=job}
    }
    internal fun end(token: Any) { synchronized(monitor){operations.remove(token)} }
    internal fun <T> queryFile(path: Path, options: Array<out OpenOption>, action:(FileChannel)->T):T =
        query({io.file(path,options)},action)
    internal fun <T> queryDirectory(glob: String, action:(DirectoryStream<Path>)->T):T =
        query({io.directory(root,glob)},action)
    private fun <R:AutoCloseable,T> query(acquire:()->R, action:(R)->T):T {
        synchronized(monitor){
            if(!ready)factory?.ensureActive()
            if(uncertain||state==EditorOpeningState.CLOSED||reservations>=128)fail(FailureCode.IO,"Private query owner unsettled or full")
            reservations++
        }
        val actual=try{acquire()}catch(error:Throwable){synchronized(monitor){reservations--};throw error}
        val held=Query(actual);synchronized(monitor){queries[actual]=held}
        var primary:Throwable?=null
        try{return action(actual)}catch(error:Throwable){primary=error;throw error}
        finally{
            try{io.closeQuery(actual);synchronized(monitor){queries.remove(actual);reservations--}}
            catch(error:Throwable){
                synchronized(monitor){held.uncertain=true;uncertain=true;state=EditorOpeningState.CLOSE_FAILED
                    failure=Failure(FailureCode.IO,"Private query close unconfirmed; actual resource and store exclusion retained")}
                if(primary==null)throw error else primary.addSuppressed(IOException("Private query close unconfirmed"))
            }
        }
    }
    internal fun failed(primary:Throwable) {
        synchronized(monitor){failure=Failure(when(primary){is CancellationException->FailureCode.CANCELLED;is EditorFailure->primary.failure.code;else->FailureCode.IO},
            "Private draft opening failed; inspect retained custody")}
        try{closeSynchronously(fromFactoryFailure=true)}catch(_:Throwable){attachRetention(primary)}
    }
    internal fun attachRetention(primary: Throwable) {
        if(snapshot().state!=EditorOpeningState.CLOSED && primary.suppressed.none{it is RetainedDraftStoreOpening&&it.opening===this})
            primary.addSuppressed(RetainedDraftStoreOpening(this))
    }
    /** Actual tasks are cancelled/joined; a signal or completed wrapper is not raw-close proof.
     * No detached worker/timeout. Caller cancellation remains outside this NC cleanup scope. */
    suspend fun closeAndJoin():Outcome<Unit> {
        val caller=currentCoroutineContext()[Job]
        return withContext(NonCancellable+Dispatchers.IO){
            val jobs=synchronized(monitor){stop=true;if(state!=EditorOpeningState.CLOSED&&state!=EditorOpeningState.CLOSE_FAILED)state=EditorOpeningState.CLOSING
                (operations.values.filterNotNull()+listOfNotNull(factory)).distinct()}
            if(jobs.any{it===caller&&it.isActive})return@withContext Outcome.Failed(Failure(FailureCode.IO,"Opening cannot join its own active operation"))
            jobs.forEach{it.cancelAndJoin()}
            try{closeSynchronously();Outcome.Success(Unit)}catch(_:Throwable){Outcome.Failed(Failure(FailureCode.IO,"Private draft closure unconfirmed; actual owner retained"))}
        }
    }
    internal fun closeSynchronously(fromFactoryFailure:Boolean=false) = synchronized(closeMonitor) {
        val captured = synchronized(monitor) capture@{
            if(state==EditorOpeningState.CLOSED)return@capture null
            if(uncertain||queries.isNotEmpty()||reservations!=0){
                state=EditorOpeningState.CLOSE_FAILED;stop=true
                throw IOException("Private metadata resource closure unconfirmed; exclusion retained")
            }
            if(operations.isNotEmpty()||(!fromFactoryFailure&&factory?.isActive==true))
                throw IOException("Private operation still active; exclusion retained")
            stop=true;state=EditorOpeningState.CLOSING
            Triple(store,lock,owner)
        }
        if(captured!=null)try{
            // No blocking IO under the snapshot monitor. The separate close monitor serializes
            // actual release without making facts inspection wait for a kernel/provider close.
            captured.first?.closeInputCustody()
            captured.third?.let{actual->
                // Closing the lock's channel releases its lock. Do not deliberately unlock first
                // and then attempt another fallible close. While close is in flight it is UNKNOWN.
                synchronized(monitor){if(exclusion!=EditorStoreExclusion.NOT_ACQUIRED)exclusion=EditorStoreExclusion.UNKNOWN}
                io.closeOwner(actual)
                synchronized(monitor){owner=null;lock=null;if(exclusion!=EditorStoreExclusion.NOT_ACQUIRED)exclusion=EditorStoreExclusion.RELEASED}
            }
            synchronized(monitor){state=EditorOpeningState.CLOSED;ready=false}
        }catch(error:Throwable){
            synchronized(monitor){
                uncertain=true;state=EditorOpeningState.CLOSE_FAILED
                failure=Failure(FailureCode.IO,"Private draft exclusion/resource closure is uncertain")
            }
            throw error
        }
        if(synchronized(monitor){state==EditorOpeningState.CLOSED}){DraftStoreMembership.release(this);membershipHeld=false}
    }

}
/** Original failure/cancellation remains primary. This typed suppressed exception retains only
 * the actual holder, not a reconstructed root or permission to adopt/clean any pathname. */
class RetainedDraftStoreOpening internal constructor(val opening: DraftStoreOpening) :
    IllegalStateException("Private draft opening retains unsettled actual resources")
fun retainedDraftStoreOpening(error:Throwable):DraftStoreOpening? {
    val pending=java.util.ArrayDeque<Throwable>();val seen=java.util.IdentityHashMap<Throwable,Boolean>();pending.add(error)
    repeat(32){
        if(pending.isEmpty())return null
        val next=pending.removeFirst();if(seen.put(next,true)!=null)return@repeat
        if(next is RetainedDraftStoreOpening)return next.opening
        next.cause?.let{if(pending.size<32)pending.add(it)}
        val diagnostics=next.suppressed
        for(index in diagnostics.lastIndex downTo maxOf(0,diagnostics.size-32)){
            val value=diagnostics[index]
            if(value is RetainedDraftStoreOpening)return value.opening
            if(pending.size<32)pending.add(value)
        }
    }
    return null
}
