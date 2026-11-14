package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import java.security.MessageDigest
import java.util.Collections

/** One private tree per original gate; independent 10001-node manifest, <=64 live FDs. */
data class PrivateArchiveTreeBounds(val maxEntries:Int=10000,val maxDepth:Int=256,
    val maxNameBytes:Long,val maxTotalBytes:Long,val deadlineNanos:Long) {
    init { require(maxEntries in 1..10000 && maxDepth in 1..256 && maxNameBytes in 1..2560000 && maxTotalBytes>=0) }
}
class PrivateArchiveTreeNamespace private constructor(internal val member:PrivateIoMember,
    private val binding:PrivateIoStoreBinding,private val owner:Any,internal val context:LocalStrictEvidenceContext) {
    private var actualCatalog:ManagedTreeCatalogSession?=null
    internal fun attachCatalog(s:ManagedTreeCatalogSession){check(actualCatalog==null);actualCatalog=s}
    internal fun requireCatalog(s:ManagedTreeCatalogSession){check(actualCatalog===s)}
    internal fun catalogOwner()=binding.catalogOwner(member,owner)
    internal fun requireProducer(p:PrivateArchiveTreeProducer){check(production===p)}
    internal fun retired(p:PrivateArchiveTreeProducer){check(production===p && p.state()==PrivateArchiveTreeState.DISPOSED);production=null}
    internal suspend fun openRead(request:StrictReadRequest,p:ManagedTreeReadPermit,registry:OwnedIoRegistry,slot:OwnedIoRegistry.Slot,retain:(OwnedStrictRead)->Unit):Outcome<Unit>{
        return p.consumer.session.openRead(request,p,registry,slot,retain)
    }
    private var production:PrivateArchiveTreeProducer?=null
    companion object {
        fun open(member:PrivateIoMember,binding:PrivateIoStoreBinding,actualReturnedOwner:Any,
            issuedContext:LocalStrictEvidenceContext,retain:(PrivateArchiveTreeNamespace)->Unit):PrivateArchiveTreeNamespace {
            val n=PrivateArchiveTreeNamespace(member,binding,actualReturnedOwner,issuedContext);retain(n);n.validate();return n
        }
    }
    internal fun validate() { member.gate.requireEvidence(context);binding.requireMember(member);member.gate.validateStoreBinding(binding,owner) }
    /** Opt-in owner captured before ANY source scope/task or root CREATE. */
    fun prepareSourceWork(rawRootName:String,bounds:PrivateArchiveTreeBounds,
        retainProducer:(PrivateArchiveTreeProducer)->Unit,retainWork:(NativeTreeSourceWork)->Unit):NativeTreeSourceWork {
        return prepareSourceWorkOwned(rawRootName,bounds,null,retainProducer,retainWork)
    }
    fun prepareSourceWork(rawRootName:String,bounds:PrivateArchiveTreeBounds,chargeOriginalWork:(Int)->Unit,
        retainProducer:(PrivateArchiveTreeProducer)->Unit,retainWork:(NativeTreeSourceWork)->Unit):NativeTreeSourceWork =
        prepareSourceWorkOwned(rawRootName,bounds,chargeOriginalWork,retainProducer,retainWork)
    private fun prepareSourceWorkOwned(rawRootName:String,bounds:PrivateArchiveTreeBounds,chargeOriginalWork:((Int)->Unit)?,
        retainProducer:(PrivateArchiveTreeProducer)->Unit,retainWork:(NativeTreeSourceWork)->Unit):NativeTreeSourceWork{
        privateComponentBytes(rawRootName);val frozen=bounds.copy()
        val work=synchronized(member.gate.monitor){
            member.gate.usable();check(production==null)
            val p=PrivateArchiveTreeProducer(this,frozen);production=p
            NativeTreeSourceWork(p,rawRootName,chargeOriginalWork).also{p.bindSourceWork(it);member.gate.retainTreeSourceWork(it)}
        }
        try{retainProducer(work.producer);retainWork(work);work.captured();work.chargeMetadata(16);synchronized(member.gate.monitor){validate()};return work}
        catch(t:Throwable){work.captureFailed(t);throw t}
    }
    fun begin(rawRootName:String,bounds:PrivateArchiveTreeBounds,retain:(PrivateArchiveTreeProducer)->Unit):PrivateArchiveTreeProducer {
        privateComponentBytes(rawRootName)
        val p=synchronized(member.gate.monitor) { validate();check(production==null);PrivateArchiveTreeProducer(this,bounds).also{production=it} }
        retain(p);p.createRoot(rawRootName);return p
    }
}
enum class PrivateArchiveTreeState { OPENING, BUILDING, SEALING, SEALED, FROZEN, DISPOSED, INCOMPLETE_STOPPED, INCOMPLETE_PROVING, INCOMPLETE_PROVEN, UNKNOWN }
data class PrivateArchiveTreeSnapshot(val state:PrivateArchiveTreeState,val attemptedMembers:Int,val sealedFiles:Int)
data class PrivateArchiveTreeWriterSnapshot(val acquisitionDelivered:Boolean,val sealedAndClosed:Boolean,
    val retirementRequested:Boolean,val closeConfirmed:Boolean)
