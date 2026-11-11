package dev.muntedcrocodile.filexplorer.ui

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.runtime.*

/** Display enablement only. The actual owner rechecks its issuer, generation and exact facts. */
data class JobCustodyPresentation(val summary: String, val canAcknowledgeAddressFacts: Boolean)
fun jobCustodyPresentation(inspection: ApplicationJobInspection): JobCustodyPresentation {
    val owner = inspection.owner
    val canAcknowledge = inspection.phase == ApplicationCustodyPhase.ATTENTION &&
        owner?.quiescent == true && owner.journalCloseConfirmed && !owner.admissionOpen &&
        !owner.unconfirmed.truncated && owner.unconfirmed.entries.isNotEmpty() && inspection.pendingAdmissions == 0
    return JobCustodyPresentation(buildString {
        append("${inspection.phase} · generation ${inspection.generation?.value ?: "none"}\n")
        append("Current-process address metadata; no file repair, retry, deletion or durability authority.\n")
        if (owner != null) append("Admission open: ${owner.admissionOpen} · worker quiescent: ${owner.quiescent} · journal close confirmed: ${owner.journalCloseConfirmed}\n")
        append("Unconfirmed addresses: ${owner?.unconfirmed?.entries?.size ?: 0}${if (owner?.unconfirmed?.truncated == true) "+ (truncated)" else ""} · pending admissions: ${inspection.pendingAdmissions}\n")
        inspection.lastDisposition?.let { append("Last metadata disposition: ${it.generation.value}; ${it.addresses.size} address facts, ${it.admissions.size} actual admission IDs. No file-operation completion implied.\n") }
        if (inspection.phase == ApplicationCustodyPhase.CLOSE_FAILED) append("Actual close failed; acknowledgement cannot release or repair this owner.\n")
    }, canAcknowledge)
}

fun observedJobResultText(result: ObservedPathResult): String = buildString {
    append("OBSERVED_PATH · NON-SNAPSHOT · durability ${result.durability}\n")
    append("Observed content reads: ${result.observedReadBytes} B; not wire/provider cost.\n")
    result.streamedBodyBytesWritten?.let { append("Completed request-body sink writes: $it B; not server persistence or wire overhead.\n") }
    append("Performed checks: ${result.checks.joinToString { it.name }}\n")
    result.verification?.let {
        append("Stream/read-back ${it.digest.algorithm}: ${it.digest.hex} · ${it.readBackBytes} B\n")
        append("Read-back address: ${displayIdentity(it.destination.location)}\n")
        append("Digest does not establish an immutable source version or confirmed durability.\n")
    }
}
