// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import java.io.IOException
import java.util.IdentityHashMap

/** Owned decoded values ONLY. An equal/copied value cannot resolve an actual
 * HELLO/frame/submission, controller, source, mapped lease or Application member. */
class CustodianClientHelloValues internal constructor(service:ByteArray,val policyGeneration:Long,val capabilities:Long) {
    private val service=service.copyOf()
    fun serviceCopy():ByteArray=service.copyOf()
}
class CustodianClientFrameValues internal constructor(val type:Int,val serial:Long,envelope:ByteArray,body:ByteArray) {
    private val envelope=envelope.copyOf();private val body=body.copyOf()
    fun envelopeCopy():ByteArray=envelope.copyOf()
    fun bodyCopy():ByteArray=body.copyOf()
}
/** Actual original objects only; private constructors are not values-to-member APIs. */
class CustodianClientHello private constructor(internal val original:CustodianS8HelloReceipt) {
    internal companion object {fun captured(actual:CustodianS8HelloReceipt)=CustodianClientHello(actual)}
}
class CustodianClientFrame private constructor(internal val original:CustodianS8FrameReceipt) {
    internal companion object {fun captured(actual:CustodianS8FrameReceipt)=CustodianClientFrame(actual)}
}
class CustodianClientSubmission private constructor(internal val original:CustodianSubmission) {
    internal companion object {fun captured(actual:CustodianSubmission)=CustodianClientSubmission(actual)}
}
enum class CustodianClientSubmissionStage { RESERVED, CONSTRUCTING, SENDING, SUBMITTED, UNKNOWN }
data class CustodianClientSubmissionValues(val type:Int,val payloadBytes:Int,val stage:CustodianClientSubmissionStage,
    val serial:Long?,val taskCaptured:Boolean,val workJoined:Boolean,val receiverUnknown:Boolean)
enum class CustodianClientLocalRetirement { LOCAL_WORK_AND_IO_CONFIRMED, HELD }
data class CustodianClientOpeningValues(val producerCaptured:Boolean,val retirementCaptured:Boolean,val workJoined:Boolean,
    val stopped:Boolean,val unknown:Boolean,val retainedLocalFrames:Int,val retainedSubmissions:Int)

/** Concrete fixed-subsystem opening for the terminal's future real journal/owner
 * composition. Captures SAME actual lower opening before every callback/Job/IO.
 * No client/config/socket/stream/KeepAlive, receipt issuer interface, transcript,
 * deployment assertion, reconnection, shell/exec fallback or raw SSH upgrade.
 *
 * Construction/authenticated framing alone never admits a terminal/App mapping.
 * The actual upper original route/journal/controller/source owner is still needed.
 * This new facade is selected by no existing Application path.
 */