/** Tokens carry actual issuer linkage; neither paths nor manifest facts can construct one. */
data class PrivateArchiveTreeCreationFacts(val sizeBytes:Long,val mode:Int,val uid:Long,val gid:Long,val device:Long,val inode:Long)
class PrivateArchiveTreeDirectory internal constructor(internal val producer:PrivateArchiveTreeProducer,internal val node:Int,
    val rawName:String,val depth:Int,val creationFacts:PrivateArchiveTreeCreationFacts)
class PrivateArchiveTreeFile internal constructor(internal val producer:PrivateArchiveTreeProducer,internal val node:Int,
    val rawName:String,val sizeBytes:Long,val sha256:String,val actualMetadata:EntryMetadata)
class PrivateArchiveTreeProducer internal constructor(internal val namespace:PrivateArchiveTreeNamespace,private val bounds:PrivateArchiveTreeBounds) {
    internal var sourceWork:NativeTreeSourceWork?=null;private set
    internal fun bindSourceWork(actual:NativeTreeSourceWork){
        check(sourceWork==null&&state==PrivateArchiveTreeState.OPENING&&resources.isEmpty()&&rootToken==null)
        sourceWork=actual
    }
    private val resources=ArrayList<PrivateIoResource>()
    private val metadataOpenings=ArrayList<PrivateIoFileOpening>()
    private val nodeNames=java.util.TreeMap<Int,String>()
    private var actualPlan:List<ManagedTreePlanNode>?=null
    private var planAddressBytes=0L
    private var actualManifest:PrivateArchiveTreeManifest?=null
    private var disposalAcknowledged=false
    @Volatile private var acknowledgedDisposition:ManagedTreeDisposition?=null
    internal var actualConsumer:ManagedTreeConsumer?=null
    private val writers=ArrayList<PrivateArchiveTreeWriter>()
    private val files=ArrayList<PrivateArchiveTreeFile>()
    private val filesByNode=HashMap<Int,PrivateArchiveTreeFile>()
    @Volatile private var sealedCount=0
    private val directories=java.util.IdentityHashMap<PrivateArchiveTreeDirectory,Unit>()
    @Volatile private var entries=0;private var names=0L;private var reservedBytes=0L
    @Volatile private var state=PrivateArchiveTreeState.OPENING
    @Volatile private var actualThread:Thread?=null
    internal fun onOperationThread()=actualThread===Thread.currentThread()
    internal fun operationInProgress()=actualThread!=null
    internal fun <T> operation(action:()->T):T {
        check(!onOperationThread()){ "Cannot reenter actual tree operation" }
        return synchronized(namespace.member.gate.monitor){sourceWork?.checkOperation();actualThread=Thread.currentThread();try{action()}finally{actualThread=null}}
    }
    private var rootToken:PrivateArchiveTreeDirectory?=null
    val root:PrivateArchiveTreeDirectory get()=synchronized(namespace.member.gate.monitor){checkNotNull(rootToken)}
    fun state()=synchronized(namespace.member.gate.monitor){state}
    fun snapshot()=PrivateArchiveTreeSnapshot(state,entries,sealedCount)
    fun files():List<PrivateArchiveTreeFile> = synchronized(namespace.member.gate.monitor){Collections.unmodifiableList(files.toList())}
    internal fun checkpoint() { check(state!=PrivateArchiveTreeState.UNKNOWN);check(System.nanoTime()-bounds.deadlineNanos<0);if(Thread.currentThread().isInterrupted)throw java.util.concurrent.CancellationException("Private tree interrupted") }
    internal fun unknown(){state=PrivateArchiveTreeState.UNKNOWN}
    internal fun knownIncomplete(){
        check(sourceWork!=null)
        if(state==PrivateArchiveTreeState.BUILDING)state=PrivateArchiveTreeState.INCOMPLETE_STOPPED
    }
    internal fun proofNodes():List<Int>{
        check(sourceWork!=null&&state==PrivateArchiveTreeState.INCOMPLETE_STOPPED&&actualManifest==null)
        check(nodeNames.size==entries+1&&writers.all{it.snapshot().closeConfirmed})
        state=PrivateArchiveTreeState.INCOMPLETE_PROVING
        return nodeNames.keys.reversed()
    }
    internal fun proofIndexWork():Int=Math.addExact(Math.multiplyExact(names+nodeNames.size,14L),256L).toInt()
    internal fun proofConfirmed(){check(state==PrivateArchiveTreeState.INCOMPLETE_PROVING);state=PrivateArchiveTreeState.INCOMPLETE_PROVEN}
    internal fun incompleteNodes():List<Int>{check(state==PrivateArchiveTreeState.INCOMPLETE_PROVEN&&actualManifest==null);return nodeNames.keys.reversed()}
    internal fun incompleteDispositionConfirmed(){check(state==PrivateArchiveTreeState.INCOMPLETE_PROVEN&&actualManifest==null);state=PrivateArchiveTreeState.DISPOSED;namespace.retired(this);namespace.member.gate.retireTreeSourceWork(checkNotNull(sourceWork))}
    internal fun cleanupCheckpoint(){check(System.nanoTime()-bounds.deadlineNanos<0);check(!Thread.currentThread().isInterrupted)}
    private fun create(parent:PrivateArchiveTreeDirectory?,name:String,directory:Boolean,maxBytes:Long,capture:(PrivateIoResource)->Unit={}):Pair<PrivateIoResource,Int> {
        val raw=privateComponentBytes(name);require('\\' !in name)
        checkpoint();namespace.validate()
        require(parent==null || (parent.producer===this && directories.containsKey(parent)))
        require(parent==null || parent.depth<bounds.maxDepth)
        require(parent==null || entries<bounds.maxEntries)
        require(raw.size.toLong()<=bounds.maxNameBytes-names && maxBytes>=0 && maxBytes<=bounds.maxTotalBytes-reservedBytes)
        names+=raw.size;reservedBytes+=maxBytes;if(parent!=null)entries++ // Never refund attempted work.
        val r=PrivateIoResource(namespace.member.gate);resources+=r;capture(r);namespace.member.gate.reserve(r)
        try {
            sourceWork?.chargeMetadata(2*(parent?.depth?:0)+raw.size+16)
            nativeResult(NativePrivateIo.treeCreate0(r.token,namespace.member.resource.token,parent?.node?:-1,raw,directory))
            val node=NativePrivateIo.treeNode0(r.token);check(node>=0);nodeNames[node]=name
            return r to node
        } catch(t:Throwable){unknown();throw t}
    }
    internal fun createRoot(name:String)=operation {
        val (r,node)=create(null,name,true,0)
        if(r.closeNow() is Outcome.Failed){unknown();error("Private tree root close unconfirmed")}
        rootToken=PrivateArchiveTreeDirectory(this,node,name,0,creationFacts(node)).also{directories[it]=Unit};state=PrivateArchiveTreeState.BUILDING
    }
    fun directory(parent:PrivateArchiveTreeDirectory,rawName:String,retain:(PrivateArchiveTreeDirectory)->Unit):PrivateArchiveTreeDirectory = operation {
        check(state==PrivateArchiveTreeState.BUILDING)
        require(parent.producer===this && directories.containsKey(parent))
        val (r,node)=create(parent,rawName,true,0)
        val token=PrivateArchiveTreeDirectory(this,node,rawName,parent.depth+1,creationFacts(node))
        try { directories[token]=Unit;retain(token);if(r.closeNow() is Outcome.Failed)error("Private tree directory close unconfirmed");token }
        catch(t:Throwable){unknown();throw t}
    }
    fun file(parent:PrivateArchiveTreeDirectory,rawName:String,maxBytes:Long,retain:(PrivateArchiveTreeWriter)->Unit):PrivateArchiveTreeWriter = operation {
        check(state==PrivateArchiveTreeState.BUILDING)
        privateComponentBytes(rawName);require('\\' !in rawName)
        require(parent.producer===this && directories.containsKey(parent))
        // Actual writer retained by producer AND caller before ANY native acquisition.
        val w=PrivateArchiveTreeWriter(this,parent,rawName,maxBytes);writers+=w
        try { retain(w);val (r,node)=create(parent,rawName,false,maxBytes){w.attach(it,-1)};w.attach(r,node);w }
        catch(t:Throwable){unknown();throw t}
    }
    private fun creationFacts(node:Int):PrivateArchiveTreeCreationFacts {
        val v=LongArray(16);nativeResult(NativePrivateIo.treeStat0(node,v));return PrivateArchiveTreeCreationFacts(v[6],v[2].toInt(),v[4],v[5],v[0],v[1])
    }
    internal fun sealed(file:PrivateArchiveTreeFile){files+=file;filesByNode[file.node]=file;sealedCount=files.size}
    internal fun requireManifestForFreeze(m:PrivateArchiveTreeManifest){check((state==PrivateArchiveTreeState.SEALED || state==PrivateArchiveTreeState.FROZEN) && actualManifest===m && m.producer===this)}
    internal fun requireDisposableManifest(m:PrivateArchiveTreeManifest){check(state==PrivateArchiveTreeState.FROZEN && actualManifest===m && m.producer===this)}
    internal fun dispositionConfirmed(actual:ManagedTreeDisposition){check(state==PrivateArchiveTreeState.FROZEN);acknowledgedDisposition=actual;state=PrivateArchiveTreeState.DISPOSED;disposalAcknowledged=true;namespace.retired(this);sourceWork?.let{namespace.member.gate.retireTreeSourceWork(it)}}
    /** Original concrete acknowledgement only; NOT snapshots, ids or caller facts.
     * Parent still owns durable DISPOSED before the archive clears its cache debit. */
    fun verifyDisposition(actual:ManagedTreeDisposition):Outcome<Unit> {
        if(acknowledgedDisposition!==actual)return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Foreign TREE disposition acknowledgement"))
        val original=actualManifest?:return Outcome.Failed(Failure(FailureCode.IO,"Original TREE manifest unavailable"))
        return actual.verifyOriginal(this,original)
    }
    internal fun requireManifest(m:PrivateArchiveTreeManifest){check(state==PrivateArchiveTreeState.SEALED && actualManifest===m && m.producer===this)}
    internal fun planNodes(maxAddressBytes:Long):List<ManagedTreePlanNode> {
        require(maxAddressBytes in 1..64L*1024*1024)
        val m=checkNotNull(actualManifest);requireManifestForFreeze(m)
        actualPlan?.let{require(planAddressBytes<=maxAddressBytes);return it}
        val prefix=namespace.member.sourceLocation.navigationPath.value.trimEnd('/')
        val lengths=LongArray(m.entries.size);var total=0L
        for(e in m.entries){
            require(e.parentIndex in -1 until e.index)
            lengths[e.index]=Math.addExact(if(e.parentIndex<0)prefix.toByteArray(Charsets.UTF_8).size.toLong() else lengths[e.parentIndex],1L+privateComponentBytes(e.rawName).size)
            total=Math.addExact(total,lengths[e.index]);require(total<=maxAddressBytes) // BEFORE expanded address allocation.
        }
        val dirs=directories.keys.associateBy{it.node};val result=ArrayList<ManagedTreePlanNode>()
        for(e in m.entries){
            val parts=ArrayList<String>();var index=e.index
            while(index>=0){parts+=m.entries[index].rawName;index=m.entries[index].parentIndex}
            val location=Location.Local(AbsolutePath(prefix+"/"+parts.asReversed().joinToString("/")))
            val stat=PrivateIoStat(e.nativeStat.toLongArray())
            val entry=if(e.directory)heldTreeDirectoryEntry(location,stat,namespace.context.bootId) else heldEntry(location,stat,namespace.context.bootId,"android-local-v1")
            result+=ManagedTreePlanNode(e.index,e.parentIndex,entry,SourceObject(location,entry.evidence),filesByNode[e.index],dirs[e.index])
        }
        return Collections.unmodifiableList(result).also{actualPlan=it;planAddressBytes=total}
    }
    internal fun planNode(token:Any):ManagedTreePlanNode {
        val index=when(token){
            is PrivateArchiveTreeFile->{require(filesByNode[token.node]===token && token.producer===this);token.node}
            is PrivateArchiveTreeDirectory->{require(directories.containsKey(token)&&token.producer===this);token.node}
            else->error("Foreign TREE token")}
        val m=checkNotNull(actualManifest);requireManifestForFreeze(m)
        return (actualPlan?:planNodes(8L*1024*1024))[index]
    }
    internal fun currentEntry(node:ManagedTreePlanNode,stat:PrivateIoStat):DirectoryEntry =
        if(node.directory!=null)heldTreeDirectoryEntry(node.source.location as Location.Local,stat,namespace.context.bootId)
        else heldEntry(node.source.location as Location.Local,stat,namespace.context.bootId,"android-local-v1")
    internal fun source(file:PrivateArchiveTreeFile):SourceObject {
        require(filesByNode[file.node]===file && file.producer===this)
        val m=checkNotNull(actualManifest);requireManifest(m)
        return (actualPlan?:planNodes(8L*1024*1024))[file.node].source
    }
    /** Actual producer retains the manifest before delivery. Facts are NOT catalog
     * admission or a read permit; original private namespace remains the issuer. */
    fun sealManifest(chargeWork:(Int)->Unit):Outcome<PrivateArchiveTreeManifest> {
        sourceWork?.manifestAttempt()
        nativeResult(NativePrivateIo.treeManifestAttempt0()) // BEFORE operation/decoder/callback, even if no result is delivered.
        return operation {
        if(state!=PrivateArchiveTreeState.BUILDING)return@operation Outcome.Failed(Failure(FailureCode.IO,"Tree is not healthy building state"))
        try {
            chargeWork(0);checkpoint();namespace.validate()
            check(nodeNames.size==entries+1 && writers.all{it.snapshot().sealedAndClosed && it.snapshot().closeConfirmed})
            state=PrivateArchiveTreeState.SEALING
            chargeWork(Math.multiplyExact(names+nodeNames.size,14L).toInt());checkpoint();nativeResult(NativePrivateIo.treeFreeze0(namespace.member.resource.token))
            // Children first: each actual directory is enumerated/synced only after
            // its descendants' metadata was checked; close ack precedes publication.
            for(node in nodeNames.keys.reversed()) {
                val work=NativePrivateIo.treeWork0(node);check(work>0);chargeWork(work);checkpoint()
                val r=PrivateIoResource(namespace.member.gate);resources+=r;namespace.member.gate.reserve(r)
                try {
                    nativeResult(NativePrivateIo.treeInspect0(r.token,namespace.member.resource.token,node))
                    filesByNode[node]?.let { file ->
                        val hash=MessageDigest.getInstance("SHA-256");val buffer=ByteArray(32768);var offset=0L
                        try {
                            while(offset<file.sizeBytes){val count=minOf(32768L,file.sizeBytes-offset).toInt();chargeWork(count);checkpoint()
                                val n=NativePrivateIo.read0(r.token,buffer,count,offset);if(n<0)nativeResult(-n);check(n in 1..count);hash.update(buffer,0,n);offset+=n}
                            chargeWork(1);checkpoint();check(NativePrivateIo.read0(r.token,buffer,1,offset)==0)
                            nativeResult(NativePrivateIo.treeValidateHash0(r.token,hash.digest()))
                        }finally{buffer.fill(0)}
                    }
                }
                catch(primary:Throwable){if(r.closeNow() is Outcome.Failed)primary.addSuppressed(java.io.IOException("Tree validation resource retained"));throw primary}
                if(r.closeNow() is Outcome.Failed)error("Tree validation close unconfirmed")
            }
            chargeWork(1);checkpoint();namespace.member.forceDirectory{metadataOpenings+=it}
            chargeWork(0);checkpoint();nativeResult(NativePrivateIo.treeFinish0())
            val digest=MessageDigest.getInstance("SHA-256");val output=ArrayList<PrivateArchiveTreeManifestEntry>()
            for((node,name) in nodeNames){
                chargeWork(172+privateComponentBytes(name).size);checkpoint()
                val v=LongArray(16);val facts=IntArray(2);val hash=ByteArray(32)
                nativeResult(NativePrivateIo.treeStat0(node,v));nativeResult(NativePrivateIo.treeEntry0(node,facts,hash))
                val raw=privateComponentBytes(name)
                val encoded=java.nio.ByteBuffer.allocate(4+4+4+raw.size+16*8+32).putInt(facts[0]).putInt(facts[1]).putInt(raw.size).put(raw)
                v.forEach{encoded.putLong(it)};encoded.put(hash);digest.update(encoded.array())
                output+=PrivateArchiveTreeManifestEntry(node,facts[0],name,facts[1]!=0,
                    java.util.Collections.unmodifiableList(v.toList()),if(facts[1]==0)hash.joinToString(""){"%02x".format(it)}else null)
            }
            val manifest=PrivateArchiveTreeManifest(this,output,digest.digest().joinToString(""){"%02x".format(it)})
            actualManifest=manifest;state=PrivateArchiveTreeState.SEALED;Outcome.Success(manifest)
        }catch(primary:Throwable){unknown();if(primary is java.util.concurrent.CancellationException || primary !is Exception)throw primary
            Outcome.Failed(if(primary is StorageFailure)primary.failure else Failure(FailureCode.IO,"Native tree manifest unconfirmed; original tree retained"))}
    }
    }
    internal suspend fun joinSourceWriters():Outcome<Unit>{
        for(w in synchronized(namespace.member.gate.monitor){writers.toList()}){val r=w.closeAndJoin();if(r is Outcome.Failed)return r}
        return Outcome.Success(Unit)
    }
    internal fun joinSourceResources():Outcome<Unit> = synchronized(namespace.member.gate.monitor){
        var confirmed=true
        for(r in resources)if(r.closeNow() is Outcome.Failed)confirmed=false
        for(o in metadataOpenings)if(o.close() is Outcome.Failed)confirmed=false
        if(confirmed)Outcome.Success(Unit)else{unknown();Outcome.Failed(Failure(FailureCode.IO,"Actual tree resource closure unconfirmed"))}
    }
    /** Stops future writes/creation, joins actual captured synchronous work under the
     * original gate lock, then attempts every actual resource once. Incomplete tree
     * remains UNKNOWN; no manifest/source/publication/disposal success inferred. */
    suspend fun freezeAndJoin():Outcome<Unit> {
        // A synchronous owner cannot prove/join a caller's outer worker Job. Refuse
        // busy retirement BEFORE dispatcher/monitor acquisition (also child callbacks).
        // The original source owner must first join that actual worker, then retry.
        if(operationInProgress())return Outcome.Failed(Failure(FailureCode.IO,"Tree operation remains active; no close attempted"))
        if(currentCoroutineContext().fold(false){v,e->v||e is NegativeRetirementContext})return Outcome.Failed(Failure(FailureCode.IO,"Cannot retire tree from owned operation"))
        if(disposalAcknowledged)return checkNotNull(acknowledgedDisposition).closeAndJoin()
        sourceWork?.incompleteDisposition()?.let{return it.closeAndJoin()}
        sourceWork?.let{val r=it.closeAndJoin();if(r is Outcome.Failed)return r}
        actualConsumer?.let{val closed=it.freezeAndJoin();if(closed is Outcome.Failed)return closed}
        return withContext(NonCancellable+Dispatchers.IO){synchronized(namespace.member.gate.monitor){
            val before=state;unknown();var failed=false
            for(r in resources)if(r.closeNow() is Outcome.Failed)failed=true
            for(o in metadataOpenings)if(o.close() is Outcome.Failed)failed=true
            if(failed)Outcome.Failed(Failure(FailureCode.IO,"Actual tree resource close unconfirmed"))else {if(before==PrivateArchiveTreeState.SEALED || before==PrivateArchiveTreeState.FROZEN)state=PrivateArchiveTreeState.FROZEN;Outcome.Success(Unit)}
        }}
    }
}
class PrivateArchiveTreeWriter internal constructor(private val producer:PrivateArchiveTreeProducer,
    private val parent:PrivateArchiveTreeDirectory,private val rawName:String,private val maxBytes:Long) {
    @Volatile private var resource:PrivateIoResource?=null;private var node=-1;private var written=0L;@Volatile private var sealed=false;@Volatile private var stopped=false
    @Volatile private var closeConfirmed=false
    @Volatile private var closingThread:Thread?=null
    private class CloseDeny:kotlin.coroutines.AbstractCoroutineContextElement(Key),NegativeRetirementContext{companion object Key:kotlin.coroutines.CoroutineContext.Key<CloseDeny>}
    fun snapshot()=PrivateArchiveTreeWriterSnapshot(resource!=null,sealed,stopped,closeConfirmed)
    internal fun attach(r:PrivateIoResource,n:Int){resource=r;node=n}
    fun write(bytes:ByteArray,offset:Int=0,length:Int=bytes.size-offset):Int {
        bounds(bytes,offset,length);require(length in 1..32768);val owned=bytes.copyOfRange(offset,offset+length)
        try{return producer.operation{
            producer.checkpoint();check(!stopped && !sealed);require(length.toLong()<=maxBytes-written)
            val n=NativePrivateIo.write0(checkNotNull(resource).token,owned,written);if(n<0)nativeResult(-n);check(n in 1..length);written=Math.addExact(written,n.toLong());n
        }}catch(t:Throwable){producer.unknown();throw t}finally{owned.fill(0)}
    }
    fun sealAndClose(chargeReadback:(Int)->Unit):PrivateArchiveTreeFile = producer.operation{
        producer.checkpoint();check(!stopped && !sealed);val r=checkNotNull(resource);val buffer=ByteArray(32768)
        try{
            chargeReadback(0);producer.checkpoint();check(!stopped);nativeResult(NativePrivateIo.force0(r.token));val before=r.stat(false);before.requireRegular();check(before.size==written)
            val digest=MessageDigest.getInstance("SHA-256");var read=0L
            while(read<written){producer.checkpoint();val count=minOf(32768L,written-read).toInt();chargeReadback(count);producer.checkpoint();check(!stopped)
                val n=NativePrivateIo.read0(r.token,buffer,count,read);if(n<0)nativeResult(-n);check(n in 1..count);digest.update(buffer,0,n);read+=n}
            chargeReadback(1);producer.checkpoint();check(!stopped);check(NativePrivateIo.read0(r.token,buffer,1,read)==0);chargeReadback(0)
            val after=r.stat(false);for(i in listOf(0,1,2,3,4,5,6,10,11,12,13))check(before.values[i]==after.values[i])
            producer.checkpoint();check(!stopped);val hash=digest.digest();nativeResult(NativePrivateIo.treeSeal0(r.token,after.values,hash));if(r.closeNow() is Outcome.Failed)error("Actual tree writer close unconfirmed")
            closeConfirmed=true;producer.checkpoint();check(!stopped)
            // Real file metadata; location used only for numeric projection, NEVER exported as tree authority.
            val metadata=heldEntry(producer.namespace.member.sourceLocation,after,producer.namespace.context.bootId,"android-local-v1").metadata
            PrivateArchiveTreeFile(producer,node,rawName,written,hash.joinToString(""){"%02x".format(it)},metadata).also{sealed=true;stopped=true;producer.sealed(it)}
        }catch(t:Throwable){producer.unknown();throw t}finally{buffer.fill(0)}
    }
    fun abort(){stopped=true;if(producer.sourceWork!=null&&resource!=null&&node>=0)producer.knownIncomplete()else producer.unknown()}
    suspend fun closeAndJoin():Outcome<Unit> {
        if(producer.operationInProgress()||closingThread===Thread.currentThread()||currentCoroutineContext().fold(false){v,e->v||e is NegativeRetirementContext})return Outcome.Failed(Failure(FailureCode.IO,"Tree operation remains active; no close attempted"))
        return withContext(NonCancellable+Dispatchers.IO+CloseDeny()){
            closingThread=Thread.currentThread()
            try{
            val candidate=synchronized(producer.namespace.member.gate.monitor){
                stopped=true;!sealed&&!closeConfirmed&&producer.sourceWork!=null&&node>=0&&producer.state() in setOf(PrivateArchiveTreeState.BUILDING,PrivateArchiveTreeState.INCOMPLETE_STOPPED)
            }
            var budgetConfirmed=false
            if(candidate)try{producer.cleanupCheckpoint();budgetConfirmed=producer.sourceWork!!.chargeMetadata(16)}catch(_:Throwable){producer.unknown()}
            synchronized(producer.namespace.member.gate.monitor){
                if(!sealed&&!closeConfirmed){
                    if(candidate&&budgetConfirmed&&producer.state() in setOf(PrivateArchiveTreeState.BUILDING,PrivateArchiveTreeState.INCOMPLETE_STOPPED)){
                        try{nativeResult(NativePrivateIo.treeIncompleteWriter0(checkNotNull(resource).token,written));producer.knownIncomplete()}catch(_:Throwable){producer.unknown()}
                    }else producer.unknown()
                }
                val result=resource?.closeNow()?:Outcome.Failed(Failure(FailureCode.IO,"Actual tree writer acquisition unconfirmed"))
                if(result is Outcome.Success)closeConfirmed=true else producer.unknown()
                result
            }
            }finally{closingThread=null}
        }
    }
}

