package dev.muntedcrocodile.filexplorer.editor

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.file.*
import java.math.BigInteger
import java.security.MessageDigest
import java.time.Instant

class DraftSchemaMigrationTest {
 private fun fixture()=javaClass.getResourceAsStream("/drafts/genuine-schema1.bin")!!.use{it.readBytes()}
 private fun checked(payload:ByteArray)=MessageDigest.getInstance("SHA-256").digest(payload)+payload
 @Test fun genuineV1ReopenAndActualCommitUpgradePreserveHistoryAndUnfinishedAuthority()=runBlocking {
  val bytes=fixture();assertEquals("07e463d6f1e3681e524399e06d00c4794e8c36c41952e6ea6587009991df6558",sha(bytes).hex)
  val root=Files.createTempDirectory("draft-schema-upgrade-");val id=DraftId("11111111-1111-1111-1111-111111111111")
  try{val state=root.resolve("drafts");Files.createDirectory(state);val path=state.resolve("draft-${id.value}.bin");Files.write(path,bytes)
   val first=FileDraftStore(state);val record=first.load(id)!!;assertNull(record.observedOrigin);assertEquals(7L,record.revision);assertEquals("abc\r\n",record.text)
   assertTrue(record.historyLimited);assertEquals(listOf(EditDelta(2,"x","c")),record.undo);assertEquals(listOf(EditDelta(0,"a","A")),record.redo)
   assertEquals(SaveState.SUBMITTING,record.save!!.state);assertNull(record.save.jobId);assertEquals("original-id",record.save.source.expected.objectToken)
   assertArrayEquals(bytes,Files.readAllBytes(path)) // load alone does not upgrade, submit, replay or clean input
   first.commit(record);first.close();assertEquals(3,ByteBuffer.wrap(Files.readAllBytes(path),32,4).int)
   val second=FileDraftStore(state);try{assertEquals(record,second.load(id));assertEquals(listOf(id),second.ids())}finally{second.close()}
  }finally{root.toFile().deleteRecursively()}
 }
 @Test fun V2OwnsAllOriginalProvenanceInterpretationAndActualReceiptWithoutPromotion(){
  val at=Instant.parse("2026-11-11T00:00:00Z")
  val loc=Location.Remote(RemoteEndpoint(EndpointId("account-revision"),RemoteProtocol.SMB3,"approved.example",24445,"share"),AbsolutePath("/café"))
  val m=EntryMetadata(type=Metadata.Synthetic(EntryType.REGULAR_FILE,"SMB disk handle"),mode=Metadata.Synthetic(PosixMode(420),"display only"),linkCount=Metadata.Reported(1),
   owner=Metadata.Reported(Principal(1000,"owner")),group=Metadata.Unknown(UnknownReason.ACCESS_DENIED),sizeBytes=Metadata.Reported(3),modified=Metadata.Reported(at),accessed=Metadata.Reported(at),
   changed=Metadata.Unknown(UnknownReason.UNSUPPORTED),created=Metadata.Synthetic(at,"reported timestamp precision"),symlinkTarget=Metadata.Unknown(UnknownReason.NOT_REPORTED),
   resolvedLocalPath=Metadata.Unknown(UnknownReason.UNSUPPORTED),inode=Metadata.Reported(BigInteger.ONE.shiftLeft(256)),device=Metadata.Unknown(UnknownReason.UNRESOLVED),allocatedBlocks=Metadata.Reported(BlockCount(8,512)))
  val e=ObjectEvidence(null,null,m.sizeBytes,m.modified);val before=DirectoryEntry(loc,"café",m,e);val after=before.copy(metadata=m.copy(accessed=Metadata.Reported(at.plusSeconds(1))))
  val request=ObservedReadRequest(ObservedPathSource(loc,PathObservation.from(before),ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE),at.minusSeconds(17),4)
  val receipt=ObservedReadReceipt(ObservedReadId("44444444-4444-4444-4444-444444444444"),request,before,after,3,2,true,ObservedReadCheck.entries.toList())
  val origin=ObservedDraftOrigin(receipt);val bytes="abc".toByteArray();val record=DraftRecord(DraftId("11111111-1111-1111-1111-111111111111"),ObservedObject(loc,e),"abc",TextFormat("UTF-8",ByteOrderMark.NONE),0,sha(bytes),sha(bytes),emptyList(),emptyList(),observedOrigin=origin)
  val decoded=DraftCodec.decode(DraftCodec.encode(record));assertEquals(record,decoded);assertEquals(m,decoded.observedOrigin!!.read.request.source.expected.metadata)
  assertEquals(m.accessed,decoded.observedOrigin.read.request.source.expected.metadata.accessed);assertEquals(after.metadata.accessed,decoded.observedOrigin.afterOwnRead.expected.metadata.accessed)
  assertNull(decoded.observedOrigin.afterOwnRead.expected.evidence.objectToken)
  val encoded=DraftCodec.encode(record);val payload=encoded.copyOfRange(32,encoded.size)
  val stamp=ByteBuffer.allocate(12).putLong(request.acceptedAt.epochSecond).putInt(0).array()
  val offsets=(0..payload.size-stamp.size).filter{start->stamp.indices.all{payload[start+it]==stamp[it]}}
  assertEquals(1,offsets.size);ByteBuffer.wrap(payload).putInt(offsets.single()+8,1000000000)
  try{DraftCodec.decode(checked(payload));fail("Noncanonical observed timestamp accepted")}catch(_:IllegalArgumentException){}
 }
 @Test fun V2UnknownSchemaCorruptionStrictBooleanAndTrailingDataFailClosed(){
  val record=DraftCodec.decode(fixture());val bytes=DraftCodec.encode(record);val payload=bytes.copyOfRange(32,bytes.size)
  val badVersion=payload.copyOf().also{ByteBuffer.wrap(it).putInt(99)}
  val badBoolean=payload.copyOf().also{it[it.lastIndex]=2}
  val corrupt=bytes.copyOf().also{it[it.lastIndex]=(it.last().toInt() xor 1).toByte()}
  for(candidate in listOf(checked(badVersion),checked(badBoolean),checked(payload+byteArrayOf(0)),corrupt)){
   try{DraftCodec.decode(candidate);fail("Corrupt draft accepted")}catch(_:IllegalArgumentException){}
  }
 }

