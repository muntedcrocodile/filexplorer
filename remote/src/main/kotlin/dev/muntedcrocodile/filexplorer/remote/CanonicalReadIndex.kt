package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import java.util.IdentityHashMap

/** Actual backend index, not another IO quota or caller-created receipt. All admission
 * and actual holder construction happens under the backend's stopped-admission gate.
 * A publication fault restores the original concrete holder and ORIGINAL slot id in a
 * separate recovery record, even though native closure/registry release already ran.
 */
internal class CanonicalReadIndex(private val backendId:String,private val hooks:Hooks=Hooks()) {
    internal class Hooks(val before:(OwnedObservedReadOwner)->Unit={},val after:(OwnedObservedReadOwner)->Unit={})
    private class Record(val slot:OwnedIoRegistry.Slot,val actual:OwnedObservedReadOwner,var failure:Failure?=null)
    private val lock=Any();private val records=IdentityHashMap<OwnedObservedReadOwner,Record>()
    fun requireCapacity()=synchronized(lock){check(records.size<64){"Actual read custody index capacity retained"}}
    fun register(slot:OwnedIoRegistry.Slot,actual:OwnedObservedReadOwner)=synchronized(lock){
        requireCapacity();check(!records.containsKey(actual));records[actual]=Record(slot,actual)
    }
    /** Invoked ONLY by this SAME actual holder's post-registry closedConfirmed hook. */
    fun closedConfirmed(actual:OwnedObservedReadOwner){
        val record=synchronized(lock){checkNotNull(records[actual])}
        try{
            hooks.before(actual)
            synchronized(lock){check(records[actual]===record);records.remove(actual)}
            hooks.after(actual)
        }catch(primary:Throwable){
            synchronized(lock){record.failure=Failure(FailureCode.IO,"Actual read custody publication unconfirmed");records[actual]=record}
            throw primary
        }
    }
    fun originals():List<OwnedObservedReadOwner> = synchronized(lock){records.keys.toList()} // <=64 actual objects
    fun inspect(registry:OwnedIoRegistry,limit:Int):Outcome<OwnedIoCustodySnapshot>{
        if(limit !in 1..1000)return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Invalid custody inspection limit"))
        val base=when(val observed=registry.inspectOwnedIo(limit)){is Outcome.Success->observed.value;is Outcome.Failed->return observed}
        val recovery=synchronized(lock){
            val result=ArrayList<Record>();val it=records.values.iterator()
            while(it.hasNext()&&result.size<=limit){val next=it.next();if(next.failure!=null)result+=next}
            result
        }
        val values=ArrayList<OwnedIoCustodyFact>(minOf(limit,base.entries.size+recovery.size))
        values.addAll(base.entries)
        var extra=false
        for(record in recovery){
            if(values.any{it.owner==record.slot.id})continue
            if(values.size==limit){extra=true;break}
            val observed=record.actual.snapshot()
            values+=OwnedIoCustodyFact(record.slot.id,backendId,OwnedIoOperation.READ,null,observed,observed.request.source,null,
                observed.request.source.location,ObservedReadState.CLOSE_FAILED,record.failure)
        }
        return Outcome.Success(OwnedIoCustodySnapshot(values,base.truncated||extra||recovery.size>limit))
    }
}
