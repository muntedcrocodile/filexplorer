package dev.muntedcrocodile.filexplorer.search

import dev.muntedcrocodile.filexplorer.core.*

internal fun ownedTypes(types:Set<EntryType>?):Set<EntryType>?=types?.let{
 val result=linkedSetOf<EntryType>();val iterator=it.iterator();var count=0
 while(iterator.hasNext()){require(count++<EntryType.entries.size);val type=iterator.next();require(type in EntryType.entries);result+=type}
 java.util.Collections.unmodifiableSet(result)
}
internal fun NativeSearchOptions.owned():NativeSearchOptions{
 val name=when(val n=name){is NameQuery.Literal->{require(n.value.length<=8192);n.copy()};is NameQuery.Glob->{require(n.value.length<=256);n.copy()};is NameQuery.Regex->{require(n.value.length<=256);n.copy()}}
 return copy(name=name,filters=filters.copy(types=ownedTypes(filters.types)),content=content?.copy(permission=when(val p=content.permission){ContentPermission.LocalOnly->p;is ContentPermission.AllowRemoteCost->p.copy()}),limits=limits.copy(),retention=retention.copy())
}
internal fun SearchFormFields.owned():SearchFormFields{
 require(query.length<=8192&&contentLiteral.length<=8192)
 require(listOf(minimumBytes,maximumBytes,ownerId,groupId,perFileBytes,totalBytes,remoteBytes,depth,items,results,directories,pending,addressUnits,rawNameUnits,contentFiles,retainedRows,retainedUnits).all{it.length<=24})
 require(modifiedFrom.length<=64&&modifiedThrough.length<=64)
 return copy(types=ownedTypes(types))
}
internal fun locationUnits(location:Location,depth:Int=0):Long {
 if(depth>16)return Long.MAX_VALUE/4
 return 64+when(location){
  is Location.Local->location.navigationPath.value.length.toLong()
  is Location.Document->location.documentUri.length.toLong()+location.grantUri.length
  is Location.Remote->location.endpoint.id.value.length.toLong()+location.endpoint.host.length+(location.endpoint.share?.length?:0)+location.path.value.length+64
  is Location.Archive->locationUnits(location.container,depth+1)+location.memberPath.length
 }
}
private fun metadataUnits(value:Metadata<*>):Long=32+(if(value is Metadata.Synthetic)value.explanation.length.toLong()else 0)+when(val raw=value.valueOrNull()){
 is String->raw.length.toLong();is Principal->(raw.name?.length?:0).toLong()+32;is AbsolutePath->raw.value.length.toLong()
 is java.math.BigInteger->(raw.bitLength().toLong()+2)/3+16;else->32
}
internal fun evidenceUnits(value:ObjectEvidence)=64L+(value.objectToken?.length?:0)+(value.revisionToken?.length?:0)+metadataUnits(value.sizeBytes)+metadataUnits(value.modified)
internal fun entryUnits(entry:DirectoryEntry):Long=512+locationUnits(entry.location)+entry.rawName.length+evidenceUnits(entry.evidence)+entry.metadata.let{m->
 listOf(m.type,m.mode,m.linkCount,m.owner,m.group,m.sizeBytes,m.modified,m.accessed,m.changed,m.created,m.symlinkTarget,m.resolvedLocalPath,m.inode,m.device,m.allocatedBlocks).sumOf(::metadataUnits)
}
internal fun SearchMatch.owned():SearchMatch{
 val facts=filterFacts.toList();require(facts.size<=FilterFact.entries.size)
 return copy(entry=entry.copy(metadata=entry.metadata.copy(),evidence=entry.evidence.copy()),filterFacts=java.util.Collections.unmodifiableSet(facts.toSet()),content=content?.let{it.copy(verifiedSource=it.verifiedSource.copy(evidence=it.verifiedSource.evidence.copy()))})
}
internal fun SearchIssue.units():Long=128+locationUnits(location)+(failure?.let{it.message.length.toLong()+128+(it.location?.let(::locationUnits)?:0)}?:0)