 @Test fun acknowledgedWriteCanAdvanceReportedRevisionButCannotEraseOriginalRevisionExpectation(){
  val location=Location.Local(AbsolutePath("/private-test/source"))
  val metadata=EntryMetadata(type=Metadata.Reported(EntryType.REGULAR_FILE),sizeBytes=Metadata.Reported(3))
  val evidence=ObjectEvidence("original-object","original-revision",metadata.sizeBytes)
  val before=DirectoryEntry(location,"source",metadata,evidence)
  val request=ObservedReadRequest(ObservedPathSource(location,PathObservation.from(before)),Instant.EPOCH,4)
  val receipt=ObservedReadReceipt(ObservedReadId("44444444-4444-4444-4444-444444444444"),request,before,before,3,2,true,ObservedReadCheck.entries.toList())
  val origin=ObservedDraftOrigin(receipt)
  val next=origin.currentSource.copy(expected=origin.currentSource.expected.copy(evidence=evidence.copy(revisionToken="actual-own-write-revision")))
  assertEquals("actual-own-write-revision",origin.copy(operative=next).currentSource.expected.evidence.revisionToken)
  val lost=next.copy(expected=next.expected.copy(evidence=next.expected.evidence.copy(revisionToken=null)))
  try{origin.copy(operative=lost);fail("Acknowledged write erased the original revision expectation")}catch(_:IllegalArgumentException){}
 }
 @Test fun genuineSchema2ReadAndPreparedSaveKeepAllOriginalFactsWithoutManagedAuthority(){
  val bytes=javaClass.getResourceAsStream("/drafts/genuine-schema2.bin")!!.use{it.readBytes()}
  assertEquals(2,java.nio.ByteBuffer.wrap(bytes,32,4).int)
  val record=DraftCodec.decode(bytes)
  assertNotNull(record.observedOrigin);assertEquals(SaveState.PREPARED,record.save!!.state)
  assertNotNull(record.save.observedAuthorization);assertTrue(record.undo.isNotEmpty())
  assertNull(record.save.input.managedRef)
  val current=DraftCodec.encode(record)
  assertEquals(3,java.nio.ByteBuffer.wrap(current,32,4).int)
  assertEquals(record,DraftCodec.decode(current))
  val withLookup=record.copy(save=record.save.copy(input=record.save.input.copy(managedRef=ManagedInputRef("lookup-only"))))
  val restored=DraftCodec.decode(DraftCodec.encode(withLookup))
  assertEquals(ManagedInputRef("lookup-only"),restored.save!!.input.managedRef)
  assertEquals(record.observedOrigin,restored.observedOrigin)
 }

}
