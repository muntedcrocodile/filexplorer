package dev.muntedcrocodile.filexplorer.connections

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.runtime.*
import java.util.UUID

@JvmInline value class ConnectionScreenHandle(val value:String){init{require(UUID.fromString(value).toString()==value)}}
@JvmInline value class ConnectionActionHandle(val value:String){init{require(UUID.fromString(value).toString()==value)}}
@JvmInline value class ConnectionImportHandle(val value:String){init{require(UUID.fromString(value).toString()==value)}}
@JvmInline value class ConnectionSelectionHandle(val value:String){init{require(UUID.fromString(value).toString()==value)}}
enum class ConnectionActionKind{REFRESH,SAVE_METADATA,REPLACE_CREDENTIALS,FORGET_CREDENTIALS,FORGET_PROFILE,ROTATE,CONNECT,DISCONNECT,INSPECT_ROOT,OPEN_ROOT,SELECT_SOURCE,IMPORT_SOURCE,IMPORT_SUPPLIED}
enum class ConnectionActionPhase{QUEUED,RUNNING,SUCCEEDED,FAILED,CANCELLED,NEEDS_ATTENTION}
enum class NativeCaChoice{PLATFORM,KEEP_SAVED,IMPORTED}
/** Public form ONLY: no account name/domain/password/private-key/passphrase bytes. */
data class ConnectionForm(val context:ConnectionAccountContext?=null,val protocol:RemoteProtocol=RemoteProtocol.SFTP,
 val host:String="",val port:String="22",val share:String="",val root:String="/",val authentication:Authentication=Authentication.PASSWORD,
 val sshPins:String="",val credentialKey:ConnectionImportHandle?=null,val selectedSource:ConnectionSelectionHandle?=null,val importMaximumBytes:String="1048577",val importEvidence:ImportEvidenceChoice=ImportEvidenceChoice.STRONG_SOURCE,val caChoice:NativeCaChoice=NativeCaChoice.PLATFORM,val ca:ConnectionImportHandle?=null){
 override fun toString()="ConnectionForm(protocol=$protocol, context=$context)"
 internal fun owned():ConnectionForm{require(host.length<=253&&port.length<=5&&share.length<=255&&root.length<=16384&&sshPins.length<=524288&&importMaximumBytes.length<=20);return copy()}
}
/** Flattened public metadata, with no SavedConnection/ConnectionSpec byte-array backdoor. */
data class NativeSavedConnection(val context:ConnectionAccountContext,val protocol:RemoteProtocol,val host:String,val port:Int,
 val share:String?,val root:String,val authentication:Authentication,val sshPins:List<String>,val remembered:Boolean,
 val address:String,val hasPrivateCa:Boolean,val publicCaFingerprints:List<String>)
data class NativeImportPlan(val source:SourceObject,val kind:ConnectionImportKind,val consent:ConnectionImportConsent,val evidence:ImportEvidenceChoice)
data class ConnectionActionSnapshot(val id:ConnectionActionHandle,val kind:ConnectionActionKind,val context:ConnectionAccountContext?,
 val phase:ConnectionActionPhase=ConnectionActionPhase.QUEUED,val active:Boolean=true,val cancellationRequested:Boolean=false,val code:ConnectionCode?=null,val failure:Failure?=null,
 val importPlan:NativeImportPlan?=null,val resultingContext:ConnectionAccountContext?=null,val route:RemoteRouteHandle?=null,val imported:ConnectionImportHandle?=null,val selection:ConnectionSelectionHandle?=null,val inspectedRoot:DirectoryEntry?=null,val openedTab:TabId?=null){
 override fun toString()="ConnectionActionSnapshot(id=$id, kind=$kind, phase=$phase, active=$active, code=$code)"
}
data class ConnectionSelectionSnapshot(val id:ConnectionSelectionHandle,val source:SourceObject,val kind:ConnectionImportKind)
data class ConnectionImportSnapshot(val id:ConnectionImportHandle,val report:ConnectionImportReport,val size:Int)
data class ConnectionScreenSnapshot(val id:ConnectionScreenHandle,val form:ConnectionForm=ConnectionForm(),
 val profiles:List<NativeSavedConnection> = emptyList(),val routes:Map<RemoteRouteHandle,RemoteRouteSnapshot> = emptyMap(),
 val actions:List<ConnectionActionSnapshot> = emptyList(),val selections:List<ConnectionSelectionSnapshot> = emptyList(),val imports:List<ConnectionImportSnapshot> = emptyList(),
 val runtimeAvailable:Boolean=true,val failure:Failure?=null){
 override fun toString()="ConnectionScreenSnapshot(id=$id, profiles=${profiles.size}, imports=${imports.size}, runtimeAvailable=$runtimeAvailable)"
}
