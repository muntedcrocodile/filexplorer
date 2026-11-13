package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import java.time.Instant
import java.util.Collections

/** Frozen scalar-call facts only. The original session/member/slot supplies authority. */
sealed interface JobIoRequest {
    val kind:String
    val location:Location
    val hasEffect:Boolean
    fun owned():JobIoRequest
}

/** Exact Local call arguments; no Remote address substitution or stage adoption. */
data class JobLocalIoRequest(override val kind:String,override val location:Location.Local,val expected:ObjectEvidence?=null,
    val offsetBytes:Long?=null,val rawName:String?=null,val creationKind:CreationKind?=null,
    val operationId:String?=null,val stage:StagedObject?=null,val resume:ResumePoint?=null,
    val parent:DirectoryBinding?=null,val destination:DestinationExpectation?=null,
    val guarantee:MutationGuarantee?=null,val mode:PosixMode?=null,val uid:Int?=null,val gid:Int?=null,
    val modified:Instant?=null,val linkTarget:LinkTarget?=null,val published:SourceObject?=null):JobIoRequest {
    override val hasEffect:Boolean get()=kind in EFFECTS
    override fun owned():JobLocalIoRequest {
        require(kind in KINDS)
        var units=0L
        fun text(value:String){require(value.length<=65536);units=Math.addExact(units,value.length.toLong());require(units<=4L*1024*1024)}
        fun address(value:Location):Location.Local{require(value is Location.Local);text(value.navigationPath.value);return value.copy()}
        fun evidence(value:ObjectEvidence):ObjectEvidence{
            value.objectToken?.let(::text);value.revisionToken?.let(::text)
            val size=value.sizeBytes;val modified=value.modified
            if(size is Metadata.Synthetic)text(size.explanation)
            if(modified is Metadata.Synthetic)text(modified.explanation)
            return value.copy()
        }
        fun source(value:SourceObject)=SourceObject(address(value.location),evidence(value.expected))
        val original=address(location)
        require(offsetBytes==null||offsetBytes>=0)
        require((kind=="READ")== (offsetBytes!=null))
        rawName?.let{require(it.isNotEmpty()&&it !in setOf(".","..")&&it.none{c->c=='/'||c=='\u0000'});text(it)}
        require(rawName==null||kind in setOf("CREATE","STAGE","RENAME","PUBLISH","CREATE_LINK"))
        require(kind !in setOf("CREATE","RENAME","PUBLISH","CREATE_LINK")||rawName!=null)
        require((kind=="CREATE")== (creationKind!=null))
        require((kind in setOf("WRITE","PUBLISH","RELEASE_STAGE","CLEANUP_PUBLISHED_STAGE"))==(stage!=null))
        require(resume==null||kind=="WRITE")
        require(kind !in setOf("STAGE","WRITE","PUBLISH","RELEASE_STAGE","CLEANUP_PUBLISHED_STAGE")||operationId!=null)
        operationId?.let{require(it.isNotBlank());text(it)}
        require(mode==null||kind=="SET_MODE");require(kind!="SET_MODE"||mode!=null)
        require(uid==null||uid>=0);require(gid==null||gid>=0)
        require((uid==null&&gid==null)||kind=="SET_OWNER");require(kind!="SET_OWNER"||uid!=null||gid!=null)
        require((kind=="SET_MODIFIED")== (modified!=null))
        require((kind=="CREATE_LINK")== (linkTarget!=null))
        require(destination==null||kind in setOf("RENAME","PUBLISH"))
        require(kind !in setOf("RENAME","PUBLISH")||destination!=null)
        require(kind !in setOf("PUBLISH","REPLACE","RENAME","DELETE","SET_MODE","SET_OWNER","SET_MODIFIED","CLEANUP_PUBLISHED_STAGE")||expected!=null)
        require(kind !in setOf("CREATE","STAGE","RENAME","PUBLISH","DELETE","CREATE_LINK","CLEANUP_PUBLISHED_STAGE")||guarantee!=null)
        require((kind=="CLEANUP_PUBLISHED_STAGE")== (published!=null))
        val frozenParent=parent?.let{binding->
            fun identity(value:DirectoryIdentity)=DirectoryIdentity(address(value.location),value.objectToken.also(::text))
            val anchor=identity(binding.anchor);val children=ArrayList<DirectoryIdentity>();val iterator=binding.descendants.iterator()
            while(iterator.hasNext()){require(children.size<256);children+=identity(iterator.next())}
            DirectoryBinding(anchor,Collections.unmodifiableList(children))
        }
        val frozenStage=stage?.let{value->
            require(value.operationId==operationId&&value.location==location)
            text(value.backendId);text(value.operationId)
            value.copy(location=address(value.location),initialEvidence=evidence(value.initialEvidence))
        }
        val frozenTarget=when(val value=linkTarget){null->null;is LinkTarget.Symbolic->LinkTarget.Symbolic(value.rawTarget.also{require('\u0000' !in it);text(it)});is LinkTarget.Hard->LinkTarget.Hard(source(value.source))}
        return copy(location=original,expected=expected?.let(::evidence),stage=frozenStage,
            resume=resume?.let{value->value.copy(expected=evidence(value.expected),prefixSha256=value.prefixSha256.copy().also{require(it.algorithm==ChecksumAlgorithm.SHA256);text(it.hex)})},
            parent=frozenParent,destination=when(val value=destination){null->null;DestinationExpectation.Absent->value;is DestinationExpectation.Existing->DestinationExpectation.Existing(evidence(value.expected))},
            linkTarget=frozenTarget,published=published?.let(::source))
    }
    companion object {
        private val EFFECTS=setOf("CREATE","STAGE","WRITE","PUBLISH","REPLACE","RENAME","DELETE","SET_MODE","SET_OWNER","SET_MODIFIED","CREATE_LINK","RELEASE_STAGE","CLEANUP_PUBLISHED_STAGE","SYNC_DIRECTORY")
        private val KINDS=EFFECTS+setOf("INSPECT","PROPERTIES","PROTECTION","PARENT","CAPABILITIES","LIST","READ","READ_LINK","REFUSAL_VALIDATION")
    }
}