/** Immutable original Native snapshot only; parent indexes avoid expanded-path memory.
 * Constructor/issuer reference cannot be reconstructed from public facts. */
class PrivateArchiveTreeManifest internal constructor(internal val producer:PrivateArchiveTreeProducer,
    entries:List<PrivateArchiveTreeManifestEntry>,val sha256:String) {
    val entries:List<PrivateArchiveTreeManifestEntry> = Collections.unmodifiableList(entries.toList())
}
class PrivateArchiveTreeManifestEntry internal constructor(val index:Int,val parentIndex:Int,val rawName:String,
    val directory:Boolean,val nativeStat:List<Long>,val sha256:String?)

/** Actual final directory stat projection, never aggregate or desired archive attrs. */
private fun heldTreeDirectoryEntry(location:Location.Local,stat:PrivateIoStat,boot:String):DirectoryEntry {
    stat.requireDirectory();val v=stat.values
    fun time(i:Int)=java.time.Instant.ofEpochSecond(v[i],v[i+1])
    val size:Metadata<Long> = if(v[6]>=0)Metadata.Reported(v[6])else Metadata.Unknown(UnknownReason.NOT_REPORTED)
    val modified=Metadata.Reported(time(10))
    return DirectoryEntry(location,location.navigationPath.value.substringAfterLast('/'),EntryMetadata(
        type=Metadata.Reported(EntryType.DIRECTORY),mode=Metadata.Reported(PosixMode(v[2].toInt() and 0xFFF)),
        linkCount=Metadata.Reported(v[3]),owner=Metadata.Reported(Principal(v[4],null)),group=Metadata.Reported(Principal(v[5],null)),
        sizeBytes=size,modified=modified,accessed=Metadata.Reported(time(8)),changed=Metadata.Reported(time(12)),
        device=Metadata.Reported(java.math.BigInteger(java.lang.Long.toUnsignedString(v[0]))),
        inode=Metadata.Reported(java.math.BigInteger(java.lang.Long.toUnsignedString(v[1]))),
        allocatedBlocks=if(v[7]>=0)Metadata.Reported(BlockCount(v[7],512))else Metadata.Unknown(UnknownReason.NOT_REPORTED)),
        ObjectEvidence("android-local-v1:$boot:${v[0]}:${v[1]}","${v[12]}:${v[13]}:${v[10]}:${v[11]}:${v[6]}:${v[2]}:${v[4]}:${v[5]}:${v[3]}",size,modified))
}
