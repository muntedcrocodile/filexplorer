package dev.muntedcrocodile.filexplorer.core

import java.time.Instant
import kotlin.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ObservedReadTest {
    private val id=ObservedReadId("00000000-0000-0000-0000-000000000001")
    private fun source()=ObservedPathSource(Location.Remote(RemoteEndpoint(EndpointId("account:revision"),RemoteProtocol.SMB3,"approved",24445,"exact-share"),AbsolutePath("/raw %2F/雪")),
        PathObservation("雪",ObjectEvidence(null,null,Metadata.Reported(4)),EntryMetadata(type=Metadata.Synthetic(EntryType.REGULAR_FILE,"actual SMB interpretation"))),ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE)
    private fun <T> immediate(block:suspend()->T):T {var answer:Result<T>?=null;block.startCoroutine(object:Continuation<T>{override val context=EmptyCoroutineContext;override fun resumeWith(result:Result<T>){answer=result}});return requireNotNull(answer){"Default port unexpectedly suspended"}.getOrThrow()}
    private fun unreachable():Nothing=error("Unapproved legacy/IO port reached")
    @Test fun defaultFacadeNeverAcquiresOrForwardsLegacyReader(){
        val workspace=object:FileWorkspace {
            override suspend fun inspect(location:Location):Outcome<DirectoryEntry> = unreachable()
            override suspend fun capabilities(location:Location):Outcome<LocationCapabilities> = unreachable()
            override suspend fun parent(location:Location):Outcome<ParentNavigation> = unreachable()
            override suspend fun list(location:Location,emit:suspend(ListingEvent)->Unit):Outcome<Unit> = unreachable()
            override suspend fun openRead(location:Location,expected:ObjectEvidence?,offsetBytes:Long):Outcome<ContentReader> = unreachable()
            override suspend fun submit(request:OperationRequest):Outcome<JobId> = unreachable()
            override suspend fun observeJob(id:JobId,emit:suspend(JobSnapshot)->Unit):Outcome<Unit> = unreachable()
            override suspend fun jobs():Outcome<List<JobSnapshot>> = unreachable()
            override suspend fun controlJob(id:JobId,control:JobControl):Outcome<Unit> = unreachable()
        }
        for(cap in listOf(0L,4L)) {var retained=false;val result=immediate{workspace.openReadObserved(ObservedReadRequest(source(),Instant.EPOCH,cap)){retained=true}}
            assertEquals(FailureCode.UNSUPPORTED,(result as Outcome.Failed).failure.code);assertFalse(retained)}
    }
    @Test fun frozenRequestRetainsRawContextAndSyntheticFactsWithoutInventedIdentity(){
        val chosen=source();val frozen=ObservedReadRequest(chosen,Instant.EPOCH,4).owned()
        assertEquals(chosen,frozen.source);assertTrue(frozen.source.expected.metadata.type is Metadata.Synthetic)
        assertNull(frozen.source.expected.evidence.objectToken);assertNull(frozen.source.expected.evidence.revisionToken)
        assertFalse(frozen.toString().contains("approved"));assertEquals("/raw %2F/雪",(frozen.source.location as Location.Remote).path.value)
    }
    @Test fun boundedRequestAndReceiptRejectContradictionsAndOwnCheckLists(){
        val request=ObservedReadRequest(source(),Instant.EPOCH,4);val entry=source().let{DirectoryEntry(it.location,it.expected.rawName,it.expected.metadata,it.expected.evidence)}
        val checks=mutableListOf(ObservedReadCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_READ)
        val receipt=ObservedReadReceipt(id,request,entry,null,4,1,false,checks);checks.clear();assertEquals(1,receipt.checks.size);assertFalse(receipt.eofObserved)
        try{(receipt.checks as MutableList).clear();fail("Mutable receipt")}catch(_:UnsupportedOperationException){}
        try{ObservedReadReceipt(id,request,entry,null,5,1,false,emptyList());fail("Over-budget receipt")}catch(_:IllegalArgumentException){}
        try{ObservedReadReceipt(id,request,null,null,0,0,false,listOf(ObservedReadCheck.READ_ACCESS_TIME_MAY_CHANGE));fail("Fabricated own read")}catch(_:IllegalArgumentException){}
        try{ObservedReadRequest(source(),Instant.EPOCH,-1);fail("Negative cap")}catch(_:IllegalArgumentException){}
        val huge=source().copy(expected=source().expected.copy(evidence=ObjectEvidence("x".repeat(16385),null)))
        try{request.copy(source=huge).owned();fail("Unbounded observation")}catch(_:IllegalArgumentException){}
    }
    @Test fun receiptChecksBoundIterationWithoutTrustingCallerSizeOrCopyingUnboundedList(){
        var consumed=0
        val caller=object:AbstractList<ObservedReadCheck>() {
            override val size:Int get()=error("Caller size is not an ownership bound")
            override fun get(index:Int):ObservedReadCheck=error("Do not copy through indexing")
            override fun iterator()=object:Iterator<ObservedReadCheck>{override fun hasNext()=true;override fun next()=ObservedReadCheck.entries[consumed++%ObservedReadCheck.entries.size]}
        }
        try{ObservedReadReceipt(id,ObservedReadRequest(source(),Instant.EPOCH,4),null,null,0,0,false,caller);fail("Unbounded checks accepted")}catch(_:IllegalArgumentException){}
        assertEquals(ObservedReadCheck.entries.size,consumed)
    }

    @Test fun emptyEofNeedsActualReadAndReceiptMustCorrelateToItsOwningLease(){
        val request=ObservedReadRequest(source(),Instant.EPOCH,1)
        try{ObservedReadReceipt(id,request,null,null,0,0,true,emptyList());fail("EOF without read")}catch(_:IllegalArgumentException){}
        val actual=ObservedReadReceipt(id,request,null,null,0,1,true,listOf(ObservedReadCheck.READ_ACCESS_TIME_MAY_CHANGE))
        assertTrue(actual.eofObserved);assertEquals(1,actual.readCalls)
        val other=ObservedReadId("00000000-0000-0000-0000-000000000002")
        try{ObservedReadSnapshot(other,request,ObservedReadState.FINISHED,readCalls=1,receipt=actual);fail("Another lease receipt adopted")}catch(_:IllegalArgumentException){}
        assertEquals(actual,ObservedReadReceipt(id,request,null,null,0,1,true,listOf(ObservedReadCheck.READ_ACCESS_TIME_MAY_CHANGE)))
    }

}
