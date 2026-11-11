package dev.muntedcrocodile.filexplorer.connections

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.coroutines.*
import java.time.Instant
import java.util.concurrent.CancellationException

/** Contract-seam tests for evidence, byte accounting and ownership. Actual disk/runtime
 * composition is tested in app, not inferred from this supplied in-memory ContentReader. */
class BoundConnectionImportTest {
 private class Port(val data:ByteArray,weak:Boolean=false):FileWorkspace by BackendFileWorkspace(BackendRegistry(emptyList())) {
  val location=Location.Local(AbsolutePath("/explicit-source"))
  val expected=ObjectEvidence(if(weak)null else "issuer-object",if(weak)null else "issuer-revision",Metadata.Reported(data.size.toLong()),Metadata.Reported(Instant.EPOCH))
  val source=SourceObject(location,expected)
  var actual=DirectoryEntry(location,"explicit-source",EntryMetadata(type=Metadata.Reported(EntryType.REGULAR_FILE)),expected)
  var inspections=0;var opens=0;var closes=0;var reads=0;var openedExpected:ObjectEvidence?=null;var buffer:ByteArray?=null
  val requests=mutableListOf<Int>();var invalid:Int?=null;var onRead:(()->Unit)?=null;var onEof:(()->Unit)?=null;var closeError=false;var refusal=false
  override suspend fun inspect(location:Location):Outcome<DirectoryEntry>{inspections++;return Outcome.Success(actual)}
  override suspend fun openRead(location:Location,expected:ObjectEvidence?,offsetBytes:Long):Outcome<ContentReader>{
   opens++;openedExpected=expected;if(refusal)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"Original expected cannot be validated"))
   return Outcome.Success(object:ContentReader{var position=0
    override suspend fun read(buffer:ByteArray,offset:Int,length:Int):Int{this@Port.buffer=buffer;reads++;requests+=length;invalid?.let{data.copyInto(buffer,offset,0,minOf(length,data.size));onRead?.invoke();return it};if(position==data.size){onEof?.invoke();return -1};val n=minOf(length,data.size-position);data.copyInto(buffer,offset,position,position+n);onRead?.invoke();position+=n;return n}
    override fun close(){closes++;if(closeError)throw java.io.IOException("Sensitive test-only close detail")}
   })
  }
 }
 private fun <T> run(block:suspend()->T):T {var value:Result<T>?=null;block.startCoroutine(object:Continuation<T>{override val context=EmptyCoroutineContext;override fun resumeWith(result:Result<T>){value=result}});return checkNotNull(value).getOrThrow()}
 private fun <T> ConnectionResult<T>.ok():T=when(this){is ConnectionResult.Success->value;is ConnectionResult.Failed->error("Unexpected $code")}
 private fun ConnectionResult<*>.failed(code:ConnectionCode){assertTrue(this is ConnectionResult.Failed);assertEquals(code,(this as ConnectionResult.Failed).code)}
 private fun key(p:Port,cap:Long=1048577,choice:ImportEvidenceChoice=ImportEvidenceChoice.STRONG_SOURCE)=run{PrivateKeyImport.read(p,p.source,PrivateKeyImport.Intent.EXPLICIT_USER_IMPORT,ConnectionImportConsent(cap),choice)}
 @Test fun exactBudgetDoesNotPretendEofAndOneByteProbeIsExplicit(){
  val exact=Port("abc".toByteArray());key(exact,3).failed(ConnectionCode.LIMIT);assertEquals(listOf(3),exact.requests);assertEquals(1,exact.closes);assertTrue(exact.buffer!!.all{it==0.toByte()})
  val probe=Port("abc".toByteArray());val imported=key(probe,4).ok();assertEquals(3L,imported.report.observedBytes);assertEquals(listOf(4,1),probe.requests);assertEquals(probe.expected,probe.openedExpected);assertEquals(2,probe.inspections)
  val copy=imported.copyBytes();copy.fill(0);assertArrayEquals("abc".toByteArray(),imported.copyBytes());imported.close();assertTrue(imported.isClosed)
  try{imported.copyBytes();fail("Closed secret copied")}catch(e:ConnectionException){assertEquals(ConnectionCode.CLOSED,e.code)}
 }
 @Test fun weakDefaultRefusesBeforeIoAndExplicitObservedImportRetainsEveryExpectedFact(){
  val port=Port("opaque key".toByteArray(),true);key(port).failed(ConnectionCode.UNSUPPORTED);assertEquals(0,port.inspections);assertEquals(0,port.opens)
  key(port,64,ImportEvidenceChoice.OBSERVED_IMPORT).ok().use{assertEquals(ImportEvidenceChoice.OBSERVED_IMPORT,it.report.evidence);assertEquals(port.source,it.report.source)}
  assertEquals(port.expected,port.openedExpected);assertNotNull(port.openedExpected);assertEquals(1,port.opens)
  val refused=Port("opaque key".toByteArray(),true).apply{refusal=true};key(refused,64,ImportEvidenceChoice.OBSERVED_IMPORT).failed(ConnectionCode.UNSUPPORTED);assertEquals(1,refused.opens);assertEquals(0,refused.reads);assertNotNull(refused.openedExpected)
 }
 @Test fun changedBeforeAndAfterReadNeverReturnsImportedBytesOrRefreshesAuthority(){
  val before=Port("secret key bytes".toByteArray());before.actual=before.actual.copy(evidence=before.expected.copy(revisionToken="other"));key(before).failed(ConnectionCode.CHANGED);assertEquals(0,before.opens)
  val after=Port("secret key bytes".toByteArray());after.onEof={after.actual=after.actual.copy(evidence=after.expected.copy(revisionToken="other"))};key(after).failed(ConnectionCode.CHANGED);assertEquals(after.expected,after.openedExpected);assertEquals(1,after.closes);assertTrue(after.buffer!!.all{it==0.toByte()})
 }
 @Test fun invalidCountsStopCloseAndWipeBeforeCountersOrPostInspect(){
  for(n in listOf(-2,0,17)){val port=Port("secret".toByteArray()).apply{invalid=n};key(port,16).failed(ConnectionCode.IO);assertEquals(1,port.reads);assertEquals(1,port.closes);assertEquals(1,port.inspections);assertTrue(port.buffer!!.all{it==0.toByte()})}
 }
 @Test fun cancellationKeepsOriginalPrimaryAndCloseErrorsAreSanitized(){
  val cancellation=CancellationException("Explicit caller cancellation");val port=Port("secret".toByteArray()).apply{onRead={throw cancellation};closeError=true}
  try{key(port);fail("Cancellation swallowed")}catch(e:CancellationException){assertSame(cancellation,e);assertTrue(e.suppressed.single() is ConnectionException);assertFalse(e.suppressed.single().message!!.contains("Sensitive"))}
  assertEquals(1,port.closes);assertTrue(port.buffer!!.all{it==0.toByte()})
 }
 @Test fun payloadAndPublicCaCapsAreIndependentAndSuppliedArraysRemainCallerOwned(){
  val large=Port(ByteArray(1048577){1});key(large).failed(ConnectionCode.LIMIT);assertEquals(1,large.closes);assertTrue(large.buffer!!.all{it==0.toByte()})
  val input="supplied key".toByteArray();PrivateKeyImport.supplied(input,PrivateKeyImport.Intent.EXPLICIT_USER_IMPORT).ok().close();assertArrayEquals("supplied key".toByteArray(),input)
  PrivateKeyImport.supplied(ByteArray(1048577),PrivateKeyImport.Intent.EXPLICIT_USER_IMPORT).failed(ConnectionCode.LIMIT)
  val ca=Port(ByteArray(1));run{PrivateCaImport.read(ca,ca.source,PrivateCaImport.Intent.EXPLICIT_USER_IMPORT,ConnectionImportConsent(65538))}.failed(ConnectionCode.INVALID);assertEquals(0,ca.inspections)
 }
 @Test fun actualPublicCaParsesWithoutProviderChangesAndMalformedCaIsNotTrusted(){
  val providers=java.security.Security.getProviders().map{it.name};val ca=javaClass.getResourceAsStream("/public-test-ca.pem")!!.use{it.readBytes()};val port=Port(ca)
  run{PrivateCaImport.read(port,port.source,PrivateCaImport.Intent.EXPLICIT_USER_IMPORT,ConnectionImportConsent(65537))}.ok().use{assertArrayEquals(ca,it.copyBytes());assertEquals(ConnectionImportKind.PRIVATE_CA,it.report.kind);assertEquals(listOf("SHA256 DER(base64):dxY320ppRS9iFZW8uyObxNsFX8jlWe47n35FIYJdIdw"),it.report.publicCaFingerprints)}
  PrivateCaImport.supplied("not a CA".toByteArray(),PrivateCaImport.Intent.EXPLICIT_USER_IMPORT).failed(ConnectionCode.INVALID);assertEquals(providers,java.security.Security.getProviders().map{it.name})
 }
 @Test fun mixedOrTrailingCaInputNeverBecomesPublicProfileMetadata(){
  val ca=javaClass.getResourceAsStream("/public-test-ca.pem")!!.use{it.readBytes()}
  for(extra in listOf("\n-----BEGIN PRIVATE KEY-----\nY2FsbGVyLXNlY3JldA==\n-----END PRIVATE KEY-----\n","\ncaller-private-trailing-data")){
   val input=ca+extra.toByteArray();PrivateCaImport.supplied(input,PrivateCaImport.Intent.EXPLICIT_USER_IMPORT).failed(ConnectionCode.INVALID)
   assertTrue(String(input).endsWith(extra)) // Caller bytes never wiped or silently canonicalized.
  }
 }
 @Test fun archiveAndZeroBudgetRefuseBeforeAnyContentOrMetadataAcquisition(){
  val port=Port("secret".toByteArray());key(port,0).failed(ConnectionCode.LIMIT);assertEquals(0,port.inspections)
  val archive=port.source.copy(location=Location.Archive(port.location,"member.pem"))
  run{PrivateKeyImport.read(port,archive,PrivateKeyImport.Intent.EXPLICIT_USER_IMPORT,ConnectionImportConsent(64),ImportEvidenceChoice.OBSERVED_IMPORT)}.failed(ConnectionCode.UNSUPPORTED);assertEquals(0,port.opens);assertEquals(0,port.inspections)
 }
}
