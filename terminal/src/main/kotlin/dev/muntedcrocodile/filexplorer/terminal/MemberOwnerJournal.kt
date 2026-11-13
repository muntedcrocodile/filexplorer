// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import java.io.IOException
import java.util.Collections

/** Closed implementation family; public facts/interfaces cannot replace actor custody. */
internal sealed interface LocalOwnerJournalStore:AutoCloseable {
    fun snapshot():List<OwnerJournal.Record>
    fun put(record:OwnerJournal.Record)
    fun retire(key:String,tombstone:OwnerJournal.Record)
}

/** Same v1 image/anchor; Native actual controls. No adoption of an unanchored old
 * directory, new process/session authority, command replay or record eviction. */
internal class MemberOwnerJournal private constructor(private val parent:PrivateIoMember,
    private val opening:TerminalMemberStoreOpening):LocalOwnerJournalStore {
    private val serial=Any();private var records:Map<String,OwnerJournal.Record> = emptyMap()
    private var poisoned=false;private var closed=false
    private val directory:PrivateIoMember
    val binding:PrivateIoStoreBinding
    init {
        opening.enter(this) // actual partial object retained before first metadata/FD
        binding=opening.owner(parent,"terminal-owner.native-lock",this)
        check(opening.probe(parent,"terminal-owner.native-anchor.next") is PrivateIoProbe.Missing)
        val anchor=opening.probe(parent,"terminal-owner.native-anchor")
        val child=opening.probe(parent,"terminal-owner")
        if(anchor is PrivateIoProbe.Missing&&child is PrivateIoProbe.Missing){
            opening.write(parent,"terminal-owner.native-anchor.next","terminal-owner.native-anchor","INITIALIZING\n".toByteArray())
            directory=opening.child(parent,"terminal-owner",true);opening.force(parent)
            write(emptyMap())
            opening.write(directory,"initialized-v1.next","initialized-v1","FXOWNER1\n".toByteArray())
            opening.write(parent,"terminal-owner.native-anchor.next","terminal-owner.native-anchor","READY1\n".toByteArray())
        }else{
            check(anchor is PrivateIoProbe.Present&&child is PrivateIoProbe.Present&&child.type==PrivateIoNodeType.DIRECTORY&&child.mode and 0x1ff==0x1c0)
            check(opening.read(parent,"terminal-owner.native-anchor",7).contentEquals("READY1\n".toByteArray()))
            directory=opening.child(parent,"terminal-owner",false)
            check(opening.probe(directory,"owner-v1.next") is PrivateIoProbe.Missing)
            check(opening.probe(directory,"initialized-v1.next") is PrivateIoProbe.Missing)
            check(opening.read(directory,"initialized-v1",9).contentEquals("FXOWNER1\n".toByteArray()))
            records=OwnerJournalImageCodec.decode(opening.read(directory,"owner-v1.bin",OwnerJournalImageCodec.MAX_BYTES))
        }
        check(opening.names(directory).all{it in setOf("owner-v1.bin","initialized-v1")})
        opening.published()
    }
    companion object {
        fun open(parent:PrivateIoMember,retain:(TerminalMemberStoreOpening)->Unit):MemberOwnerJournal =
            openOwned(parent,TerminalMemberStoreOpening(TerminalStoreModes.owner),retain)
        internal fun openOwned(parent:PrivateIoMember,opening:TerminalMemberStoreOpening,retain:(TerminalMemberStoreOpening)->Unit):MemberOwnerJournal {
            retain(opening) // BEFORE mode, metadata, Native resource reservation or lock IO
            try{return MemberOwnerJournal(parent,opening)}catch(original:Throwable){opening.failed(original);throw original}
        }
    }
    private fun write(next:Map<String,OwnerJournal.Record>)=
        opening.write(directory,"owner-v1.next","owner-v1.bin",OwnerJournalImageCodec.encode(next))
    override fun snapshot()=synchronized(serial){Collections.unmodifiableList(records.values.toList())}
    override fun put(record:OwnerJournal.Record)=synchronized(serial){
        check(!closed&&!poisoned&&opening.usable())
        if(record.key !in records&&records.size>=OwnerJournalImageCodec.MAX_RECORDS)throw IOException("Owner journal capacity; no eviction")
        val next=LinkedHashMap(records);next[record.key]=record
        OwnerJournalImageCodec.encode(next) // pre-effect bounded admission
        try{opening.operation{write(next)};records=next}catch(original:Throwable){poisoned=true;throw original}
    }
    override fun retire(key:String,tombstone:OwnerJournal.Record)=synchronized(serial){
        check(!closed&&!poisoned&&opening.usable())
        val previous=records[key]?:throw IOException("Unknown journal record")
        if(!previous.consumed)throw IOException("Unconsumed/UNKNOWN record held")
        if(tombstone.key!=key&&tombstone.key in records)throw IOException("Tombstone identity already used")
        val next=LinkedHashMap(records);next.remove(key);next[tombstone.key]=tombstone
        OwnerJournalImageCodec.encode(next)
        try{opening.operation{write(next)};records=next}catch(original:Throwable){poisoned=true;throw original}
    }
    override fun close()=synchronized(serial){
        if(closed)return@synchronized
        if(poisoned)throw IOException("Original Native terminal journal remains uncertain")
        if(opening.closeResources() is Outcome.Failed)throw IOException("Original terminal metadata resources held")
        closed=true
    }
}
