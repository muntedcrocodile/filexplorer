package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import java.security.MessageDigest

/** Persistence facts only. No fake prepared/admission/receipt object is issued. */
class ArchiveAdmission3CodecTest {
 private fun record():ArchiveAdmission {
  val original=SourceObject(Location.Local(AbsolutePath("/original/家🙂.zip")),ObjectEvidence("actual-origin","actual-seal",Metadata.Reported(17),Metadata.Reported(Instant.EPOCH)))
  val managed=SourceObject(Location.Local(AbsolutePath("/private/managed/random")),original.expected.copy(objectToken="actual-managed",revisionToken="managed-seal"))
  val parent=Location.Remote(RemoteEndpoint(EndpointId("facts-only"),RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443),AbsolutePath("/chosen/"))
  val metadata=EntryMetadata(type=Metadata.Reported(EntryType.DIRECTORY),sizeBytes=Metadata.Reported(0),modified=Metadata.Reported(Instant.ofEpochSecond(1)),created=Metadata.Reported(Instant.ofEpochSecond(2)),mode=Metadata.Synthetic(PosixMode(0x8ff),"Reported namespace only"),owner=Metadata.Reported(Principal(1234,"家")))
  val observation=ObservedPathDirectory(parent,PathObservation("chosen",ObjectEvidence("parent-token","parent-revision",metadata.sizeBytes,metadata.modified),metadata))
  val request=OperationRequest.Copy(listOf(managed),parent,TransferOptions(CopyVerification.SHA256_READ_BACK,false,false),observedPath=ObservedPathConsent(emptyList(),observation,Instant.EPOCH,
   ObservedPathLimits(maxBytes=100,maxFiles=1),ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION,ObservedParentPolicy.DAV_SINGLE_CHILD_CREATION_TIME_RISK),destinationRawName="家🙂.zip")
  return ArchiveAdmission(UUID.randomUUID().toString(),request,AdmissionPhase.MANAGED_READY,managed=ArchiveManagedCopyFacts(original,"家🙂.zip",17,"a".repeat(64),ManagedInputRef("originalRef"),true,"a".repeat(64),17))
 }
 @Test fun completeRequestOriginalFactsAndChosenNameRoundTripWithoutMetadataDrop(){
  val actual=record();val bytes=ArchiveAdmissions.encode(listOf(actual))
  assertEquals(3,java.nio.ByteBuffer.wrap(bytes,32,4).int)
  assertEquals(listOf(actual),ArchiveAdmissions.decode(bytes))
  val decoded=ArchiveAdmissions.decode(bytes).single()
  assertEquals(actual.request.observedPath!!.parent,decoded.request.observedPath!!.parent)
  assertEquals(ObservedParentPolicy.DAV_SINGLE_CHILD_CREATION_TIME_RISK,decoded.request.observedPath!!.parentPolicy)
  assertEquals(actual.managed,decoded.managed);assertTrue(decoded.request.observedPath!!.sources.isEmpty())
 }
 @Test fun unknownVersionTrailingBytesAndOversizedRecordIteratorRefuse(){
  val encoded=ArchiveAdmissions.encode(listOf(record()))
  fun image(body:ByteArray)=MessageDigest.getInstance("SHA-256").digest(body)+body
  val body=encoded.copyOfRange(32,encoded.size)
  for(bytes in listOf(image(body+byteArrayOf(0)),image(body.copyOf().also{java.nio.ByteBuffer.wrap(it).putInt(4)}))){
   try{ArchiveAdmissions.decode(bytes);fail()}catch(_:IllegalArgumentException){}
  }
  val unexpected=object:AbstractList<ArchiveAdmission>(){
   override val size:Int get()=0
   override fun get(index:Int)=record()
   override fun iterator():Iterator<ArchiveAdmission> = generateSequence{record()}.take(33).iterator()
  }
  try{ArchiveAdmissions.encode(unexpected);fail()}catch(_:IllegalArgumentException){}
 }
 @Test fun actualNativeStoreKeepsEveryFullFactAcrossTypedPublicationAndReopen()=runBlocking<Unit>{
  val path=Files.createTempDirectory("native-archive3-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(path){}
  val modes=ArchiveAdmissionModes();var store=GateArchiveAdmissions.openOwned(member,GateArchiveAdmissionOpening(modes)){}
  try{
   val actual=record();store.commit(listOf(actual));assertEquals(listOf(actual),store.records)
   store.close();store=GateArchiveAdmissions.openOwned(member,GateArchiveAdmissionOpening(modes)){}
   assertEquals(listOf(actual),store.records);assertTrue(store.blocked)
   assertArrayEquals(ArchiveAdmissions.encode(store.records),Files.readAllBytes(path.resolve("admissions.bin")))
   store.commit(emptyList());store.close()
  }finally{store.close();check(gate.closeAndJoin() is Outcome.Success);path.toFile().deleteRecursively()}
 }
}
