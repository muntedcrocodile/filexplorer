package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class OperationRequestPersistenceCodecTest {
    private fun request():OperationRequest.Copy {
        val endpoint=RemoteEndpoint(EndpointId("original"),RemoteProtocol.HTTPS_WEBDAV,"host.invalid",443)
        val parent=Location.Remote(endpoint,AbsolutePath("/chosen"))
        val metadata=EntryMetadata(type=Metadata.Reported(EntryType.DIRECTORY),mode=Metadata.Synthetic(PosixMode(448),"chosen provenance"),
            created=Metadata.Reported(Instant.ofEpochSecond(123)),owner=Metadata.Reported(Principal(1001,"original principal")),
            changed=Metadata.Unknown(UnknownReason.UNSUPPORTED),inode=Metadata.Reported(java.math.BigInteger("12345678901234567890")))
        val original=ObservedPathDirectory(parent,PathObservation("chosen",ObjectEvidence("parent","revision",Metadata.Synthetic(17,"not count")),metadata))
        val source=SourceObject(Location.Local(AbsolutePath("/private/original-managed-object")),ObjectEvidence("object","revision",Metadata.Reported(123L),Metadata.Reported(Instant.EPOCH)))
        return OperationRequest.Copy(listOf(source),parent,TransferOptions(CopyVerification.SHA256_READ_BACK,false,false),observedPath=
            ObservedPathConsent(emptyList(),original,Instant.ofEpochSecond(1234),ObservedPathLimits(1,999,1000),ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION,
                ObservedParentPolicy.DAV_SINGLE_CHILD_CREATION_TIME_RISK),destinationRawName="original chosen 界.zip")
    }
    @Test fun originalObservedParentRiskNameMetadataAndPrivateSourceRemainExactPowerlessFacts(){
        val request=request();val bytes=OperationRequestPersistenceCodec.encode(request)
        val decoded=OperationRequestPersistenceCodec.decode(bytes)
        assertEquals(request,decoded)
        assertEquals(request,JournalCodec.decodeRequest(JournalCodec.encodeRequest(request)))
        bytes.fill(0);assertEquals(request,decoded)
    }
    @Test fun corruptTrailingFutureAndNoncanonicalRequestsNeverDecodeAsOriginal(){
        val bytes=OperationRequestPersistenceCodec.encode(request())
        for(mutated in listOf(bytes.copyOf().apply{this[lastIndex]=(this[lastIndex].toInt() xor 1).toByte()},bytes+byteArrayOf(0),bytes.copyOf(39))){
            try{OperationRequestPersistenceCodec.decode(mutated);fail()}catch(_:IllegalArgumentException){}
        }
        val future=bytes.copyOf();future[39]=13
        java.security.MessageDigest.getInstance("SHA-256").digest(future.copyOfRange(32,future.size)).copyInto(future)
        try{OperationRequestPersistenceCodec.decode(future);fail()}catch(_:IllegalArgumentException){}
    }
    @Test fun hostileSourceIteratorCannotEscapeBoundOrBecomeAdmission(){
        val request=request();var visits=0
        val hostile=object:AbstractList<SourceObject>(){
            override val size:Int get()=throw AssertionError("size is not a bounded iterator")
            override fun get(index:Int):SourceObject=throw AssertionError("no indexing")
            override fun isEmpty()=false
            override fun iterator():Iterator<SourceObject> = object:Iterator<SourceObject>{override fun hasNext()=true;override fun next()=request.sources.single().also{visits++}}
        }
        val ordinary=request.copy(destinationRawName=null,observedPath=null,sources=hostile)
        try{OperationRequestPersistenceCodec.encode(ordinary);fail()}catch(_:IllegalArgumentException){}
        assertEquals(10000,visits)
    }
}
