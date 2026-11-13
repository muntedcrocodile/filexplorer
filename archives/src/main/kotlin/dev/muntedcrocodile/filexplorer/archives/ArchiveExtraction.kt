package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import java.nio.file.Path
import java.security.MessageDigest

internal data class ExtractionContext(val workspace:FileWorkspace,val cache:Path,val budget:Budget,val trees:PrivateTreeFactory,val acquisition:List<ArchiveAcquisition>)
private fun <T> immutable(values:List<T>):List<T> = java.util.Collections.unmodifiableList(values.toList())

/** Complete owned private tree. No source is an archive identity and no user destination is
 * opened. Close only AFTER a real submitted job settles or its uncertain outcome is reconciled. */
class PrivateExtractionTree internal constructor(
    private val owner:PrivateTreeOwner,private val workspace:FileWorkspace,private val root:Path,
    private val captured:SourceObject,private val observations:Map<Location,ObjectEvidence>,
    private val budget:Budget,private val options:ExtractionOptions,val report:ExtractionReport,
):PreparedArchiveOutput {
    @Volatile private var closed=false
    val cleanupId:ArchiveCleanupId get()=owner.id
    override suspend fun source():SourceObject = privateTreeIo {
        if(closed)reject(ArchiveCode.CLOSED)
        val operation=budget.forOperation(currentCoroutineContext()[Job]);operation.check()
        owner.validate{operation.check(1)}
        for((location,evidence)in observations){operation.check(1);if(workspace.inspect(location).value().evidence!=evidence)reject(ArchiveCode.SOURCE_FAILED)}
        owner.validate{operation.check(1)}
        captured
    }
    override suspend fun prepareCopy(destination:Location,binding:DirectoryBinding):OperationRequest.Copy {
        val ownedBinding=binding.copy(descendants=binding.descendants.toList())
        if(destination is Location.Archive)reject(ArchiveCode.UNSUPPORTED)
        if(ownedBinding.parent.location!=destination)reject(ArchiveCode.JOB_GUARANTEE_GAP)
        return copyFromPrivate(source(),destination,ownedBinding,TransferOptions(copyVerification=CopyVerification.SHA256_READ_BACK,
            preserveModificationTime=options.preserveModificationTime,preservePosixMode=options.preservePosixMode))
    }
    override fun close(){closed=true;owner.close()}
    override fun toString()="PrivateExtractionTree([owned private source])"
}

