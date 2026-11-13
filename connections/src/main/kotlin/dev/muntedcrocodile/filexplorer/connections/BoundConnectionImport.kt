package dev.muntedcrocodile.filexplorer.connections

import dev.muntedcrocodile.filexplorer.core.*
import java.io.ByteArrayOutputStream
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.CancellationException

enum class ImportEvidenceChoice { STRONG_SOURCE, OBSERVED_IMPORT }
enum class ConnectionImportKind(val maximumPayloadBytes:Int) { PRIVATE_KEY(1048576), PRIVATE_CA(65536) }
/** Counts observed source content, not transport/RPC bytes. The optional extra byte permits
 * a size/EOF probe; exhausting an exact cap never proves EOF. No automatic larger retry. */
data class ConnectionImportConsent(val maxObservedBytes:Long) { init { require(maxObservedBytes in 0..1048577) } }
data class ConnectionImportReport(val kind:ConnectionImportKind,val source:SourceObject?,val evidence:ImportEvidenceChoice?,val observedBytes:Long,val publicCaFingerprints:List<String> = emptyList()) {
 override fun toString()="ConnectionImportReport(kind=$kind, evidence=$evidence, observedBytes=$observedBytes)"
}
/** Owned bounded mutable bytes. No data in toString/report; copyBytes transfers a fresh caller
 * copy. Close wipes this owner, never caller arrays. Not an immutable-source/secure-heap proof. */
class ImportedConnectionBytes internal constructor(private val bytes:ByteArray,val report:ConnectionImportReport):AutoCloseable {
 val size:Int=bytes.size
 @Volatile var isClosed=false;private set
 @Synchronized fun copyBytes():ByteArray { if(isClosed)fail(ConnectionCode.CLOSED);return bytes.copyOf() }
 @Synchronized override fun close(){if(!isClosed){isClosed=true;bytes.fill(0)}}
 override fun toString()="ImportedConnectionBytes([redacted], closed=$isClosed)"
}
object PrivateCaImport {
 enum class Intent { EXPLICIT_USER_IMPORT }
 suspend fun read(workspace:FileWorkspace,source:SourceObject,intent:Intent,consent:ConnectionImportConsent,
  evidence:ImportEvidenceChoice=ImportEvidenceChoice.STRONG_SOURCE):ConnectionResult<ImportedConnectionBytes> {
  require(intent==Intent.EXPLICIT_USER_IMPORT)
  return BoundConnectionImport.read(workspace,source,consent,evidence,ConnectionImportKind.PRIVATE_CA)
 }
 fun supplied(bytes:ByteArray,intent:Intent):ConnectionResult<ImportedConnectionBytes> {
  require(intent==Intent.EXPLICIT_USER_IMPORT);return BoundConnectionImport.supplied(bytes,ConnectionImportKind.PRIVATE_CA)
 }
}
/** Caller owns worker dispatch, like Connections itself. No added dispatcher/return boundary,
 * background worker or raw filesystem/content-resolver path. All acquired bytes are wiped on
 * exceptions/cancellation before return. App custody must register a returned owner immediately
 * BEFORE its next suspension/outer scalar delivery. */
