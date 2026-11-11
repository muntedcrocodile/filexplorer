package dev.muntedcrocodile.filexplorer.search

import dev.muntedcrocodile.filexplorer.core.*
import java.time.Instant

enum class SearchDialect{LITERAL,GLOB,REGEX}
/** Process-retained form only: changing a field never starts/repeats content IO. */
data class SearchFormFields(
 val query:String="",val dialect:SearchDialect=SearchDialect.LITERAL,val types:Set<EntryType>?=null,
 val minimumBytes:String="",val maximumBytes:String="",val modifiedFrom:String="",val modifiedThrough:String="",val ownerId:String="",val groupId:String="",
 val unknown:UnknownFilter=UnknownFilter.MARK_INCOMPLETE,val synthetic:SyntheticFilter=SyntheticFilter.REJECT_AS_UNKNOWN,
 val contentEnabled:Boolean=false,val contentLiteral:String="",val encoding:ContentEncoding=ContentEncoding.AUTO_UNICODE,
 val perFileBytes:String="16777216",val totalBytes:String="67108864",val allowRemoteProvider:Boolean=false,val remoteBytes:String="67108864",
 val depth:String="64",val items:String="100000",val results:String="1000",val directories:String="10000",val pending:String="4096",val addressUnits:String="4194304",val rawNameUnits:String="4096",val contentFiles:String="1000",
 val retainedRows:String="2048",val retainedUnits:String="2097152",
){
 override fun toString()="SearchFormFields(dialect=$dialect, queryLength=${query.length}, content=$contentEnabled)"
 fun options():NativeSearchOptions{
  fun number(value:String):Long=value.toLongOrNull()?:throw IllegalArgumentException("Enter raw integer bounds")
  fun optional(value:String):Long?=if(value.isEmpty())null else number(value)
  fun int(value:String):Int=Math.toIntExact(number(value))
  val name=when(dialect){SearchDialect.LITERAL->NameQuery.Literal(query);SearchDialect.GLOB->NameQuery.Glob(query);SearchDialect.REGEX->NameQuery.Regex(query)}
  val filters=MetadataFilters(types,optional(minimumBytes),optional(maximumBytes),modifiedFrom.takeIf{it.isNotEmpty()}?.let(Instant::parse),modifiedThrough.takeIf{it.isNotEmpty()}?.let(Instant::parse),optional(ownerId),optional(groupId),unknown,synthetic)
  val content=if(!contentEnabled)null else LiteralContentQuery(contentLiteral,encoding,number(perFileBytes),number(totalBytes),if(allowRemoteProvider)ContentPermission.AllowRemoteCost(number(remoteBytes))else ContentPermission.LocalOnly)
  return NativeSearchOptions(name,filters,content,SearchLimits(int(depth),number(items),number(results),int(directories),int(pending),number(addressUnits),int(rawNameUnits),int(contentFiles)),SearchRetention(int(retainedRows),number(retainedUnits)))
 }
}
