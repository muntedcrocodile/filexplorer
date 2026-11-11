package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.runtime.*
import dev.muntedcrocodile.filexplorer.ui.*

internal sealed interface NativeArchiveRow {
    data class Session(val view:ArchiveBrowseSnapshot):NativeArchiveRow
    data class Member(val row:ArchiveRow,val selected:Boolean):NativeArchiveRow
    data class Input(val input:CreationSource):NativeArchiveRow
    data class Selection(val value:ArchiveSelectionSnapshot):NativeArchiveRow
    data class Resource(val value:OwnedArchiveResource):NativeArchiveRow
    data class Admission(val value:ArchiveAdmission):NativeArchiveRow
    data class Cleanup(val value:RetainedArchiveCleanup):NativeArchiveRow
    data class Reader(val value:ArchiveReaderAttention):NativeArchiveRow
    data class Action(val value:ArchiveActionSnapshot):NativeArchiveRow
    data class Entry(val value:ExtractedArchiveEntry):NativeArchiveRow
    data class Skip(val value:SkippedArchiveMember):NativeArchiveRow
    data class Loss(val value:ExtractionMetadataLoss):NativeArchiveRow
    data class Job(val value:ArchiveJobReport):NativeArchiveRow
}
internal fun NativeArchiveRow.description():String=when(this) {
    is NativeArchiveRow.Session->"SESSION ${view.format} · ${if(view.complete)"complete listing"else"partial/unlisted"}\n${displayIdentity(view.location)}\n${view.failure?.code?:"Read-only snapshot; no durable archive ID"}"
    is NativeArchiveRow.Member->"${if(selected)"☑"else"☐"} ${visible(row.entry.rawName)}${if(row.entry.metadata.type==Metadata.Unknown(UnknownReason.UNSUPPORTED))" · UNSUPPORTED stored entry"else""}\n${displayIdentity(row.entry.location)}\n"+listOf(ListingField.TYPE,ListingField.SIZE,ListingField.MODE,ListingField.MODIFIED).joinToString(" · "){"$it: ${fieldText(row.entry,it,ViewSettings())}"}
    is NativeArchiveRow.Input->"CREATE INPUT ${visible(input.rawName)}\n${displayIdentity(input.source.location)}\nOriginal expected observations retained; regular file only"
    is NativeArchiveRow.Selection->"SELECTION ${value.id.value}\n${value.locations.size} explicit roots · original session ${value.session}"
    is NativeArchiveRow.Resource->"OWNED ${value.kind} · ${value.id}\n${if(value.submissionHeld)"Submission-held: reconcile actual job before release"else"No known admission; explicit release only"}"
    is NativeArchiveRow.Admission->"ADMISSION ${value.phase} · ${value.id}\nActual job ${value.job?.value?:"unknown; never blindly resubmit"} · persisted policy ${value.attemptPolicy}"
    is NativeArchiveRow.Cleanup->"CLEANUP ATTENTION ${value.reason}\n${value.id.value} · ${value.recordedNodes} recorded nodes; concrete ownership only"
    is NativeArchiveRow.Reader->"READER CLEANUP ATTENTION\n${displayIdentity(value.member)}\nExact concrete retry ${value.id.value}"
    is NativeArchiveRow.Action->"ACTION ${value.kind} · ${value.phase}${if(value.active)" (active)"else""}${if(value.cancellationRequested)" · cancellation requested"else""}\n${value.code?:value.failure?.code?:""} · actual session ${value.session?:"—"} / output ${value.output?:"—"} / job ${value.job?.value?:"—"}"
    is NativeArchiveRow.Entry->"EXTRACTED ${if(value.directory)"directory"else"regular file"}${if(value.syntheticDirectory)" (implicit/synthetic)"else""}\n${displayIdentity(value.location)}\n${value.bytes} bytes · staged SHA256 ${value.sha256?:"not a regular-file digest"}\nStaged mode ${value.stagedMode} · mtime ${value.stagedModified}"
    is NativeArchiveRow.Skip->"SKIPPED ${value.reason}\n${displayIdentity(value.location)}\nUnsupported ancestor ${value.unsupportedAncestor?.let(::displayIdentity)?:"none"}"
    is NativeArchiveRow.Loss->"METADATA LOSS ${value.field}: ${value.reason}\n${displayIdentity(value.location)}"
    is NativeArchiveRow.Job->"ACTUAL JOB ${value.id.value} · ${value.state}\n${value.items.size}/${value.totalItems} item receipts retained; staged SHA is separate from final destination readback"
}