internal fun plannedExtractionMetadataLosses(node:ExtractionNode,options:ExtractionOptions):List<ExtractionMetadataLoss> {
    val member=node.member?:return emptyList()
    val losses=ArrayList<ExtractionMetadataLoss>()
    if(options.preservePosixMode) {
        val mode=member.metadata.mode.valueOrNull()?.bits
        if(mode==null)losses.add(ExtractionMetadataLoss(node.location,ExtractionMetadataField.POSIX_MODE,ExtractionLossReason.NOT_REPORTED))
        else {
            if(mode and 0xe00!=0)losses.add(ExtractionMetadataLoss(node.location,ExtractionMetadataField.POSIX_MODE,ExtractionLossReason.SPECIAL_MODE_BITS))
            if(if(node.directory)mode and 320!=320 else mode and 256==0)losses.add(ExtractionMetadataLoss(node.location,ExtractionMetadataField.POSIX_MODE,ExtractionLossReason.SOURCE_ACCESS_REQUIRED))
        }
    }
    if(options.preserveModificationTime) when(member.metadata.modified) {
        is Metadata.Unknown->losses.add(ExtractionMetadataLoss(node.location,ExtractionMetadataField.MODIFIED_TIME,ExtractionLossReason.NOT_REPORTED))
        is Metadata.Synthetic->losses.add(ExtractionMetadataLoss(node.location,ExtractionMetadataField.MODIFIED_TIME,ExtractionLossReason.SYNTHETIC_TIME))
        else->Unit
    }
    return losses
}
private fun metadata(node:ExtractionNode,options:ExtractionOptions,handle:PrivateTreeHandle,mode:(Int)->Unit,time:(java.time.Instant)->Unit,sync:()->Unit):List<ExtractionMetadataLoss> {
    val member=node.member?:run{sync();return emptyList()}
    val losses=plannedExtractionMetadataLosses(node,options).toMutableList()
    if(options.preservePosixMode)member.metadata.mode.valueOrNull()?.bits?.let { requested ->
        val ordinary=requested and 0x1ff
        if(if(node.directory)ordinary and 320==320 else ordinary and 256!=0) {
            try{mode(ordinary);if(handle.stat.mode and 0x1ff!=ordinary)losses.add(ExtractionMetadataLoss(node.location,ExtractionMetadataField.POSIX_MODE,ExtractionLossReason.UNSUPPORTED))}
            catch(e:CancellationException){throw e}
            catch(e:java.io.InterruptedIOException){throw e}
            catch(e:ArchiveException){throw e}
            catch(_:Exception){losses.add(ExtractionMetadataLoss(node.location,ExtractionMetadataField.POSIX_MODE,ExtractionLossReason.UNSUPPORTED))}
        }
    }
    if(options.preserveModificationTime)member.metadata.modified.valueOrNull()?.let { wanted ->
        try{time(wanted);if(handle.stat.modified!=wanted)losses.add(ExtractionMetadataLoss(node.location,ExtractionMetadataField.MODIFIED_TIME,ExtractionLossReason.PRECISION))}
        catch(e:CancellationException){throw e}
        catch(e:java.io.InterruptedIOException){throw e}
        catch(e:ArchiveException){throw e}
        catch(_:Exception){losses.add(ExtractionMetadataLoss(node.location,ExtractionMetadataField.MODIFIED_TIME,ExtractionLossReason.UNSUPPORTED))}
    }
    sync()
    if(options.metadata==ExtractionMetadataPolicy.REQUIRE_EXACT&&losses.isNotEmpty())reject(ArchiveCode.UNSUPPORTED)
    return losses.distinct()
}
private fun strong(entry:DirectoryEntry,directory:Boolean):SourceObject {
    if(entry.location !is Location.Local||entry.metadata.type !is Metadata.Reported||entry.metadata.type.valueOrNull()!=(if(directory)EntryType.DIRECTORY else EntryType.REGULAR_FILE)||entry.evidence.objectToken.isNullOrBlank()||entry.evidence.revisionToken.isNullOrBlank())reject(ArchiveCode.JOB_GUARANTEE_GAP)
    return SourceObject(entry.location,entry.evidence)
}
internal suspend fun stageExtraction(session:ArchiveSession,selection:ArchiveSelection,outputName:String,options:ExtractionOptions,consent:ArchiveConsent):PrivateExtractionTree {
    // Selection is opaque immutable/issuer-bound, options are already owned before suspension.
    if(outputName.endsWith('/')||safeName(outputName,ArchiveLimits()).size!=1)reject(ArchiveCode.UNSAFE)
    return try { ownedArchiveIo {
        val context=session.extractionContext(selection);val budget=context.budget
        if(safeName(outputName,budget.limits).size!=1)reject(ArchiveCode.UNSAFE)
        val skipped=selection.nodes.filter{it.member?.supported==false||it.unsupportedAncestor!=null}.map {
            SkippedArchiveMember(it.location,if(it.unsupportedAncestor!=null)ExtractionSkipReason.UNSUPPORTED_ANCESTOR else ExtractionSkipReason.UNSUPPORTED_MEMBER,it.unsupportedAncestor)
        }
        if(skipped.isNotEmpty()&&options.unsupported==UnsupportedExtractionPolicy.REJECT)reject(ArchiveCode.UNSUPPORTED)
        val accepted=selection.nodes.filter{it.member?.supported!=false&&it.unsupportedAncestor==null}
        if(accepted.size>budget.limits.entries)reject(ArchiveCode.LIMIT)
        for(node in accepted) {
            budget.check(node.location.memberPath.length.toLong())
            safeName(node.location.memberPath,budget.limits)
            if(options.metadata==ExtractionMetadataPolicy.REQUIRE_EXACT&&plannedExtractionMetadataLosses(node,options).isNotEmpty())reject(ArchiveCode.UNSUPPORTED)
        }
        val owner=PrivateTreeOwner.create(context.cache,budget.limits,context.trees)
        try {
            owner.mkdir(listOf(outputName))
            val entries=ArrayList<ExtractedArchiveEntry>();val directoryEntries=HashMap<Location.Archive,Int>();val losses=ArrayList<ExtractionMetadataLoss>()
            val observations=LinkedHashMap<Location,ObjectEvidence>();var total=0L
            for(node in accepted.filter{it.directory}.sortedBy{it.parts.size}) {
                budget.check(1);owner.mkdir(listOf(outputName)+node.parts)
                directoryEntries[node.location]=entries.size;entries.add(ExtractedArchiveEntry(node.location,true,node.member==null,0,null))
            }
            for(node in accepted.filter{!it.directory}) {
                budget.check();val member=node.member?:reject(ArchiveCode.INVALID)
                val parts=listOf(outputName)+node.parts
                session.materialize(member).use { decoded ->
                    val original=decoded.source();val hash=MessageDigest.getInstance("SHA-256");var bytes=0L
                    val file=owner.createFile(parts);val staged:PrivateNodeStat
                    try {
                        context.workspace.openRead(original.location,original.expected,0).value().useContent({ actual -> withContext(NonCancellable) { withContext(Dispatchers.IO) { actual.closeContent() } } }) { reader ->
                            val buffer=ByteArray(65536)
                            while(true){budget.check();val n=reader.read(buffer,0,budget.reserveRead(buffer.size));if(n<0)break;if(n==0)reject(ArchiveCode.SOURCE_FAILED)
                                bytes+=n;total+=n;if(bytes>member.size||total>budget.limits.expandedBytes)reject(ArchiveCode.LIMIT)
                                budget.check(n.toLong());CacheQuota.reserve(owner.container,n.toLong());file.write(buffer,0,n);hash.update(buffer,0,n)
                            }
                        }
                        if(bytes!=member.size||context.workspace.inspect(original.location).value().evidence!=original.expected)reject(ArchiveCode.SOURCE_FAILED)
                        file.sync();losses.addAll(metadata(node,options,file,file::mode,file::modified,file::sync));staged=file.stat
                    }catch(failure:Throwable){cleanupAfterFailure(failure){file.close()};throw failure}
                    file.close()
                    val location=Location.Local(AbsolutePath(owner.container.resolve(outputName).resolve(node.parts.joinToString("/")).toString()))
                    owner.validatePath(parts){budget.check(1)};val observed=strong(context.workspace.inspect(location).value(),false)
                    if(observed.expected.sizeBytes.valueOrNull()!=bytes)reject(ArchiveCode.SOURCE_FAILED)
                    val readback=MessageDigest.getInstance("SHA-256");var checked=0L
                    context.workspace.openRead(location,observed.expected,0).value().useContent({ actual -> withContext(NonCancellable) { withContext(Dispatchers.IO) { actual.closeContent() } } }) { reader ->val b=ByteArray(65536);while(true){budget.check();val n=reader.read(b,0,budget.reserveRead(b.size));if(n<0)break;if(n==0)reject(ArchiveCode.SOURCE_FAILED);checked+=n;if(checked>bytes)reject(ArchiveCode.SOURCE_FAILED);budget.check(n.toLong());readback.update(b,0,n)}}
                    val digest=hash.digest();if(checked!=bytes||!MessageDigest.isEqual(digest,readback.digest())||context.workspace.inspect(location).value().evidence!=observed.expected)reject(ArchiveCode.SOURCE_FAILED)
                    observations[location]=observed.expected
                    entries.add(ExtractedArchiveEntry(node.location,false,false,bytes,digest.joinToString(""){"%02x".format(it)},member.metadata,PosixMode(staged.mode),staged.modified))
                }
            }
            // Apply directory metadata last so creating children cannot overwrite the chosen mtime.
            for(node in accepted.filter{it.directory}.sortedByDescending{it.parts.size}) {
                budget.check(1);owner.inDirectory(listOf(outputName)+node.parts){dir->
                    losses.addAll(metadata(node,options,dir,dir::mode,dir::modified,dir::sync))
                    val index=directoryEntries.getValue(node.location);val actual=dir.stat
                    entries[index]=entries[index].copy(archiveMetadata=node.member?.metadata?:EntryMetadata(),stagedMode=PosixMode(actual.mode),stagedModified=actual.modified)
                }
            }
            owner.inDirectory(listOf(outputName)){it.sync()};owner.sync();owner.validate{budget.check(1)}
            val root=owner.container.resolve(outputName)
            for(node in accepted.filter{it.directory}) {
                budget.check(1);val location=Location.Local(AbsolutePath(root.resolve(node.parts.joinToString("/")).toString()))
                observations[location]=strong(context.workspace.inspect(location).value(),true).expected
            }
            val source=strong(context.workspace.inspect(Location.Local(AbsolutePath(root.toString()))).value(),true)
            observations[source.location]=source.expected;owner.validate{budget.check(1)}
            PrivateExtractionTree(owner,context.workspace,root,source,observations.toMap(),budget.forOperation(null),options,
                ExtractionReport(immutable(entries),immutable(skipped),immutable(losses.distinct()),context.acquisition,total,options))
        }catch(failure:Throwable){
            withContext(NonCancellable+Dispatchers.IO){cleanupAfterFailure(failure){owner.close()}}
            when(failure){is CancellationException,is java.io.InterruptedIOException,is ArchiveException->throw failure;else->reject(ArchiveCode.PRIVATE_IO)}
        }
    } }catch(failure:Throwable){privateTreeFailure(failure)}
}

private fun privateTreeFailure(failure:Throwable):Nothing = when(failure){is CancellationException,is java.io.InterruptedIOException,is ArchiveException->throw failure;else->reject(ArchiveCode.PRIVATE_IO)}
private suspend fun <T> privateTreeIo(block:suspend ()->T):T = try { withContext(Dispatchers.IO){block()} }
catch(failure:Throwable){when(failure){is CancellationException,is java.io.InterruptedIOException,is ArchiveException->throw failure;else->reject(ArchiveCode.PRIVATE_IO)}}
