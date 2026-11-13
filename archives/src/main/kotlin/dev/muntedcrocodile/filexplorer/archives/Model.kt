package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import java.io.*
import java.nio.file.*
import java.nio.file.attribute.PosixFilePermissions

enum class ArchiveFormat { ZIP, SEVEN_Z, TAR, TAR_GZ, TAR_XZ }
enum class ArchiveConsent { EXPLICIT_STAGING, EXPLICIT_UNVERSIONED_STAGING }
enum class ArchiveCode { INVALID, UNSAFE, LIMIT, UNSUPPORTED, CORRUPT_OR_PASSWORD, CLOSED, SOURCE_FAILED, JOB_GUARANTEE_GAP, PRIVATE_IO, ATTENTION }
class ArchiveException(val code: ArchiveCode) : IOException("Archive service: ${code.name}")
internal fun reject(code:ArchiveCode):Nothing=throw ArchiveException(code)
data class ArchiveLimits(val compressedBytes:Long=256L*1024*1024,val memberBytes:Long=128L*1024*1024,
 val expandedBytes:Long=512L*1024*1024,val entries:Int=10000,val depth:Int=64,val ratio:Long=1000,
 val workBytes:Long=1024L*1024*1024,val milliseconds:Long=60000,val decoderMemoryKiB:Int=32768,val kdfByteRounds:Long=64L*1024*1024,val cacheBytes:Long=1024L*1024*1024) {
 init { require(compressedBytes in 1..(1024L*1024*1024) && memberBytes in 1..expandedBytes && expandedBytes <= 2L*1024*1024*1024 && entries in 1..10000 && depth in 1..128 && ratio in 1..10000 && milliseconds in 1..600000 && workBytes>0 && decoderMemoryKiB in 1024..65536 && kdfByteRounds in 1..(256L*1024*1024) && cacheBytes in 1..(4L*1024*1024*1024)) }
}
@ConsistentCopyVisibility
data class ArchiveMember internal constructor(val ordinal:Int,val location:Location.Archive,val directory:Boolean,val size:Long,val supported:Boolean,val metadata:EntryMetadata=EntryMetadata())
data class ArchiveAcquisition(val location:Location,val expected:ObjectEvidence?)
internal class Budget private constructor(private val shared:Shared,private val job:Job?) {
 constructor(limits:ArchiveLimits,job:Job?):this(Shared(limits),job)
 private class Shared(val limits:ArchiveLimits) {
  // Original acquisition ledger, shared by every immutable operation view and
  // explicit nested session. Independent of live cache quota/codec unpack calls.
  val expansionLock=Any()
  var expansionReserved=0L
  var expansionPoisoned=false
  val end=System.nanoTime()+limits.milliseconds*1000000
  fun deadline(){if(System.nanoTime()>end)reject(ArchiveCode.LIMIT)}
  val codec=org.apache.commons.compress.archivers.sevenz.SevenZReadBudget(
   org.apache.commons.compress.archivers.sevenz.SevenZReadBudget.Limits(limits.compressedBytes,limits.expandedBytes,
    limits.workBytes,limits.kdfByteRounds,limits.ratio,1048576,limits.entries,limits.decoderMemoryKiB,256,limits.milliseconds)
  ){deadline()}
 }
 val limits get()=shared.limits
 fun forOperation(job:Job?)=Budget(shared,job)
 fun codecOperation(ownedCheckpoint:()->Unit={})=shared.codec.forOperation {job?.ensureActive();shared.deadline();ownedCheckpoint()}
 val deadlineNanos:Long get()=shared.end
 fun check(n:Long=0) {
  job?.ensureActive()
  try {shared.codec.recordExternalWork(n)}catch(_:org.apache.commons.compress.archivers.sevenz.SevenZReadBudget.LimitException){reject(ArchiveCode.LIMIT)}
 }
 fun reserveRead(wanted:Int):Int {
  job?.ensureActive()
  try{return shared.codec.reserveRead(wanted)}catch(_:org.apache.commons.compress.archivers.sevenz.SevenZReadBudget.LimitException){reject(ArchiveCode.LIMIT)}
 }
 /** Conservative fixed upper bound for pinned Zip4j AES PBKDF2, not observed
  * executions/rounds. SAME original ledger as native 7z/nested operations. */
 fun reserveZipKdf(){
  job?.ensureActive()
  try{shared.codec.reserveExternalKdfUpperBound(1024L*1024)}catch(_:org.apache.commons.compress.archivers.sevenz.SevenZReadBudget.LimitException){reject(ArchiveCode.LIMIT)}
 }
 /** Reserve declared output BEFORE capture/CREATE. No refund after failure,
  * cancellation, CRC error or disposal; insufficient capacity causes no effect. */
 fun reserveExpansion(bytes:Long){
  require(bytes>=0);check()
  synchronized(shared.expansionLock){
   if(shared.expansionPoisoned||bytes>limits.expandedBytes-shared.expansionReserved)reject(ArchiveCode.LIMIT)
   shared.expansionReserved+=bytes
  }
 }
 /** An actual unaccountable output overrun invalidates future reservations in
  * parent/siblings/children too. Record even when the reporting Job is cancelled. */
 fun poisonExpansion(){synchronized(shared.expansionLock){
  shared.expansionPoisoned=true;shared.expansionReserved=limits.expandedBytes
 }}
 fun input(input:InputStream,bound:Long):CountedInput=CountedInput(input,bound,this)
}
internal class CountedInput(input:InputStream,private val bound:Long,private val budget:Budget):FilterInputStream(input) {
 var count=0L;private set
 override fun read():Int { val b=ByteArray(1);return if(read(b,0,1)<0)-1 else b[0].toInt() and 255 }
 override fun read(b:ByteArray,o:Int,l:Int):Int { budget.check();val n=super.`in`.read(b,o,budget.reserveRead(minOf(l,65536)));if(n>0){count+=n;budget.check(n.toLong());if(count>bound)reject(ArchiveCode.LIMIT)};return n }
 override fun skip(n:Long):Long { val b=ByteArray(minOf(65536L,n.coerceAtLeast(0)).toInt());var total=0L;while(total<n){val r=read(b,0,minOf(b.size.toLong(),n-total).toInt());if(r<0)break;total+=r};return total }

}
internal fun safeName(name:String,limits:ArchiveLimits):List<String> {
 if(name.isEmpty()||name.length>4096||name.startsWith('/')||name.any{it=='\\'||it==':'||it.isISOControl()})reject(ArchiveCode.UNSAFE)
 val parts=name.removeSuffix("/").split('/')
 if(parts.size>limits.depth||parts.any{it.isEmpty()||it=="."||it==".."||it.endsWith('.')||it.endsWith(' ')})reject(ArchiveCode.UNSAFE)
 try { Charsets.UTF_8.newEncoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).encode(java.nio.CharBuffer.wrap(name)) }catch(_:Exception){reject(ArchiveCode.UNSAFE)}
 return parts
}
internal fun privateDirectory(parent:Path,maximum:Long=1024L*1024*1024):Path {
 if(Files.isSymbolicLink(parent)||!Files.isDirectory(parent)||Files.getPosixFilePermissions(parent).any{it.name.startsWith("GROUP")||it.name.startsWith("OTHERS")})reject(ArchiveCode.UNSAFE)
 return CacheQuota.create(parent,maximum)
}
internal fun privateFile(directory:Path,name:String):Path=Files.createFile(directory.resolve(name),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
internal fun <T> Outcome<T>.value():T=when(this){is Outcome.Success->value;is Outcome.Failed->reject(ArchiveCode.SOURCE_FAILED)}

internal fun syncPrivate(path:Path) { java.nio.channels.FileChannel.open(path,StandardOpenOption.WRITE).use{it.force(true)};java.nio.channels.FileChannel.open(path.parent,StandardOpenOption.READ).use{it.force(true)} }

/** Process-owned aggregate cache budget; unknown crash-retained cache directories require
 * explicit reconciliation before a new owner starts, never automatic pathname deletion. */
internal object CacheQuota {
 private data class Owned(val root:Path,val maximum:Long,var bytes:Long=0)
 private val owned=mutableMapOf<Path,Owned>()
 @Synchronized fun create(parent:Path,maximum:Long):Path {
  val root=parent.toRealPath()
  Files.list(root).use { paths ->if(paths.anyMatch{it.fileName.toString().startsWith("archive-")&&it !in owned})reject(ArchiveCode.UNSUPPORTED) }
  if(owned.values.count{it.root==root}>=32)reject(ArchiveCode.LIMIT)
  val result=Files.createTempDirectory(root,"archive-",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
  owned[result]=Owned(root,maximum);return result
 }
 @Synchronized fun reserve(directory:Path,n:Long) {
  val entry=owned[directory]?:reject(ArchiveCode.CLOSED)
  val total=owned.values.filter{it.root==entry.root}.sumOf{it.bytes}
  if(n<0||n>entry.maximum-total)reject(ArchiveCode.LIMIT)
  entry.bytes+=n
 }
 @Synchronized fun releaseTree(directory:Path) { owned.remove(directory) }
 @Synchronized fun remove(directory:Path) {
  if(directory in owned) {
   try {
    if(Files.isSymbolicLink(directory))reject(ArchiveCode.UNSAFE)
    // Owned directories contain single regular outputs only. Never recursively
    // traverse a link or an unexpected descendant during cache cleanup.
    Files.newDirectoryStream(directory).use { entries ->for(entry in entries)Files.delete(entry) }
    Files.delete(directory);owned.remove(directory)
   }catch(e:ArchiveException){throw e}catch(_:Exception){reject(ArchiveCode.UNSUPPORTED)}
  }
 }
}
