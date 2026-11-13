package dev.muntedcrocodile.filexplorer.storage
import dev.muntedcrocodile.filexplorer.core.*
import java.util.UUID
/** Synchronous bounded metadata operation. Original caller owns its outer worker;
 * no coroutine/timeout thread is launched and this never claims that worker joined. */
class ManagedTreeNodeInspection internal constructor(private val session:ManagedTreeCatalogSession,
    private val producer:PrivateArchiveTreeProducer,private val node:ManagedTreePlanNode,closeActual:(Long)->Int=NativePrivateIo::closeSlot0){
    val id:String=UUID.randomUUID().toString() // Process-only attention key, never object identity/admission.
    private val resource=PrivateIoResource(session.namespace.member.gate,closeActual=closeActual)
    @Volatile private var closed=false
    @Volatile private var failure:Failure?=null
    fun snapshot()=ManagedTreeNodeInspectionSnapshot(id,closed,failure)
    internal fun inspect():Outcome<DirectoryEntry>{
        var primary:Throwable?=null
        var result:Outcome<DirectoryEntry>
        try{
            val actual=synchronized(session.namespace.member.gate.monitor){
                session.validateOriginal();session.namespace.member.gate.reserve(resource)
                val error=NativePrivateIo.treeInspectCurrent0(session.native,resource.token,node.index)
                if(error in listOf(2,20,40,116))fail(FailureCode.CHANGED,"Original TREE node changed")
                nativeResult(error)
                producer.currentEntry(node,resource.stat(true))
            }
            validateEvidence(actual.evidence,node.source.expected)
            if(actual.evidence.sizeBytes!=node.source.expected.sizeBytes || actual.evidence.modified!=node.source.expected.modified)
                fail(FailureCode.CHANGED,"Original TREE source observations changed")
            result=Outcome.Success(actual)
        }catch(t:Throwable){primary=t;result=Outcome.Failed(if(t is StorageFailure)t.failure else Failure(FailureCode.IO,"Original TREE metadata inspection unavailable"))}
        val settled=resource.closeNow()
        if(settled is Outcome.Failed){failure=settled.failure
            if(primary!=null)primary.addSuppressed(java.io.IOException("Actual TREE metadata resource retained"))
            result=settled
        }else{closed=true;session.retireInspection(this)}
        primary?.let{if(it is java.util.concurrent.CancellationException || it !is Exception)throw it}
        return result
    }
}
data class ManagedTreeNodeInspectionSnapshot(val id:String,val closeConfirmed:Boolean,val failure:Failure?)
