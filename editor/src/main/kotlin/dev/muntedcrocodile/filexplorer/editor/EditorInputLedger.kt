package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import java.time.Instant
import java.util.UUID

/** Metadata only. No private path, full request, source contents or cleanup capability. */
data class PrivateInputFacts(val inputId:String,val draft:DraftId?,val draftRevision:Long?,val expectedBytes:Long,val expectedDigest:Digest,
    val phase:PrivateInputPhase?,val hasRecordedPositiveEvidence:Boolean,val actualJob:JobId?,val jobState:JobState?,
    val hasFinalByteReceipt:Boolean,val recovered:Boolean,val disposed:PrivateInputDispositionReceipt?,val attention:FailureCode?=null)
enum class PrivateInputPhase { PREPARED, SUBMITTING, TRACKING, UNKNOWN, COMPLETED, DISPOSING, DISPOSED }
enum class PrivateInputDispositionAck { PRIVATE_ALIAS_UNLINKED_AND_NAMESPACE_SYNCED }
data class PrivateInputDispositionReceipt(val inputId:String,val draft:DraftId,val bytes:Long,val digest:Digest,
    val acceptedAt:Instant,val completedAt:Instant,val acknowledgement:PrivateInputDispositionAck)
data class ExplicitPrivateInputDiscard(val acceptedAt:Instant,val acceptLossOfRecoveryCopy:Boolean)

/** Private durable context, not UI DTO or live consumer-settlement proof. Only service/codec
 * producers in this module construct it; restored data never manufactures an invocation. */
