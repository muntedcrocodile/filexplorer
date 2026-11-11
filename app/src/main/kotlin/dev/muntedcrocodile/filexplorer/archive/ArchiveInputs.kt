package dev.muntedcrocodile.filexplorer.archive

import dev.muntedcrocodile.filexplorer.archives.*
import dev.muntedcrocodile.filexplorer.core.*

internal fun <T> frozen(values:Collection<T>, maximum:Int=10000):List<T> {
    val owned=ArrayList<T>();val iterator=values.iterator()
    while(iterator.hasNext()){require(owned.size<maximum);owned+=iterator.next()}
    return java.util.Collections.unmodifiableList(owned)
}
internal fun SourceObject.ownedArchiveSource():SourceObject {
    require(location !is Location.Archive) { "Use an explicitly opened archive member action" }
    require(archiveSourceUnits(this)<=262144)
    return copy(expected=expected.copy())
}
internal fun archiveSourceUnits(source:SourceObject):Long {
    fun location(value:Location,depth:Int=0):Long {
        require(depth<=8)
        return when(value) {
            is Location.Local->value.navigationPath.value.length.toLong()
            is Location.Document->value.documentUri.length.toLong()+value.grantUri.length
            is Location.Remote->value.path.value.length.toLong()+value.endpoint.id.value.length+value.endpoint.host.length+(value.endpoint.share?.length?:0)
            is Location.Archive->value.memberPath.length+location(value.container,depth+1)
        }
    }
    val e=source.expected
    return 256+location(source.location)+(e.objectToken?.length?:0)+(e.revisionToken?.length?:0)+
        ((e.sizeBytes as? Metadata.Synthetic)?.explanation?.length?:0)+((e.modified as? Metadata.Synthetic)?.explanation?.length?:0)
}
internal fun DirectoryBinding.ownedArchiveBinding()=copy(descendants=frozen(descendants,256)).also {
    require(it.descendants.size<=256&&it.parent.location !is Location.Archive)
    require((listOf(it.anchor)+it.descendants).sumOf { directory->archiveSourceUnits(SourceObject(directory.location,ObjectEvidence(directory.objectToken,null))) }<=262144)
}
internal class ArchivePassword(input:CharArray?):AutoCloseable {
    init { require(input==null||input.size<=128) }
    private var value=input?.copyOf()
    private var closed=false
    @Synchronized fun copy():CharArray? { check(!closed);return value?.copyOf() }
    @Synchronized override fun close(){if(!closed){closed=true;value?.fill('\u0000');value=null}}
    override fun toString()="ArchivePassword([redacted])"
}
internal fun ArchiveCreationPlan.owned():ArchiveCreationPlan {
    require(format!=ArchiveFormat.SEVEN_Z&&outputName.length in 1..255&&acknowledgeGeneratedMetadata)
    val chosen=frozen(inputs,256).also{require(it.isNotEmpty())}.map{require(it.rawName.length in 1..4096);it.copy(source=it.source.ownedArchiveSource())}
    require(chosen.sumOf{it.rawName.length+archiveSourceUnits(it.source)}<=2097152)
    return copy(inputs=frozen(chosen))
}
