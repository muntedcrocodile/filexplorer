package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import java.util.Collections

/** Frozen archive-side description only. Native tokens and managed admission must
 * come from their original issuers; this plan cannot create/read/delete a tree. */
internal class NativeExtractionPlan private constructor(val rootName:String,val options:ExtractionOptions,
    nodes:List<ExtractionNode>,skipped:List<SkippedArchiveMember>,losses:List<ExtractionMetadataLoss>,
    val regularBytes:Long,val encodedPathBytes:Long,val componentNameBytes:Long,val depthIncludingRoot:Int) {
    val directories:List<ExtractionNode> = immutable(nodes.filter{it.directory}.sortedBy{it.parts.size})
    val files:List<ExtractionNode> = immutable(nodes.filter{!it.directory})
    val skipped:List<SkippedArchiveMember> = immutable(skipped)
    val knownMetadataLosses:List<ExtractionMetadataLoss> = immutable(losses)
    val memberCount:Int get()=directories.size+files.size
    companion object {
        private fun <T> immutable(values:List<T>):List<T> = Collections.unmodifiableList(ArrayList(values))
        fun freeze(actual:ArchiveSession,indexed:List<ArchiveMember>,selection:ArchiveSelection,
            rootName:String,options:ExtractionOptions,operation:Budget):NativeExtractionPlan {
            operation.check()
            if(selection.issuer!==actual)reject(ArchiveCode.INVALID)
            if(rootName.endsWith('/')||safeName(rootName,operation.limits).size!=1)reject(ArchiveCode.UNSAFE)
            var nameBytes=0L;var componentBytes=0L;var depth=1
            fun name(parts:List<String>){
                val sizes=parts.map{it.toByteArray(Charsets.UTF_8).size}
                if(sizes.any{it>255})reject(ArchiveCode.UNSUPPORTED)
                val bytes=sizes.sum()+parts.size-1
                operation.check(bytes.toLong()) // Original aggregate ledger, no new name-work allowance.
                nameBytes+=bytes;componentBytes+=sizes.last()
                if(nameBytes>4L*1024*1024||componentBytes>2_560_000L)reject(ArchiveCode.LIMIT)
            }
            name(listOf(rootName))
            val owned=ArrayList<ExtractionNode>();val byParts=HashMap<List<String>,ExtractionNode>()
            val iterator=selection.nodes.iterator()
            while(iterator.hasNext()){
                operation.check();if(owned.size>=operation.limits.entries)reject(ArchiveCode.LIMIT)
                val node=iterator.next()
                if(node.location.container!=actual.container)reject(ArchiveCode.INVALID)
                val parts=safeName(node.location.memberPath,operation.limits)
                if(parts!=node.parts)reject(ArchiveCode.INVALID)
                val member=node.member
                if(member!=null&&(indexed.getOrNull(member.ordinal)!==member||member.location!=node.location))reject(ArchiveCode.INVALID)
                name(parts);depth=maxOf(depth,parts.size+1)
                val copy=node.copy(parts=immutable(parts))
                if(byParts.put(copy.parts,copy)!=null)reject(ArchiveCode.INVALID)
                owned+=copy
            }
            if(owned.isEmpty()&&!(indexed.isEmpty()&&selection.locations==listOf(Location.Archive(actual.container,""))))reject(ArchiveCode.INVALID)
            val accepted=ArrayList<ExtractionNode>();val skipped=ArrayList<SkippedArchiveMember>();val losses=ArrayList<ExtractionMetadataLoss>()
            var bytes=0L
            for(node in owned){
                operation.check();var parent=node.parts.dropLast(1);var unsupported:Location.Archive?=null
                while(parent.isNotEmpty()){
                    val ancestor=byParts[parent]?:reject(ArchiveCode.INVALID)
                    if(!ancestor.directory)reject(ArchiveCode.UNSAFE)
                    if(ancestor.member?.supported==false)unsupported=ancestor.location
                    parent=parent.dropLast(1)
                }
                if(unsupported!=node.unsupportedAncestor)reject(ArchiveCode.INVALID)
                if(node.member?.supported==false||unsupported!=null){
                    if(options.unsupported==UnsupportedExtractionPolicy.REJECT)reject(ArchiveCode.UNSUPPORTED)
                    skipped+=SkippedArchiveMember(node.location,if(unsupported!=null)ExtractionSkipReason.UNSUPPORTED_ANCESTOR else ExtractionSkipReason.UNSUPPORTED_MEMBER,unsupported)
                    continue
                }
                // Native cache remains0600/0700. Desired archive values are target
                // intent, not cache chmod/readability constraints. Special bits and
                // restrictive modes must be evaluated by the actual target port.
                val planned=ArrayList<ExtractionMetadataLoss>()
                node.member?.let{member->
                    if(options.preservePosixMode&&member.metadata.mode is Metadata.Unknown)
                        planned+=ExtractionMetadataLoss(node.location,ExtractionMetadataField.POSIX_MODE,ExtractionLossReason.NOT_REPORTED)
                    if(options.preserveModificationTime)when(member.metadata.modified){
                        is Metadata.Unknown->planned+=ExtractionMetadataLoss(node.location,ExtractionMetadataField.MODIFIED_TIME,ExtractionLossReason.NOT_REPORTED)
                        is Metadata.Synthetic->planned+=ExtractionMetadataLoss(node.location,ExtractionMetadataField.MODIFIED_TIME,ExtractionLossReason.SYNTHETIC_TIME)
                        else->Unit
                    }
                }
                if(options.metadata==ExtractionMetadataPolicy.REQUIRE_EXACT&&planned.isNotEmpty())reject(ArchiveCode.UNSUPPORTED)
                losses+=planned
                if(!node.directory){
                    val member=node.member?:reject(ArchiveCode.INVALID)
                    if(member.size<0||member.size>operation.limits.memberBytes||member.size>operation.limits.expandedBytes-bytes)reject(ArchiveCode.LIMIT)
                    bytes+=member.size
                }
                accepted+=node
            }
            return NativeExtractionPlan(rootName,options.copy(),accepted,skipped,losses.distinct(),bytes,nameBytes,componentBytes,depth)
        }
    }
}