class CustodianClientOpening private constructor() {
    companion object {
        const val MANUAL_SUBSYSTEM="filexplorer-custodian-s8"
        fun capture(profile:SftpProfile,retain:(CustodianClientOpening)->Unit):CustodianClientOpening {
            val actual=CustodianClientOpening()
            CustodianSshjOpening.capture(profile){opening->
                actual.opening=opening // original lower owner retained BEFORE foreign callback
                retain(actual)
            }
            return actual
        }
    }
    private val lock=Any()
    private lateinit var opening:CustodianSshjOpening
    private var hello:CustodianClientHello?=null
    private val frames=IdentityHashMap<CustodianS8FrameReceipt,CustodianClientFrame>()
    private val submissions=IdentityHashMap<CustodianSubmission,CustodianClientSubmission>()
    private fun wrapHello(original:CustodianS8HelloReceipt):CustodianClientHello=synchronized(lock){
        hello?.also{if(it.original!==original)throw IOException("Custodian HELLO changed")}
            ?:CustodianClientHello.captured(original).also{hello=it}
    }
    private fun actualHello(actual:CustodianClientHello):CustodianS8HelloReceipt=synchronized(lock){
        if(hello!==actual)throw IOException("Foreign original custodian HELLO")
        actual.original
    }
    private fun wrapFrame(original:CustodianS8FrameReceipt):CustodianClientFrame=synchronized(lock){
        frames[original]?:run{
            if(frames.size>=32)throw IOException("Custodian frame wrapper capacity held")
            CustodianClientFrame.captured(original).also{frames[original]=it}
        }
    }
    private fun actualFrame(actual:CustodianClientFrame):CustodianS8FrameReceipt=synchronized(lock){
        if(frames[actual.original]!==actual)throw IOException("Foreign or locally retired custodian frame")
        actual.original
    }
    private fun wrapSubmission(original:CustodianSubmission):CustodianClientSubmission=synchronized(lock){
        submissions[original]?:run{
            if(submissions.size>=64)throw IOException("Custodian submission wrapper capacity held")
            CustodianClientSubmission.captured(original).also{submissions[original]=it}
        }
    }
    private fun actualSubmission(actual:CustodianClientSubmission):CustodianSubmission=synchronized(lock){
        if(submissions[actual.original]!==actual)throw IOException("Foreign original custodian submission")
        actual.original
    }
    fun inspect():CustodianClientOpeningValues {
        val current=opening.inspect()
        return CustodianClientOpeningValues(current.producerCaptured,current.retirementCaptured,current.workJoined,
            current.stopped,current.unknown,current.ingress?.retainedFrames?:0,current.submissions)
    }
    /** Real SSHJ auth/fixed manual subsystem/HELLO only. Actual HELLO remains in
     * the lower owner even if cancellable delivery fails before this wrapper. */
    suspend fun open(policy:ByteArray):CustodianClientHello=wrapHello(opening.openFramed(policy))
    fun retainedHello():CustodianClientHello=wrapHello(opening.receivedHello())
    private fun helloView(facts:CustodianHelloFacts)=CustodianClientHelloValues(facts.serviceCopy(),facts.policyGeneration,facts.capabilities)
    fun helloValues(actual:CustodianClientHello):CustodianClientHelloValues=helloView(opening.resolveHello(actualHello(actual)))
    fun historicalHelloValues(actual:CustodianClientHello):CustodianClientHelloValues=helloView(opening.historicalHello(actualHello(actual)))
    /** Actual upper consumer task/scope must be retained before calling. The
     * concrete frame wrapper is indexed BEFORE foreign callback/delivery. */
    suspend fun next(actual:CustodianClientHello,retain:(CustodianClientFrame)->Unit):CustodianClientFrame {
        val original=opening.nextFrame(actualHello(actual)){frame->retain(wrapFrame(frame))}
        return wrapFrame(original)
    }
    /** Original actual frames for lost delivery only. No freshness/controller
     * restoration, implicit consume, queue drain or fabricated ingress order. */
    fun retainedFrames(actual:CustodianClientHello):List<CustodianClientFrame> =
        opening.retainedFrames(actualHello(actual)).map{wrapFrame(it)}
    private fun frameView(frame:CustodianWireFrame)=CustodianClientFrameValues(frame.type,frame.serial,frame.envelopeCopy(),frame.bodyCopy())
    fun frameValues(hello:CustodianClientHello,actual:CustodianClientFrame):CustodianClientFrameValues=
        frameView(opening.resolveFrame(actualHello(hello),actualFrame(actual)))
    fun historicalFrameValues(hello:CustodianClientHello,actual:CustodianClientFrame):CustodianClientFrameValues=
        frameView(opening.historicalFrame(actualHello(hello),actualFrame(actual)))
    /** LOCAL buffer/reference ACK only; not remote input/native/durable ACK. */
    fun acknowledgeLocalFrame(hello:CustodianClientHello,actual:CustodianClientFrame) {
        val originalHello=actualHello(hello);val originalFrame=actualFrame(actual)
        opening.acknowledgeFrame(originalHello,originalFrame) // no facade monitor held
        synchronized(lock){check(frames.remove(originalFrame)===actual)}
    }
    /** Unit return is NOT remote input completion. Resolve transportSubmission
     * only for LOCAL bytes/submission knowledge; actual INPUT_RESULT is separate. */
    suspend fun send(hello:CustodianClientHello,type:Int,payload:ByteArray,retain:(CustodianClientSubmission)->Unit) {
        opening.sendFramed(actualHello(hello),type,payload){retain(wrapSubmission(it))}
    }
    fun retainedSubmissions():List<CustodianClientSubmission> = opening.retainedSubmissions().map{wrapSubmission(it)}
    fun transportSubmission(actual:CustodianClientSubmission):CustodianClientSubmissionValues {
        val facts=opening.inspectSubmission(actualSubmission(actual))
        val phase=when(facts.phase){
            CustodianSubmissionPhase.RESERVED->CustodianClientSubmissionStage.RESERVED
            CustodianSubmissionPhase.CONSTRUCTING->CustodianClientSubmissionStage.CONSTRUCTING
            CustodianSubmissionPhase.SENDING->CustodianClientSubmissionStage.SENDING
            CustodianSubmissionPhase.SUBMITTED->CustodianClientSubmissionStage.SUBMITTED
            CustodianSubmissionPhase.UNKNOWN->CustodianClientSubmissionStage.UNKNOWN
        }
        return CustodianClientSubmissionValues(facts.type,facts.payloadBytes,phase,facts.serial,facts.taskCaptured,facts.workJoined,facts.receiverUnknown)
    }
    suspend fun joinSubmission(actual:CustodianClientSubmission):Boolean=opening.joinSubmission(actualSubmission(actual))
    /** Pure nonblocking signal. Upper original actor tasks/metadata/routes remain
     * separately retained; local physical close is not their retirement ACK. */
    fun requestClose()=opening.requestClose()
    suspend fun closeAndJoin():CustodianClientLocalRetirement=when(opening.closeAndJoin()){
        CustodianOpeningSettlement.LOCAL_WORK_AND_IO_CONFIRMED->CustodianClientLocalRetirement.LOCAL_WORK_AND_IO_CONFIRMED
        CustodianOpeningSettlement.HELD->CustodianClientLocalRetirement.HELD
    }
}
