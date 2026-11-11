package dev.muntedcrocodile.filexplorer.core

import java.time.Instant
import java.util.UUID

/** Explicit ADR0008/0009 read choice. This is not a snapshot, billing/wire limit, resume
 * point, mutation consent or identity guarantee. Same lease never resets its allowance.
 * offset0 is the initial supported contract; a dispatcher must refuse other offsets. */
data class ObservedReadRequest(val source:ObservedPathSource,val acceptedAt:Instant,
    val maxObservedBytes:Long,val offsetBytes:Long=0) {
    init { require(maxObservedBytes>=0&&offsetBytes>=0) }
    /** Freeze and bound before the first dispatcher/owner transfer. All original metadata,
     * explanations, available tokens and interpretation remain unchanged. */
    fun owned():ObservedReadRequest {
        var units=0L
        fun text(value:String){require(value.length<=16384);units+=value.length;require(units<=262144)}
        fun location(value:Location,depth:Int=0){require(depth<16);when(value){
            is Location.Local->text(value.navigationPath.value)
            is Location.Document->{text(value.documentUri);text(value.grantUri)}
            is Location.Remote->{text(value.endpoint.id.value);text(value.endpoint.host);value.endpoint.share?.let(::text);text(value.path.value)}
            is Location.Archive->{location(value.container,depth+1);text(value.memberPath)}
        }}
        fun fact(value:Metadata<*>){
            if(value is Metadata.Synthetic)text(value.explanation)
            when(val raw=value.valueOrNull()){
                is String->text(raw)
                is Principal->raw.name?.let(::text)
                is AbsolutePath->text(raw.value)
                is java.math.BigInteger->{require(raw.bitLength()<=65536);units+=raw.bitLength()/4+1;require(units<=262144)}
                else->Unit
            }
        }
        location(source.location);val observation=source.expected;val e=observation.evidence;val m=observation.metadata
        text(observation.rawName);e.objectToken?.let(::text);e.revisionToken?.let(::text);fact(e.sizeBytes);fact(e.modified)
        listOf(m.type,m.mode,m.linkCount,m.owner,m.group,m.sizeBytes,m.modified,m.accessed,m.changed,m.created,m.symlinkTarget,m.resolvedLocalPath,m.inode,m.device,m.allocatedBlocks).forEach(::fact)
        return copy(source=source.copy(expected=observation.copy(evidence=e.copy(),metadata=m.copy())))
    }
    override fun toString()="ObservedReadRequest(interpretation=${source.interpretation}, cap=$maxObservedBytes, offset=$offsetBytes)"
}
/** Process-owned acquisition identifier only, NEVER a Location object/revision token. */
@JvmInline value class ObservedReadId(val value:String) { init { require(UUID.fromString(value).toString()==value) } }
enum class ObservedReadState { OPENING,OPEN,FINISHED,CLOSING,CLOSED,CLOSE_FAILED }
enum class ObservedReadCheck {
    ORIGINAL_AVAILABLE_FACTS_BEFORE_READ, ACTUAL_ELIGIBILITY_ON_OWNED_READER,
    ORIGINAL_AVAILABLE_FACTS_AFTER_READ, READ_ACCESS_TIME_MAY_CHANGE,
}
/** Actual observations, not a claim of one immutable server object. An EOF receipt requires
 * an actual EOF return, not an exactly exhausted cap. readCalls counts actual call-through
 * attempts (including zero-byte EOF), not RPCs or inferred bytes. Missing checks stay missing. */
