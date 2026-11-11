package dev.muntedcrocodile.filexplorer.search

import dev.muntedcrocodile.filexplorer.ui.*

/** A recycled row keeps its producing run, even before the next native frame rebinds it. */
internal data class RenderedSearchRow(val run: SearchRunHandle, val observation: SearchObservation)

/** Escaped presentation only: never parse this string back into an operation address. */
internal fun SearchObservation.description():String=when(this){
 is SearchObservation.Match->buildString{
  append(visible(value.entry.rawName));append('\n');append(displayIdentity(value.entry.location))
  append("\nraw filters: ");append(value.filterFacts.joinToString().ifEmpty{"none"})
  value.content?.let{append(" · verified prefix UTF16 offset ");append(it.firstUtf16Offset);append(" · observed content bytes ");append(it.observedBytes);append(" (remote/provider ");append(it.observedRemoteBytes);append(')')}
 }
 is SearchObservation.Issue->"INCOMPLETE · ${value.code}\n${displayIdentity(value.location)}"+(value.failure?.let{"\n${it.code}: ${visible(it.message)}"}?:"")
}
internal fun SearchRunSnapshot.description():String=buildString{
 append(phase)
 append(" · actual run filename ");append(when(val name=options.name){is NameQuery.Literal->"literal: ${visible(name.value)}";is NameQuery.Glob->"whole-name glob: ${visible(name.value)}";is NameQuery.Regex->"whole-name RE2: ${visible(name.value)}"})
 append(" · form edits do not change this run")
 if(pausedForView)append(" · paused for view/adapter acknowledgement")
 append(" · retained ");append(observations.size);append(" rows / ");append(retainedUnits);append(" logical units")
 summary?.let{append(if(it.complete)"\nFinished · exhaustive within supplied live traversal policy"else"\nFinished INCOMPLETE · never an exhaustive no-match");append(" · visited ");append(it.visitedItems);append(" · matched ");append(it.matchedItems);append(" · issues ");append(it.issues);append(" · observed content bytes ");append(it.observedContentBytes);append(" (remote/provider ");append(it.observedRemoteContentBytes);append(')')}
 if(summary==null)append("\nNo actual Finished summary; retained observations are partial")
 progress?.let{append("\nObserved content bytes ");append(it.totalBytes);append(" · remote/provider ");append(it.remoteBytes)}
 failure?.let{append('\n');append(it.code);append(": ");append(visible(it.message))}
}