/** Durable facts only, including unexpected returned addresses. No live owner is restored. */
data class JobIoEffectRecord(val unit:String,val job:JobId,val item:ItemId,val entry:String,
    val backendId:String,val transportOwner:String,val request:JobIoRequest,val returnedAddress:Location?,
    val localRetirementConfirmed:Boolean,val executionScopeJoined:Boolean) {
    fun owned():JobIoEffectRecord {
        for(value in listOf(unit,job.value,item.value,entry,backendId,transportOwner))require(value.length in 1..128)
        val original=request.owned();require(original.hasEffect)
        return copy(request=original,returnedAddress=returnedAddress?.let(::ownedIoReturnedAddress))
    }
    fun remoteOnly():JobRemoteEffectRecord {
        val original=request as? JobRemoteIoRequest?:throw IllegalArgumentException("Local effect cannot be dropped into Remote metadata")
        require(returnedAddress==null||returnedAddress is Location.Remote)
        return JobRemoteEffectRecord(unit,job,item,entry,backendId,transportOwner,original,returnedAddress as? Location.Remote,
            localRetirementConfirmed,executionScopeJoined).owned()
    }
}
internal fun ownedIoReturnedAddress(value:Location):Location {
    var units=0L
    fun text(value:String):String {
        require(value.length<=65536)
        units=Math.addExact(units,value.length.toLong());require(units<=4L*1024*1024)
        return value
    }
    fun address(value:Location,depth:Int):Location {
        require(depth<16)
        return when(value) {
            is Location.Local->Location.Local(AbsolutePath(text(value.navigationPath.value)))
            is Location.Remote->{
                val endpoint=value.endpoint
                Location.Remote(endpoint.copy(id=EndpointId(text(endpoint.id.value)),host=text(endpoint.host),
                    share=endpoint.share?.let(::text)),AbsolutePath(text(value.path.value)))
            }
            is Location.Document->Location.Document(text(value.documentUri),text(value.grantUri))
            is Location.Archive->Location.Archive(address(value.container,depth+1),text(value.memberPath))
        }
    }
    return address(value,0)
}
fun JobRemoteEffectRecord.ioRecord()=JobIoEffectRecord(unit,job,item,entry,backendId,transportOwner,request,returnedAddress,
    localRetirementConfirmed,executionScopeJoined).owned()