class ObservedReadReceipt(val id:ObservedReadId,request:ObservedReadRequest,before:DirectoryEntry?,after:DirectoryEntry?,
    val observedBytes:Long,val readCalls:Long,val eofObserved:Boolean,checks:List<ObservedReadCheck>) {
    val request=request.owned()
    private fun ownedEntry(entry:DirectoryEntry?):DirectoryEntry?=entry?.let{
        val original=request.source.copy(location=it.location,expected=PathObservation.from(it))
        val bounded=request.copy(source=original).owned().source.expected
        it.copy(metadata=bounded.metadata,evidence=bounded.evidence)
    }
    val before=ownedEntry(before)
    val after=ownedEntry(after)
    val checks:List<ObservedReadCheck> = run {
        val values=ArrayList<ObservedReadCheck>(ObservedReadCheck.entries.size)
        val iterator=checks.iterator()
        while(iterator.hasNext()) { require(values.size<ObservedReadCheck.entries.size);val next=iterator.next();require(next !in values);values+=next }
        java.util.Collections.unmodifiableList(values)
    }
    init {
        require(observedBytes in 0..request.maxObservedBytes&&readCalls>=0)
        require((observedBytes==0L&&!eofObserved)||readCalls>0)
        require(before==null||before.location==request.source.location)
        require(after==null||after.location==request.source.location)
        require(ObservedReadCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_READ !in this.checks||before!=null)
        require(ObservedReadCheck.ORIGINAL_AVAILABLE_FACTS_AFTER_READ !in this.checks||after!=null)
        require(ObservedReadCheck.READ_ACCESS_TIME_MAY_CHANGE !in this.checks||readCalls>0)
    }
    override fun equals(other:Any?):Boolean=other is ObservedReadReceipt&&id==other.id&&request==other.request&&before==other.before&&after==other.after&&observedBytes==other.observedBytes&&readCalls==other.readCalls&&eofObserved==other.eofObserved&&checks==other.checks
    override fun hashCode()=listOf(id,request,before,after,observedBytes,readCalls,eofObserved,checks).hashCode()
    override fun toString()="ObservedReadReceipt(bytes=$observedBytes, eof=$eofObserved, nonSnapshot=true)"
}
data class ObservedReadSnapshot(val id:ObservedReadId,val request:ObservedReadRequest,
    val state:ObservedReadState,val observedBytes:Long=0,val readCalls:Long=0,val eofObserved:Boolean=false,
    val receipt:ObservedReadReceipt?=null,val failure:Failure?=null) {
    init {
        request.owned();require(observedBytes in 0..request.maxObservedBytes&&readCalls>=0)
        require((observedBytes==0L&&!eofObserved)||readCalls>0)
        require(state!=ObservedReadState.CLOSE_FAILED||failure!=null)
        require(receipt==null||(receipt.id==id&&receipt.request==request&&receipt.observedBytes<=observedBytes&&receipt.readCalls<=readCalls))
    }
    override fun toString()="ObservedReadSnapshot(id=$id, state=$state, bytes=$observedBytes)"
}
/** ACTUAL owned opening/reader holder, registered by both backend and consumer BEFORE ANY
 * network/metadata/OPEN/cancellable acquisition return. Capture task/connection/reader before
 * await delivery. Pin original issuer/holder; never re-resolve into another activation.
 *
 * Snapshot is pure and bounded. read reserves remaining before call-through, validates count
 * before counters, and poisons/stops on invalid count/unknown failed work; no reset/retry credit.
 * finish performs actual original post-read checks with explicitly labeled own-atime exclusion
 * only after a real read; no implicit EOF, strong promotion or durability acknowledgement.
 * abort signals only. closeAndJoin settles actual owned work; failed close/join is sticky and
 * discoverable. A subsequent no-op cannot erase it. No pathname cleanup/adoption is permitted.
 * Caller cancellation remains primary; cleanup diagnostics are sanitized and secondary.
 */
interface OwnedObservedRead {
    val id:ObservedReadId
    fun snapshot():ObservedReadSnapshot
    suspend fun read(buffer:ByteArray,offset:Int=0,length:Int=buffer.size-offset):Int
    suspend fun finish():Outcome<ObservedReadReceipt>
    fun abort()
    suspend fun closeAndJoin():Outcome<Unit>
}
