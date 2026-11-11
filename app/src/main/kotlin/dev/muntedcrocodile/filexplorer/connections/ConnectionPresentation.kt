package dev.muntedcrocodile.filexplorer.connections

import dev.muntedcrocodile.filexplorer.runtime.*
import dev.muntedcrocodile.filexplorer.ui.*

/** Every rendered row keeps its exact producing context/owner, never a current list ordinal. */
internal sealed interface NativeConnectionRow{
 data class Profile(val value:NativeSavedConnection):NativeConnectionRow
 data class Route(val value:RemoteRouteSnapshot):NativeConnectionRow
 data class Action(val value:ConnectionActionSnapshot):NativeConnectionRow
 data class Imported(val value:ConnectionImportSnapshot):NativeConnectionRow
 data class Source(val value:ConnectionSelectionSnapshot):NativeConnectionRow
}
internal fun NativeConnectionRow.description():String=when(this){
 is NativeConnectionRow.Profile->"SAVED · ${value.protocol} · revision ${value.context.revision}\n${visible(value.address)}\nContext ${value.context.endpointId.value} · secrets ${if(value.remembered)"encrypted saving selected (key availability not proved)"else"not saved; memory credentials may be absent"}"
 is NativeConnectionRow.Route->"ROUTE · ${value.phase} · revision ${value.context.revision}\n"+(value.root?.location?.let(::displayIdentity)?:"Root check not complete")+"\nCalls ${value.calls} · streams ${value.streams} · stages ${value.stages} · retained effects ${value.attempts.size}"
 is NativeConnectionRow.Action->buildString{append("ACTION · ");append(value.kind);append(" · ");append(value.phase);if(value.active)append(" (active)");if(value.cancellationRequested)append(" · cancellation requested; actual result still authoritative");value.resultingContext?.let{append("\nActual saved revision ");append(it.revision)};value.code?.let{append("\n");append(it)};value.failure?.let{append("\n");append(it.code);append(": ");append(visible(it.message))};value.importPlan?.let{append("\nFrozen ");append(it.evidence);append(" · observed-byte cap ");append(it.consent.maxObservedBytes)}}
 is NativeConnectionRow.Imported->"OWNED BYTES · ${value.report.kind} · ${value.size} bytes\n"+(value.report.source?.location?.let(::displayIdentity)?:"Explicit supplied bytes")+"\n${value.report.evidence?:"No file-source identity asserted"} · observed content ${value.report.observedBytes}"
 is NativeConnectionRow.Source->"SELECTED SOURCE · ${value.kind}\n${displayIdentity(value.source.location)}\nOriginal identity ${!value.source.expected.objectToken.isNullOrBlank()} / revision ${!value.source.expected.revisionToken.isNullOrBlank()} · content not acquired by selection"
}
