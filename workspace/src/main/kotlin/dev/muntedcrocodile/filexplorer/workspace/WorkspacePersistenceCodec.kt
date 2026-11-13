package dev.muntedcrocodile.filexplorer.workspace

import dev.muntedcrocodile.filexplorer.core.*

/** Bounded powerless persistence values. Identical existing version/checksum/schema;
 * decoding never issues terminal tokens, route membership or restored IO authority. */
object WorkspacePersistenceCodec {
    const val MAX_BYTES:Long=WorkspaceCodec.MAX_BYTES
    fun encode(record:WorkspaceRecord):ByteArray {
        // Never trust public Collection.size before iteration/allocation. Own bounded
        // value snapshots before the original codec performs its validation/maps.
        var remaining=MAX_BYTES/4
        fun <T> own(source:Collection<T>,maximum:Int):List<T> {
            val result=ArrayList<T>();val iterator=source.iterator()
            while(iterator.hasNext()){require(result.size<maximum&&remaining>0);remaining--;result.add(iterator.next())}
            return result
        }
        fun fields(source:Set<ListingField>):Set<ListingField> {
            val copied=own(source,ListingField.entries.size)
            return LinkedHashSet(copied).also{require(it.size==copied.size)}
        }
        fun settings(value:ViewSettings)=value.copy(fields=fields(value.fields))
        val tabs=own(record.tabs,256).map{tab->tab.copy(history=own(tab.history,100_000),selection=own(tab.selection,100_000),
            overrides=tab.overrides.copy(fields=tab.overrides.fields?.let(::fields)))}
        val frozen=record.copy(tabs=tabs,visible=own(record.visible,2),bookmarks=own(record.bookmarks,100_000),
            defaults=settings(record.defaults),presets=own(record.presets,4096).map{it.copy(settings=settings(it.settings))})
        return WorkspaceCodec.encode(frozen)
    }
    fun decode(bytes:ByteArray):WorkspaceRecord {
        require(bytes.size in 36..MAX_BYTES.toInt())
        return WorkspaceCodec.decode(bytes.copyOf())
    }
}