internal enum class InputAuthorityCapture { FRESH_OWNED, RECORDED_DRAFT, REOPENED }
class EditorInputAuthority private constructor(internal val input:PrivateEditorInput,internal val draft:DraftId,
    internal val revision:Long,private val observedOpening:ObservedReadReceipt?,private val observedAuthorization:ObservedSaveAuthorization?,
    internal val phase:PrivateInputPhase,internal val job:JobId?,internal val jobState:JobState?,
    internal val verification:VerificationReceipt?,internal val result:ObservedPathResult?,
    internal val discardAcceptedAt:Instant?,internal val disposition:PrivateInputDispositionReceipt?,
    internal val capture:InputAuthorityCapture,internal val strongSource:SourceObject?=null,
    internal val strongPolicy:SavePolicy?=null,private val strongInputSource:SourceObject?=null) {
    internal val isStrong get()=strongSource!=null
    internal val opening get()=requireNotNull(observedOpening)
    internal val authorization get()=requireNotNull(observedAuthorization)
    internal val inputSource get()=strongInputSource?:authorization.inputSource
    internal val request get()=strongSource?.let{OperationRequest.ReplaceContent(it,input.location,strongPolicy==SavePolicy.REQUIRE_ATOMIC)}
        ?:OperationRequest.ReplaceContent(authorization.consent.sources.single().let{SourceObject(it.location,it.expected.evidence)},input.location,false,authorization.consent)
    init {
        if(isStrong){
            require(observedOpening==null&&observedAuthorization==null&&strongPolicy!=null&&strongInputSource!=null)
            require(!strongSource!!.expected.objectToken.isNullOrBlank()&&!strongSource.expected.revisionToken.isNullOrBlank())
            require(input.managedRef!=null&&inputSource.location==input.location&&inputSource.expected.sizeBytes.valueOrNull()==input.bytes)
            require(!inputSource.expected.objectToken.isNullOrBlank()&&!inputSource.expected.revisionToken.isNullOrBlank())
            require(result==null)
        }else{
            require(strongPolicy==null&&strongInputSource==null)
            ObservedDraftOrigin(opening)
            require(authorization.consent.sources.single().location==opening.request.source.location&&authorization.consent.outputInterpretation==opening.request.source.interpretation)
            require(authorization.inputSource.location==input.location&&authorization.inputSource.expected.sizeBytes.valueOrNull()==input.bytes&&opening.id==authorization.readId)
        }
        require(UUID.fromString(input.id).toString()==input.id&&input.bytes in 0..64L*1024*1024&&revision>=0)
        require(job==null||job.value.length<=128)
        require(input.digest.algorithm==ChecksumAlgorithm.SHA256)
        require(phase !in setOf(PrivateInputPhase.PREPARED,PrivateInputPhase.SUBMITTING)||job==null)
        if(phase==PrivateInputPhase.TRACKING||phase==PrivateInputPhase.COMPLETED)require(job!=null)
        if(phase==PrivateInputPhase.COMPLETED){
            require(jobState==JobState.COMPLETED&&verification!=null)
            require(verification.digest==input.digest&&verification.readBackBytes==input.bytes&&verification.destination.location==request.source.location)
            if(isStrong){
                require(!verification.destination.evidence.objectToken.isNullOrBlank()&&!verification.destination.evidence.revisionToken.isNullOrBlank())
            }else{
                require(result!=null&&result.verification==verification)
                val actual=requireNotNull(result.actual)
                require(actual.location==request.source.location&&actual.interpretation==authorization.consent.outputInterpretation)
                val original=authorization.consent.sources.single()
                require(original.expected.evidence.revisionToken==null||actual.expected.evidence.revisionToken!=null)
                require(observedWriteResultMismatch(DirectoryEntry(actual.location,actual.expected.rawName,actual.expected.metadata,actual.expected.evidence),original)==null)
            }
        }
        require((phase==PrivateInputPhase.DISPOSING||phase==PrivateInputPhase.DISPOSED)==(discardAcceptedAt!=null))
        require((phase==PrivateInputPhase.DISPOSED)==(disposition!=null))
        if(disposition!=null)require(disposition.inputId==input.id&&disposition.draft==draft&&disposition.bytes==input.bytes&&disposition.digest==input.digest&&disposition.acceptedAt==discardAcceptedAt)
    }
    internal fun sameContext(other:EditorInputAuthority)=input==other.input&&draft==other.draft&&revision==other.revision&&
        observedOpening==other.observedOpening&&observedAuthorization==other.observedAuthorization&&strongSource==other.strongSource&&
        strongPolicy==other.strongPolicy&&strongInputSource==other.strongInputSource
    private fun changed(phase:PrivateInputPhase,job:JobId?,jobState:JobState?,verification:VerificationReceipt?,result:ObservedPathResult?,
        acceptedAt:Instant?,receipt:PrivateInputDispositionReceipt?)=if(isStrong){
        require(result==null)
        storedStrong(input,draft,revision,requireNotNull(strongSource),requireNotNull(strongPolicy),inputSource,phase,job,jobState,verification,acceptedAt,receipt,capture)
    }else stored(input,draft,revision,opening,authorization,phase,job,jobState,verification,result,acceptedAt,receipt,capture)
    internal fun update(phase:PrivateInputPhase,job:JobId?=this.job,jobState:JobState?=this.jobState,
        verification:VerificationReceipt?=this.verification,result:ObservedPathResult?=this.result):EditorInputAuthority {
        val allowed=when(this.phase){
            PrivateInputPhase.PREPARED->setOf(PrivateInputPhase.SUBMITTING)
            PrivateInputPhase.SUBMITTING->setOf(PrivateInputPhase.TRACKING,PrivateInputPhase.UNKNOWN)
            PrivateInputPhase.TRACKING->setOf(PrivateInputPhase.TRACKING,PrivateInputPhase.UNKNOWN,PrivateInputPhase.COMPLETED)
            PrivateInputPhase.UNKNOWN->setOf(PrivateInputPhase.TRACKING,PrivateInputPhase.UNKNOWN)
            PrivateInputPhase.COMPLETED->setOf(PrivateInputPhase.COMPLETED)
            PrivateInputPhase.DISPOSING,PrivateInputPhase.DISPOSED->emptySet()
        }
        require(phase in allowed&&(this.job==null||job==this.job))
        return changed(phase,job,jobState,verification,result,null,null)
    }
    internal fun disposing(acceptedAt:Instant):EditorInputAuthority {
        require(phase==PrivateInputPhase.PREPARED||phase==PrivateInputPhase.COMPLETED||(isStrong&&job==null&&phase in setOf(PrivateInputPhase.SUBMITTING,PrivateInputPhase.UNKNOWN)))
        return changed(PrivateInputPhase.DISPOSING,job,jobState,verification,result,acceptedAt,null)
    }
    internal fun disposed(receipt:PrivateInputDispositionReceipt):EditorInputAuthority {
        require(phase==PrivateInputPhase.DISPOSING)
        return changed(PrivateInputPhase.DISPOSED,job,jobState,verification,result,discardAcceptedAt,receipt)
    }
    internal fun facts(recovered:Boolean)=PrivateInputFacts(input.id,draft,revision,input.bytes,input.digest,phase,true,job,jobState,verification!=null,recovered,disposition)
    override fun toString()="EditorInputAuthority(id=${input.id}, phase=$phase)"
    companion object {
        internal fun preparedStrong(record:DraftRecord,attempt:SaveAttempt,seal:ManagedInputSeal):EditorInputAuthority {
            require(attempt.state==SaveState.PREPARED&&attempt.observedAuthorization==null)
            require(attempt.input.managedRef==seal.ref&&attempt.input.location==seal.source.location&&attempt.input.bytes==seal.sizeBytes&&attempt.input.digest.hex==seal.sha256)
            return storedStrong(attempt.input,record.id,attempt.draftRevision,attempt.source,attempt.policy,seal.source,
                PrivateInputPhase.PREPARED,null,null,null,null,null,InputAuthorityCapture.FRESH_OWNED)
        }
        internal fun storedStrong(input:PrivateEditorInput,draft:DraftId,revision:Long,source:SourceObject,policy:SavePolicy,inputSource:SourceObject,
            phase:PrivateInputPhase,job:JobId?,jobState:JobState?,verification:VerificationReceipt?,acceptedAt:Instant?,receipt:PrivateInputDispositionReceipt?,
            capture:InputAuthorityCapture=InputAuthorityCapture.REOPENED):EditorInputAuthority {
            fun owned(value:SourceObject)=StrictReadRequest(value,1).owned().source
            val bounded=verification?.let{v->val destination=owned(SourceObject(v.destination.location,v.destination.evidence));v.copy(destination=ObservedObject(destination.location,destination.expected))}
            return EditorInputAuthority(input,draft,revision,null,null,phase,job,jobState,bounded,null,acceptedAt,receipt,capture,
                owned(source),policy,owned(inputSource))
        }
        internal fun prepared(record:DraftRecord,attempt:SaveAttempt):EditorInputAuthority {
            require(attempt.state==SaveState.PREPARED&&attempt.policy==SavePolicy.EXPLICIT_NON_ATOMIC_RISK)
            return stored(attempt.input,record.id,attempt.draftRevision,requireNotNull(record.observedOrigin).read,
                requireNotNull(attempt.observedAuthorization),PrivateInputPhase.PREPARED,null,null,null,null,null,null,InputAuthorityCapture.FRESH_OWNED)
        }
        internal fun retained(record:DraftRecord,attempt:SaveAttempt,job:JobSnapshot):EditorInputAuthority {
            require(attempt.state==SaveState.COMPLETED&&attempt.jobId==job.id&&job.items.size==1&&job.request==OperationRequest.ReplaceContent(attempt.source,attempt.input.location,false,attempt.observedAuthorization!!.consent))
            val item=job.items.single();val checkpoint=requireNotNull(item.checkpoint);require(item.state==ItemState.COMPLETED&&checkpoint.phase==TransferPhase.FINISHED)
            return stored(attempt.input,record.id,attempt.draftRevision,requireNotNull(record.observedOrigin).read,attempt.observedAuthorization,
                PrivateInputPhase.COMPLETED,job.id,job.state,checkpoint.verification,item.observedPathResult,null,null,InputAuthorityCapture.RECORDED_DRAFT)
        }
        internal fun stored(input:PrivateEditorInput,draft:DraftId,revision:Long,opening:ObservedReadReceipt,
            authorization:ObservedSaveAuthorization,phase:PrivateInputPhase,job:JobId?,jobState:JobState?,verification:VerificationReceipt?,
            result:ObservedPathResult?,discardAcceptedAt:Instant?,disposition:PrivateInputDispositionReceipt?,
            capture:InputAuthorityCapture=InputAuthorityCapture.REOPENED):EditorInputAuthority {
            fun bounded(source:ObservedPathSource)=ObservedReadRequest(source,opening.request.acceptedAt,1).owned().source
            fun boundedVerification(value:VerificationReceipt?)=value?.let{v->
                val source=bounded(ObservedPathSource(v.destination.location,PathObservation("verification",v.destination.evidence,EntryMetadata())))
                v.copy(destination=ObservedObject(source.location,source.expected.evidence))
            }
            val verified=boundedVerification(verification)
            val r=result?.let{raw->
                val checks=ArrayList<ObservedPathCheck>();val iterator=raw.checks.iterator()
                while(iterator.hasNext()){require(checks.size<ObservedPathCheck.entries.size);val value=iterator.next();require(value !in checks);checks+=value}
                raw.copy(actual=raw.actual?.let(::bounded),parentAfter=raw.parentAfter?.let{p->bounded(ObservedPathSource(p.location,p.expected)).let{ObservedPathDirectory(it.location,it.expected)}},checks=java.util.Collections.unmodifiableList(checks),verification=boundedVerification(raw.verification))
            }
            return EditorInputAuthority(input,draft,revision,opening,authorization,phase,job,jobState,verified,r,discardAcceptedAt,disposition,capture)
        }
    }
}

class PrivateInputDispositionReview internal constructor(internal val issuer:Any,val token:String,val facts:PrivateInputFacts,
    internal val authority:EditorInputAuthority,internal val preparationToken:String,
    val neverInvokedByThisService:Boolean,
    internal val managed:PreparedManagedInput?=null,actualReview:ManagedInputDiscardReview?=null,
    refusal:Failure?=Failure(FailureCode.UNSUPPORTED,"Original managed input admission/read reservation is unavailable; private copy retained")) {
    internal var actualReview:ManagedInputDiscardReview?=actualReview
        private set
    var refusal:Failure?=refusal
        private set
    internal var querySettled=false
        private set
    internal fun captureActual(actual:ManagedInputDiscardReview){check(actualReview==null&&!querySettled);actualReview=actual}
    internal fun qualify(failure:Failure?){refusal=failure;querySettled=true}
    val eligibility:ManagedDiscardEligibility? get()=actualReview?.facts?.eligibility
    val destinationDurability:ManagedDiscardDestinationDurability? get()=actualReview?.facts?.destinationDurability
    internal val used=java.util.concurrent.atomic.AtomicBoolean(false)
    override fun toString()="PrivateInputDispositionReview(token=$token, input=${facts.inputId})"
}
