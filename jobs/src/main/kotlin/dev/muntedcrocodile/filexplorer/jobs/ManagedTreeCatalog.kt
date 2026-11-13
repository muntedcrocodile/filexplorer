package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*

@JvmInline value class ManagedTreeRef(val value:String) {
    init { require(value.length in 1..128 && value.isNotBlank()) }
}
enum class ManagedTreePhase { RESERVED, SEALED, CLAIMED, SETTLED, FROZEN, DISPOSING, DISPOSED, UNKNOWN }
data class ManagedTreeStatus(val ref:ManagedTreeRef,val phase:ManagedTreePhase,val root:SourceObject?,
    val manifestSha256:String?,val nodeCount:Int,val regularBytes:Long,val job:JobId?,val failure:Failure?)

/** A reference supplied by the original live catalog, not a serialized ref/source lookup. */
class PreparedManagedTree private constructor(val ref:ManagedTreeRef,internal val original:Any,
    private val inspect:()->ManagedTreeStatus) {
    fun snapshot():ManagedTreeStatus=inspect()
    companion object { internal fun issue(ref:ManagedTreeRef,original:Any,inspect:()->ManagedTreeStatus)=PreparedManagedTree(ref,original,inspect) }
}
data class ManagedTreeDiscardChoice(val acceptLossOfRecoveryTree:Boolean,val acceptedAt:java.time.Instant)
data class ManagedTreeDiscardReceipt(val ref:ManagedTreeRef,val manifestSha256:String,val nodeCount:Int,
    val regularBytes:Long,val actualJob:JobId?,val acceptedAt:java.time.Instant,val completedAt:java.time.Instant)
class ManagedTreeDiscardReview private constructor(internal val original:Any,val facts:ManagedTreeStatus) {
    companion object { internal fun issue(original:Any,facts:ManagedTreeStatus)=ManagedTreeDiscardReview(original,facts) }
}
/** Original post-DISPOSED source handoff. Native actor verification alone does not
 * prove the journal commit; receipt fields never reconstruct this private issuer. */
class ManagedTreeRetirement private constructor(private val issuer:Any,val admission:PreparedManagedTree,
    val disposition:dev.muntedcrocodile.filexplorer.storage.ManagedTreeDisposition,val receipt:ManagedTreeDiscardReceipt) {
    internal fun belongsTo(actual:Any,prepared:PreparedManagedTree)=issuer===actual&&admission===prepared
    companion object {internal fun issue(issuer:Any,prepared:PreparedManagedTree,
        disposition:dev.muntedcrocodile.filexplorer.storage.ManagedTreeDisposition,receipt:ManagedTreeDiscardReceipt)=
        ManagedTreeRetirement(issuer,prepared,disposition,receipt)}
}

internal data class ManagedTreeReadRecord(val node:Int,val actual:ManagedReadRecord)
internal data class ManagedTreeRecord(val ref:ManagedTreeRef,val phase:ManagedTreePhase,
    val root:SourceObject,val manifestSha256:String,val nodeCount:Int,val regularBytes:Long,
    val job:JobId?=null,val reads:List<ManagedTreeReadRecord> = emptyList(),
    val futureReadsFrozen:Boolean=false,val jobScopeJoined:Boolean=false,
    val discardAcceptedAt:java.time.Instant?=null,val discardCompletedAt:java.time.Instant?=null) {
    fun validate(jobs:List<WorkJob>) {
        require(phase!=ManagedTreePhase.RESERVED)
        StrictReadRequest(root,1).owned()
        require(root.location is Location.Local && manifestSha256.length==64 && manifestSha256.all{it in 'a'..'f'||it in '0'..'9'})
        require(nodeCount in 1..10_001 && regularBytes>=0 && reads.size<=40_000)
        require(discardCompletedAt==null||(discardAcceptedAt!=null&&phase==ManagedTreePhase.DISPOSED))
        require(discardAcceptedAt==null||phase in setOf(ManagedTreePhase.FROZEN,ManagedTreePhase.DISPOSING,ManagedTreePhase.DISPOSED,ManagedTreePhase.UNKNOWN))
        require(reads.map{it.actual.scopeId}.distinct().size==reads.size)
        reads.forEach{require(it.node in 1 until nodeCount);it.actual.validate()}
        if(phase==ManagedTreePhase.SEALED)require(job==null&&reads.isEmpty()&&!futureReadsFrozen&&!jobScopeJoined)
        if(phase in setOf(ManagedTreePhase.CLAIMED,ManagedTreePhase.SETTLED))require(job!=null)
        if(jobScopeJoined)require(job!=null&&futureReadsFrozen&&reads.all{it.actual.phase==ManagedReadPhase.CLOSE_CONFIRMED})
        if(phase==ManagedTreePhase.SETTLED)require(jobScopeJoined)
        if(phase in setOf(ManagedTreePhase.FROZEN,ManagedTreePhase.DISPOSING,ManagedTreePhase.DISPOSED)) {
            require(futureReadsFrozen&&reads.all{it.actual.phase==ManagedReadPhase.CLOSE_CONFIRMED})
            if(job!=null)require(jobScopeJoined)
        }
        job?.let { id ->
            val work=jobs.single{it.id==id};val request=work.request as OperationRequest.Copy
            require(request.sources==listOf(root)&&request.observedPath==null&&request.options.copyVerification==CopyVerification.SHA256_READ_BACK)
            val plan=checkNotNull(work.plan)
            require(plan.nodes.size==nodeCount&&plan.nodes.first().source==root&&plan.knownBytes==regularBytes)
            require(plan.nodes.all{it.targetMetadata!=null}&&plan.nodes.all{it.type in setOf(EntryType.REGULAR_FILE,EntryType.DIRECTORY)})
            require(plan.nodes.all{(it.type==EntryType.REGULAR_FILE)==(it.sourceSha256!=null)})
            require(plan.nodes.first().type==EntryType.DIRECTORY&&plan.nodes.all{it.root==0})
            require(plan.nodes.all{node->checkNotNull(node.targetMetadata).let{
                it.preservePosixMode==request.options.preservePosixMode&&it.preserveModificationTime==request.options.preserveModificationTime}})
            reads.forEach { read -> require(plan.nodes[read.node].type==EntryType.REGULAR_FILE) }
        }
    }
    fun afterRestart()=if(phase==ManagedTreePhase.DISPOSED)this else copy(phase=ManagedTreePhase.UNKNOWN,
        reads=reads.map{if(it.actual.phase==ManagedReadPhase.CLOSE_CONFIRMED)it else it.copy(actual=it.actual.copy(phase=ManagedReadPhase.UNKNOWN))})
}
