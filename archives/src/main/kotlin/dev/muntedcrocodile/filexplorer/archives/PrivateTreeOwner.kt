package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import java.nio.file.Path
import java.util.UUID

/** Process-local ownership/cleanup records, NOT a durable extraction journal. Unknown crash
 * directories are never adopted. Slots stay occupied until actual cleanup is acknowledged. */
internal object ExtractionOwners {
    private val owners=LinkedHashMap<ArchiveCleanupId,PrivateTreeOwner>()
    private var acquiring=0
    class Slot internal constructor(){internal var pending=true;fun release()=ExtractionOwners.release(this)}
    @Synchronized fun reserve():Slot {if(owners.size+acquiring>=32)reject(ArchiveCode.LIMIT);acquiring++;return Slot()}
    @Synchronized fun register(slot:Slot,owner:PrivateTreeOwner) {check(slot.pending);slot.pending=false;acquiring--;owners[owner.id]=owner}
    @Synchronized private fun release(slot:Slot){if(slot.pending){slot.pending=false;acquiring--}}
    @Synchronized fun forget(owner:PrivateTreeOwner){owners.remove(owner.id)}
    fun failures(root:Path):List<RetainedArchiveCleanup> = synchronized(this){owners.values.toList()}.filter{it.cacheRoot==root.toAbsolutePath().normalize()&&it.failed&&it.closing}.map{it.record()}
    fun retry(root:Path,id:ArchiveCleanupId) {
        val owner=synchronized(this){owners[id]}?:reject(ArchiveCode.INVALID)
        if(owner.cacheRoot!=root.toAbsolutePath().normalize()||!owner.failed||!owner.closing)reject(ArchiveCode.INVALID)
        owner.close()
    }
}
internal class PrivateTreeOwner private constructor(
    val container:Path,val cacheRoot:Path,private val maximumNodes:Int,private val factory:PrivateTreeFactory,
):AutoCloseable,PrivateTreeResources {
    val id=ArchiveCleanupId(UUID.randomUUID().toString())
    private data class Owned(val parts:List<String>,val directory:Boolean,var identity:String?=null)
    private val nodes=LinkedHashMap<List<String>,Owned>()
    private val handles=LinkedHashSet<PrivateTreeHandle>()
    private lateinit var parent:PrivateTreeDirectory
    private lateinit var anchor:PrivateTreeDirectory
    private var anchorIdentity:String?=null
    private var parentIdentity:String?=null
    private var removed=false
    private var removalSynced=false
    private var retired=false
    private var attention=false
    @Volatile var failed=false;private set
    @Volatile var closing=false;private set
    private var reason=ArchiveCleanupReason.CLEANUP_FAILED
    companion object {
        fun create(cache:Path,limits:ArchiveLimits,factory:PrivateTreeFactory):PrivateTreeOwner {
            // Reserve failed-cleanup custody BEFORE creating a cache path. A full registry
            // must not create an owner whose failed removal cannot be represented.
            val slot=ExtractionOwners.reserve()
            try {
                val container=privateDirectory(cache,limits.cacheBytes)
                val owner=PrivateTreeOwner(container,cache.toAbsolutePath().normalize(),limits.entries+1,factory)
                ExtractionOwners.register(slot,owner)
                try {
                    owner.parent=factory.open(container.parent,owner);owner.parentIdentity=owner.parent.stat.key
                    owner.anchor=factory.open(container,owner);owner.anchorIdentity=owner.anchor.stat.key
                    owner.alias();return owner
                }catch(failure:Throwable){cleanupAfterFailure(failure){owner.close()};throw failure}
            }finally{slot.release()}
        }
    }
    @Synchronized override fun acquired(handle:PrivateTreeHandle){handles.add(handle)}
    @Synchronized override fun released(handle:PrivateTreeHandle){handles.remove(handle)}
    @Synchronized fun record()=RetainedArchiveCleanup(id,reason,nodes.size,Location.Local(AbsolutePath(container.toString())))
    private fun stop(value:ArchiveCleanupReason):Nothing {failed=true;reason=value;reject(ArchiveCode.ATTENTION)}
    private fun ensure(){if(closing||retired)reject(ArchiveCode.CLOSED)}
    private fun same(stat:PrivateNodeStat?,node:Owned) {
        if(node.identity==null)stop(ArchiveCleanupReason.UNOBSERVED_CREATION)
        if(stat==null||stat.key!=node.identity||stat.directory!=node.directory||(!node.directory&&!stat.regular))stop(ArchiveCleanupReason.IDENTITY_CHANGED)
    }
    private fun alias() {
        if(anchorIdentity==null||parentIdentity==null)stop(ArchiveCleanupReason.UNOBSERVED_CREATION)
        if(parent.stat(container.fileName.toString())?.key!=anchorIdentity)stop(ArchiveCleanupReason.IDENTITY_CHANGED)
        factory.open(container.parent,this).use{if(it.stat.key!=parentIdentity)stop(ArchiveCleanupReason.IDENTITY_CHANGED)}
    }
    private inline fun <T> directory(parts:List<String>,checkpoint:()->Unit = {},action:(PrivateTreeDirectory)->T):T {
        var current=anchor
        var primary:Throwable?=null
        try {
            for(i in parts.indices) {
                checkpoint()
                val node=nodes[parts.subList(0,i+1)]?:stop(ArchiveCleanupReason.UNEXPECTED_ENTRY)
                if(!node.directory)stop(ArchiveCleanupReason.IDENTITY_CHANGED)
                same(current.stat(parts[i]),node)
                val next=current.openDirectory(parts[i])
                try{same(next.stat,node)}catch(failure:Throwable){cleanupAfterFailure(failure){next.close()};throw failure}
                if(current!==anchor)current.close()
                current=next
            }
            return action(current)
        }catch(failure:Throwable){primary=failure;throw failure}
        finally{if(current!==anchor){if(primary!=null)cleanupAfterFailure(primary){current.close()}else current.close()}}
    }
    @Synchronized fun mkdir(parts:List<String>) {
        ensure();alias();if(nodes.size>=maximumNodes||parts in nodes)reject(ArchiveCode.LIMIT)
        val node=Owned(parts.toList(),true);nodes[node.parts]=node
        directory(parts.dropLast(1)){dir->
            try{dir.mkdir(parts.last()).use{created->node.identity=created.stat.key;dir.sync()}}
            catch(failure:Throwable){if(node.identity==null){failed=true;reason=ArchiveCleanupReason.UNOBSERVED_CREATION};throw failure}
        }
    }
    @Synchronized fun createFile(parts:List<String>):PrivateTreeFile {
        ensure();alias();if(nodes.size>=maximumNodes||parts in nodes)reject(ArchiveCode.LIMIT)
        val node=Owned(parts.toList(),false);nodes[node.parts]=node
        return directory(parts.dropLast(1)){dir->
            val file=dir.createFile(parts.last())
            try{val stat=file.stat;if(!stat.regular)stop(ArchiveCleanupReason.IDENTITY_CHANGED);node.identity=stat.key;file}
            catch(failure:Throwable){cleanupAfterFailure(failure){file.close()};throw failure}
        }
    }
    @Synchronized fun <T> file(parts:List<String>,action:(PrivateTreeFile)->T):T {
        val node=nodes[parts]?:reject(ArchiveCode.INVALID)
        return directory(parts.dropLast(1)){dir->same(dir.stat(parts.last()),node);dir.openFile(parts.last()).use{same(it.stat,node);action(it)}}
    }
    @Synchronized fun <T> inDirectory(parts:List<String>,action:(PrivateTreeDirectory)->T):T = directory(parts,action=action)
    @Synchronized fun validate(checkpoint:()->Unit = {}) {
        ensure();checkpoint();alias();verifyNodes(checkpoint)
    }
    @Synchronized fun validatePath(parts:List<String>,checkpoint:()->Unit) {
        ensure();checkpoint();alias()
        val node=nodes[parts]?:reject(ArchiveCode.INVALID)
        directory(parts.dropLast(1),checkpoint){checkpoint();same(it.stat(parts.last()),node)}
    }
    private fun verifyNodes(checkpoint:()->Unit = {}) {
        val expected=HashMap<List<String>,MutableSet<String>>()
        expected[emptyList()]=linkedSetOf()
        for(node in nodes.values){checkpoint();expected.getOrPut(node.parts.dropLast(1)){linkedSetOf()}.add(node.parts.last());if(node.directory)expected.getOrPut(node.parts){linkedSetOf()}}
        for((parts,names)in expected)directory(parts,checkpoint){dir->if(dir.names(maximumNodes+1,checkpoint)!=names)stop(ArchiveCleanupReason.UNEXPECTED_ENTRY)}
        for(node in nodes.values)directory(node.parts.dropLast(1),checkpoint){checkpoint();same(it.stat(node.parts.last()),node)}
    }
    @Synchronized fun sync(){ensure();anchor.sync();parent.sync()}
    /** Exclusive private-cache owner trust boundary. Held parents confine operations; leaf
     * stat+unlink is NOT atomic and cannot exclude every same-UID concurrent replacement. */
    @Synchronized override fun close() {
        if(retired)return
        closing=true
        try {
            if(attention)stop(ArchiveCleanupReason.AMBIGUOUS_EFFECT)
            if(!::anchor.isInitialized||!::parent.isInitialized){
                // Acquisition did not establish an anchored identity. Retain the real cache
                // directory and any descriptor in this discoverable record; never adopt it
                // on retry or delete an unobserved replacement by pathname.
                stop(ArchiveCleanupReason.UNOBSERVED_CREATION)
            } else if(!removed) {
                alias()
                // Failed exclusive create with no current entry requires no deletion. An
                // existing unobserved entry is retained for explicit private reconciliation.
                for(node in nodes.values.toList())if(node.identity==null)directory(node.parts.dropLast(1)){dir->
                    if(dir.stat(node.parts.last())==null)nodes.remove(node.parts)else stop(ArchiveCleanupReason.UNOBSERVED_CREATION)
                }
                verifyNodes() // preexisting unexpected/replaced nodes stop BEFORE deletion
                for(node in nodes.values.sortedByDescending{it.parts.size}) {
                    directory(node.parts.dropLast(1)){dir->
                        same(dir.stat(node.parts.last()),node)
                        dir.mode(dir.stat.mode or 448)
                        if(node.directory)dir.openDirectory(node.parts.last()).use{child->same(child.stat,node);child.mode(child.stat.mode or 448);if(child.names(1).isNotEmpty())stop(ArchiveCleanupReason.UNEXPECTED_ENTRY)}
                        try{dir.unlink(node.parts.last(),node.directory)}catch(failure:Throwable){attention=true;reason=ArchiveCleanupReason.AMBIGUOUS_EFFECT;throw failure}
                        nodes.remove(node.parts)
                        dir.sync()
                    }
                }
                if(anchor.names(1).isNotEmpty())stop(ArchiveCleanupReason.UNEXPECTED_ENTRY)
                if(parent.stat(container.fileName.toString())?.key!=anchorIdentity)stop(ArchiveCleanupReason.IDENTITY_CHANGED)
                try{parent.unlink(container.fileName.toString(),true);removed=true}catch(failure:Throwable){attention=true;reason=ArchiveCleanupReason.AMBIGUOUS_EFFECT;throw failure}
            }
            if(!removalSynced){parent.sync();removalSynced=true}
            for(handle in handles.toList())handle.close()
            CacheQuota.releaseTree(container);ExtractionOwners.forget(this);retired=true;failed=false
        }catch(failure:Throwable){failed=true;if(failure is ArchiveException||failure is kotlinx.coroutines.CancellationException||failure is java.io.InterruptedIOException)throw failure;reject(ArchiveCode.ATTENTION)}
    }
}
