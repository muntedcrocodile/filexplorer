package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.editor.*
import java.util.UUID

@JvmInline value class EditorDocumentHandle(val value:String){init{UUID.fromString(value)}}
/** Observed CONTENT bytes, not transport/billing. Opening can first read the configured
 * editing limit+1, then a read-only viewer rereads from0 under its separately announced cap. */
data class EditorReadConsent(val maximumOpenBytes:Long,val maximumViewerBytes:Long){
 init{require(maximumOpenBytes in 0..(64L*1024*1024+1));require(maximumViewerBytes in 0..64L*1024*1024)}
}
enum class EditorMode{EDITABLE,TEXT_VIEWER,HEX_VIEWER}
enum class ObservedEditorPurpose{EDITABLE_DRAFT,TEXT_VIEWER,HEX_VIEWER}
data class EditorObservedStatus(val interpretation:ObservedPathInterpretation,val acceptedAt:java.time.Instant,
 val maximumBytes:Long,val observedBytes:Long,val eofObserved:Boolean,val openingHadObjectToken:Boolean,val openingHadRevisionToken:Boolean)
data class EditorPrivateInputSummary(val id:String,val bytes:Long,val digest:Digest)
/** UI facts only; no private Location, full request, input source or cleanup authority. */
data class EditorSaveStatus(val state:SaveState,val draftRevision:Long,val jobId:JobId?,val policy:SavePolicy,
 val input:EditorPrivateInputSummary,val failure:Failure?)
internal fun SaveAttempt.screenStatus()=EditorSaveStatus(state,draftRevision,jobId,policy,
 EditorPrivateInputSummary(input.id,input.bytes,input.digest),failure?.copy(location=null))
internal fun ObservedReadRequest.screenStatus(bytes:Long=0,eof:Boolean=false)=EditorObservedStatus(source.interpretation,acceptedAt,
 maxObservedBytes,bytes,eof,source.expected.evidence.objectToken!=null,source.expected.evidence.revisionToken!=null)
data class EditorWindow(val lease:String,val sequence:Long,val revision:Long,val start:Long,val text:String,val totalChars:Int?,val firstLine:Long=1,val selectionStart:Int=0,val selectionEnd:Int=0){
 override fun toString()="EditorWindow(start=$start, length=${text.length}, revision=$revision)"
}
data class EditorDocumentState(val handle:EditorDocumentHandle,val source:ObservedObject,val draft:DraftId?,val mode:EditorMode,
 val window:EditorWindow,val format:TextFormat?=null,val dirty:Boolean=false,val canUndo:Boolean=false,val canRedo:Boolean=false,
 val historyLimited:Boolean=false,val save:EditorSaveStatus?=null,val find:FindResult?=null,val findQuery:FindQuery?=null,val syntax:List<SyntaxSpan> = emptyList(),
 val readConsent:EditorReadConsent?=null,val busy:Boolean=false,val failure:Failure?=null,val notice:String?=null,val rejectedBuffer:String?=null,val rejectedEdit:EditorAction.Edit?=null,
 val viewerBytes:Long=0,val viewerLimit:Long=0,val pageReady:Boolean=false,val eof:Boolean=false,val closed:Boolean=false,
 val observed:EditorObservedStatus?=null,val preparedSave:EditorPreparedSaveFacts?=null,val admission:EditorAdmissionFacts?=null){
 override fun toString()="EditorDocumentState(handle=$handle, mode=$mode, dirty=$dirty, closed=$closed)"
}
sealed interface EditorAction{
 data class Edit(val handle:EditorDocumentHandle,val lease:String,val sequence:Long,val before:String,val after:String,val caret:Int,val windowStart:Long=0):EditorAction{override fun toString()="Edit(handle=$handle, sequence=$sequence, before=${before.length}, after=${after.length})"}
 data class Undo(val handle:EditorDocumentHandle):EditorAction
 data class Redo(val handle:EditorDocumentHandle):EditorAction
 data class GoToLine(val handle:EditorDocumentHandle,val line:Long):EditorAction
 data class WindowAt(val handle:EditorDocumentHandle,val offset:Int):EditorAction
 data class Find(val handle:EditorDocumentHandle,val query:FindQuery):EditorAction
 data class Replace(val handle:EditorDocumentHandle,val replacement:String,val expected:FindResult,val explicitWindowScope:Boolean=false):EditorAction{override fun toString()="Replace(handle=$handle, replacementLength=${replacement.length}, windowScope=$explicitWindowScope)"}
 data class Format(val handle:EditorDocumentHandle,val format:TextFormat):EditorAction
 data class Newlines(val handle:EditorDocumentHandle,val newline:Newline):EditorAction
 data class Save(val handle:EditorDocumentHandle,val policy:SavePolicy=SavePolicy.REQUIRE_ATOMIC):EditorAction
 data class Reconcile(val handle:EditorDocumentHandle):EditorAction
 data class RetryRejected(val handle:EditorDocumentHandle,val lease:String,val sequence:Long):EditorAction
 data class DiscardRejected(val handle:EditorDocumentHandle):EditorAction
 data class NextPage(val handle:EditorDocumentHandle):EditorAction
 data class SubmitObserved(val handle:EditorDocumentHandle,val preparedToken:String):EditorAction
}
