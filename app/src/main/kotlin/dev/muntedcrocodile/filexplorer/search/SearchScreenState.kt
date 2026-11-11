package dev.muntedcrocodile.filexplorer.search

import dev.muntedcrocodile.filexplorer.core.*
import java.util.UUID

@JvmInline value class SearchScreenHandle(val value:String){init{UUID.fromString(value)}}
@JvmInline value class SearchRunHandle(val value:String){init{UUID.fromString(value)}}
data class SearchRetention(val rows:Int=2048,val units:Long=2L*1024*1024,val unacknowledged:Int=64){
 init{require(rows in 1..4096&&units in 256..4L*1024*1024&&unacknowledged in 1..256)}
}
data class NativeSearchOptions(val name:NameQuery=NameQuery.Literal(""),val filters:MetadataFilters=MetadataFilters(),
 val content:LiteralContentQuery?=null,val limits:SearchLimits=SearchLimits(maxResults=1000),val retention:SearchRetention=SearchRetention())
enum class SearchRunPhase{QUEUED,RUNNING,FINISHED,FAILED,CANCELLED,RETENTION_LIMIT}
sealed interface SearchObservation{
 val ordinal:Long
 data class Match(override val ordinal:Long,val value:SearchMatch):SearchObservation
 data class Issue(override val ordinal:Long,val value:SearchIssue):SearchObservation
}
data class SearchRunSnapshot(val id:SearchRunHandle,val options:NativeSearchOptions,val phase:SearchRunPhase=SearchRunPhase.QUEUED,
 val observations:List<SearchObservation> = emptyList(),val sequence:Long=0,val acknowledged:Long=0,
 val progress:SearchEvent.ContentProgress?=null,val summary:SearchSummary?=null,val failure:Failure?=null,
 val retainedUnits:Long=0,val active:Boolean=true,val pausedForView:Boolean=true){
 override fun toString()="SearchRunSnapshot(id=$id, phase=$phase, retained=${observations.size}, summary=$summary)"
}
data class SearchScreenSnapshot(val id:SearchScreenHandle,val root:SourceObject,val draft:SearchFormFields=SearchFormFields(),val run:SearchRunSnapshot?=null,val attachedViews:Int=0){
 override fun toString()="SearchScreenSnapshot(id=$id, run=${run?.id})"
}