internal object BoundConnectionImport {
 private class WipeStream:ByteArrayOutputStream(16384){fun wipe(){buf.fill(0);reset()}}
 private fun failure(code:ConnectionCode)=ConnectionResult.Failed(code)
 private fun check(actual:DirectoryEntry,source:SourceObject){
  if(actual.location!=source.location)fail(ConnectionCode.CHANGED)
  fun token(expected:String?,value:String?){if(expected!=null&&value==null)fail(ConnectionCode.UNSUPPORTED);if(expected!=null&&expected!=value)fail(ConnectionCode.CHANGED)}
  fun fact(expected:Metadata<*>,value:Metadata<*>){if(expected !is Metadata.Unknown&&value is Metadata.Unknown)fail(ConnectionCode.UNSUPPORTED);if(expected !is Metadata.Unknown&&expected!=value)fail(ConnectionCode.CHANGED)}
  token(source.expected.objectToken,actual.evidence.objectToken);token(source.expected.revisionToken,actual.evidence.revisionToken)
  fact(source.expected.sizeBytes,actual.evidence.sizeBytes);fact(source.expected.modified,actual.evidence.modified)
  if(actual.metadata.type.valueOrNull()!=EntryType.REGULAR_FILE)fail(ConnectionCode.UNSUPPORTED)
 }
 private fun <T> value(result:Outcome<T>):T=when(result){is Outcome.Success->result.value;is Outcome.Failed->fail(when(result.failure.code){FailureCode.CHANGED->ConnectionCode.CHANGED;FailureCode.UNSUPPORTED->ConnectionCode.UNSUPPORTED;else->ConnectionCode.IO})}
 /** Regex reads the owned buffer directly; a rejected mixed bundle does not create
  * another immutable String containing its private material in this format gate. */
 private class Envelope(private val bytes:ByteArray,private val start:Int=0,override val length:Int=bytes.size):CharSequence{
  override fun get(index:Int):Char{require(index in 0 until length);return (bytes[start+index].toInt() and 255).toChar()}
  override fun subSequence(startIndex:Int,endIndex:Int):CharSequence{require(startIndex in 0..endIndex&&endIndex<=length);return Envelope(bytes,start+startIndex,endIndex-startIndex)}
  override fun toString()="[redacted import envelope]"
 }
 private fun validate(bytes:ByteArray,kind:ConnectionImportKind):List<String>{
  if(bytes.isEmpty()||bytes.size>kind.maximumPayloadBytes)fail(ConnectionCode.LIMIT)
  if(kind==ConnectionImportKind.PRIVATE_CA){
   val certificates=try{CertificateFactory.getInstance("X.509").generateCertificates(bytes.inputStream())}catch(_:Exception){fail(ConnectionCode.INVALID)}
   if(certificates.size !in 1..16||certificates.any{it !is X509Certificate||it.basicConstraints<0})fail(ConnectionCode.INVALID)
   // Accept certificate-only PEM or exact concatenated X.509 DER, not a mixed key/cert
   // bundle or unrelated trailing bytes in the PUBLIC profile journal. JCA still parses
   // every certificate; this is an envelope allowlist, not ASN.1/crypto implementation.
   val der=java.io.ByteArrayOutputStream().apply{certificates.forEach{write(it.encoded)}}.toByteArray()
   val certificatePem=try{Regex("\\A[\\t \\r\\n]*(?:-----BEGIN CERTIFICATE-----[A-Za-z0-9+/=\\t \\r\\n]+-----END CERTIFICATE-----[\\t \\r\\n]*)+\\z").matches(Envelope(bytes))}catch(_:Exception){false}
   if(!bytes.contentEquals(der)&&!certificatePem)fail(ConnectionCode.INVALID)
   return java.util.Collections.unmodifiableList(certificates.map{certificate->"SHA256 DER(base64):"+java.util.Base64.getEncoder().withoutPadding().encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(certificate.encoded))})
  }
  return emptyList()
 }
 fun supplied(input:ByteArray,kind:ConnectionImportKind):ConnectionResult<ImportedConnectionBytes> {
  if(input.isEmpty()||input.size>kind.maximumPayloadBytes)return failure(ConnectionCode.LIMIT)
  val owned=input.copyOf()
  return try{val fingerprints=validate(owned,kind);ConnectionResult.Success(ImportedConnectionBytes(owned,ConnectionImportReport(kind,null,null,owned.size.toLong(),fingerprints)))}
  catch(e:Exception){owned.fill(0);if(e is ConnectionException)failure(e.code)else failure(ConnectionCode.INVALID)}
 }
 suspend fun read(workspace:FileWorkspace,input:SourceObject,consent:ConnectionImportConsent,choice:ImportEvidenceChoice,kind:ConnectionImportKind):ConnectionResult<ImportedConnectionBytes> {
  val source=input.copy(expected=input.expected.copy());val cap=consent.maxObservedBytes
  if(source.location is Location.Archive)return failure(ConnectionCode.UNSUPPORTED)
  if(cap>kind.maximumPayloadBytes.toLong()+1)return failure(ConnectionCode.INVALID)
  if(choice==ImportEvidenceChoice.STRONG_SOURCE&&(source.expected.objectToken.isNullOrBlank()||source.expected.revisionToken.isNullOrBlank()))return failure(ConnectionCode.UNSUPPORTED)
  if(cap==0L)return failure(ConnectionCode.LIMIT)
  val out=WipeStream();val buffer=ByteArray(16384);var owned:ByteArray?=null
  try{
   check(value(workspace.inspect(source.location)),source)
   val reader=value(workspace.openRead(source.location,source.expected));var primary:Throwable?=null
   var total=0L
   try{
    while(true){
     val remaining=cap-total;if(remaining<=0)fail(ConnectionCode.LIMIT)
     val allowed=minOf(buffer.size.toLong(),remaining).toInt();val n=reader.read(buffer,0,allowed)
     if(n == -1)break
     if(n !in 1..allowed)fail(ConnectionCode.IO)
     total=Math.addExact(total,n.toLong())
     if(total>kind.maximumPayloadBytes)fail(ConnectionCode.LIMIT)
     out.write(buffer,0,n)
    }
   }catch(t:Throwable){primary=t;throw t}
   finally{try{kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable){kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO){reader.closeContent()}}}catch(_:Exception){val safe=ConnectionException(ConnectionCode.IO);if(primary!=null)primary.addSuppressed(safe)else throw safe}}
   check(value(workspace.inspect(source.location)),source)
   owned=out.toByteArray();val fingerprints=validate(owned,kind)
   val result=ImportedConnectionBytes(owned,ConnectionImportReport(kind,source,choice,total,fingerprints));owned=null
   return ConnectionResult.Success(result)
  }catch(e:CancellationException){throw e}
  catch(e:ConnectionException){return failure(e.code)}
  catch(_:Exception){return failure(ConnectionCode.IO)}
  finally{owned?.fill(0);buffer.fill(0);out.wipe()}
 }
}
