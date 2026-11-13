package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.runtime.*
import dev.muntedcrocodile.filexplorer.storage.MutationGuarantee
import java.util.UUID

@JvmInline value class ArchiveScreenHandle(val value:String) { init { require(UUID.fromString(value).toString()==value) } }
@JvmInline value class ArchiveActionHandle(val value:String) { init { require(UUID.fromString(value).toString()==value) } }
@JvmInline value class ArchiveSelectionHandle(val value:String) { init { require(UUID.fromString(value).toString()==value) } }
@JvmInline value class ArchiveReaderCleanupHandle(val value:String)
data class ArchiveRowHandle(val session:String,val generation:Long,val ordinal:Int)
data class ArchiveRow(val handle:ArchiveRowHandle,val entry:DirectoryEntry)
data class ArchiveOpenOptions(val format:ArchiveFormat,val consent:ArchiveConsent)
data class ArchiveCreationPlan(val inputs:List<CreationSource>,val format:ArchiveFormat,val outputName:String,
    val consent:ArchiveConsent,val acknowledgeGeneratedMetadata:Boolean=false)
enum class ArchiveActionKind { OPEN,NESTED,LIST,PARENT,SELECT,CREATE,EXTRACT,MATERIALIZE,PREVIEW,SUBMIT,RECONCILE,RELEASE,REFRESH,CLOSE_SESSION,RETRY_CLEANUP }
enum class ArchiveActionPhase { QUEUED,RUNNING,SUCCEEDED,FAILED,CANCELLED,NEEDS_ATTENTION }
data class ArchiveActionSnapshot(val id:ArchiveActionHandle,val kind:ArchiveActionKind,val phase:ArchiveActionPhase=ArchiveActionPhase.QUEUED,
    val active:Boolean=true,val cancellationRequested:Boolean=false,val code:ArchiveCode?=null,val failure:Failure?=null,
    val session:String?=null,val output:String?=null,val selection:ArchiveSelectionHandle?=null,val job:JobId?=null)
data class ArchiveBrowseSnapshot(val session:String,val format:ArchiveFormat,val root:Location.Archive,val location:Location.Archive,
    val generation:Long,val rows:List<ArchiveRow> = emptyList(),val complete:Boolean=false,val failure:Failure?=null,
    val acquisitions:List<ArchiveAcquisition> = emptyList(),val parentSession:String?=null)
data class ArchiveSelectionSnapshot(val id:ArchiveSelectionHandle,val session:String,val locations:List<Location.Archive>)
enum class ArchivePreviewFormat { UTF8,HEX }
data class ArchivePreview(val row:ArchiveRowHandle,val location:Location.Archive,val format:ArchivePreviewFormat,val observedBytes:Int,val text:String,val complete:Boolean)
data class ArchiveReaderAttention(val id:ArchiveReaderCleanupHandle,val session:String,val member:Location.Archive)
data class ArchiveForm(val format:ArchiveFormat=ArchiveFormat.ZIP,val creationFormat:ArchiveFormat=ArchiveFormat.ZIP,
    val outputName:String="new.zip",val extractionName:String="extracted",val unversioned:Boolean=false,
    val unsupported:UnsupportedExtractionPolicy=UnsupportedExtractionPolicy.REJECT,
    val metadata:ExtractionMetadataPolicy=ExtractionMetadataPolicy.REPORT_LOSSES,val preserveMode:Boolean=true,val preserveTime:Boolean=true,
    val previewMaximum:String="4096",val previewFormat:ArchivePreviewFormat=ArchivePreviewFormat.UTF8,val creationLossesAcknowledged:Boolean=false,
    val session:String?=null,val selection:ArchiveSelectionHandle?=null,val selectedRows:List<ArchiveRowHandle> = emptyList())
data class ArchiveScreenSnapshot(val id:ArchiveScreenHandle,val limits:ArchiveLimits,val policy:MutationGuarantee,val form:ArchiveForm=ArchiveForm(),
    val source:SourceObject?=null,val creation:List<CreationSource> = emptyList(),val destination:DirectoryBinding?=null,
    val sessions:List<ArchiveBrowseSnapshot> = emptyList(),val selections:List<ArchiveSelectionSnapshot> = emptyList(),
    val actions:List<ArchiveActionSnapshot> = emptyList(),val resources:List<OwnedArchiveResource> = emptyList(),
    val admissions:List<ArchiveAdmission> = emptyList(),val cleanup:List<RetainedArchiveCleanup> = emptyList(),
    val report:ArchiveReportPage?=null,val jobs:List<ArchiveJobReport> = emptyList(),val preview:ArchivePreview?=null,
    val readerAttention:List<ArchiveReaderAttention> = emptyList(),val runtimeAvailable:Boolean=true,
    val blocked:Boolean=false,val poisoned:Boolean=false,val failure:Failure?=null,val nativeReport:ArchiveNativeReportPage?=null)

data class ArchiveReportPage(val output:String,val offset:Int,val totalEntries:Int,val totalSkipped:Int,val totalLosses:Int,
    val entries:List<ExtractedArchiveEntry>,val skipped:List<SkippedArchiveMember>,val losses:List<ExtractionMetadataLoss>,
    val regularBytes:Long,val options:ExtractionOptions,val acquisitions:List<ArchiveAcquisition>)
data class ArchiveItemReport(val id:ItemId,val state:ItemState,val destination:Location?,val verification:VerificationReceipt?,
    val failures:List<Failure>,val metadataLosses:List<String>)
data class ArchiveJobReport(val id:JobId,val state:JobState,val totalItems:Int,val items:List<ArchiveItemReport>)

/** Private preparation/desired target facts, not actual destination application or a Source/capability. */
data class ArchiveNativeReportPage(val output:String,val offset:Int,val totalEntries:Int,val totalSkipped:Int,val totalLosses:Int,
    val rootName:String,val entries:List<ArchiveTreeTargetMetadata>,val skipped:List<SkippedArchiveMember>,
    val losses:List<ExtractionMetadataLoss>,val regularBytes:Long,val options:ExtractionOptions,val sourceOrigins:List<ArchiveSourceOrigin>)
