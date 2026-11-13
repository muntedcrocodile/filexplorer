package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.lingala.zip4j.ZipFile
import org.apache.commons.compress.archivers.zip.ZipFile as CommonsZip
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.*
import java.util.zip.GZIPInputStream
import org.tukaani.xz.XZInputStream

/** Caller owns the dedicated app-private cache parent. No raw user-path access. */
class ArchiveService private constructor(private val workspace:FileWorkspace,private val cacheParent:Path?,private val limits:ArchiveLimits,private val trees:PrivateTreeFactory,marker:Unit,
 private val contents:ArchivePrivateContents?=null) {
 private val nativeLock=Any();private val nativeSessions=java.util.IdentityHashMap<NativeArchiveSession,Unit>()
 private var nativeStopped=false
 constructor(workspace:FileWorkspace,cacheParent:Path,limits:ArchiveLimits=ArchiveLimits()):this(workspace,cacheParent,limits,AndroidPrivateTrees,Unit)
 internal constructor(workspace:FileWorkspace,cacheParent:Path,limits:ArchiveLimits,trees:PrivateTreeFactory):this(workspace,cacheParent,limits,trees,Unit)
 constructor(workspace:FileWorkspace,contents:ArchivePrivateContents,limits:ArchiveLimits=ArchiveLimits()):this(workspace,null,limits,AndroidPrivateTrees,Unit,contents)
 private fun legacyCache():Path=cacheParent?:reject(ArchiveCode.UNSUPPORTED)
 fun retainedCleanupFailures():List<RetainedArchiveCleanup> = ExtractionOwners.failures(legacyCache())
 suspend fun retryCleanup(id:ArchiveCleanupId)=withContext(NonCancellable+Dispatchers.IO){ExtractionOwners.retry(legacyCache(),id)}
 /** Explicit source interpretation/cost cap required; old null-evidence open never infers it. */
 suspend fun openObserved(request:ObservedReadRequest,format:ArchiveFormat,consent:ArchiveConsent,password:CharArray?=null,
  retain:(ArchiveSession)->Unit):ArchiveSession = NativeArchiveSession.openObserved(workspace,contents?:reject(ArchiveCode.UNSUPPORTED),limits,request,format,consent,password){captureNative(it,retain)}
 suspend fun openStrict(request:StrictReadRequest,format:ArchiveFormat,consent:ArchiveConsent,password:CharArray?=null,
  retain:(ArchiveSession)->Unit):ArchiveSession = NativeArchiveSession.openStrict(workspace,contents?:reject(ArchiveCode.UNSUPPORTED),limits,request,format,consent,password){captureNative(it,retain)}
 private fun captureNative(value:ArchiveSession,retain:(ArchiveSession)->Unit){
  val actual=value as NativeArchiveSession
  synchronized(nativeLock){
   if(nativeStopped)reject(ArchiveCode.CLOSED)
   nativeSessions.keys.removeAll{it.positivelyClosed()}
   if(nativeSessions.size>=4)reject(ArchiveCode.LIMIT)
   nativeSessions[actual]=Unit // Original manager retains BEFORE foreign callback or effects.
  }
  retain(actual)
 }
 fun inspectNativeSessions(limit:Int=100):Outcome<ArchiveNativeCustodySnapshot>{
  if(contents==null)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"This archive service has no native owner pool"))
  if(limit !in 1..1000)return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Invalid archive inspection limit"))
  val actuals=synchronized(nativeLock){nativeSessions.keys.toList()}
  return Outcome.Success(ArchiveNativeCustodySnapshot(actuals.take(limit).map{it.fact()},actuals.size>limit))
 }
 suspend fun closeNativeSessionsAndJoin():Outcome<Unit>{
  if(contents==null)return Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"This archive service has no native owner pool"))
  if(currentCoroutineContext().fold(false){found,e->found||e is NegativeRetirementContext})
   return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Owned operation cannot retire archive sessions"))
  val actuals=synchronized(nativeLock){nativeStopped=true;nativeSessions.keys.toList()}
  actuals.forEach{it.abort()};var failed:Failure?=null
  for(actual in actuals){
   val result=try{actual.closeAndJoin()}catch(_:Throwable){Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual archive session remains held"))}
   when(result){is Outcome.Success->synchronized(nativeLock){nativeSessions.remove(actual)};is Outcome.Failed->if(failed==null)failed=result.failure}
  }
  return failed?.let{Outcome.Failed(it)}?:Outcome.Success(Unit)
 }
 suspend fun open(container:Location,expected:ObjectEvidence?,format:ArchiveFormat,consent:ArchiveConsent,password:CharArray?=null):ArchiveSession {
  if(contents!=null){
   if(expected==null)reject(ArchiveCode.UNSUPPORTED)
   return openStrict(StrictReadRequest(SourceObject(container,expected),limits.compressedBytes+1),format,consent,password){}
  }
  val pass=ownedPassword(password)
  try { return ownedArchiveIo {
  if(expected==null&&consent!=ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING)reject(ArchiveCode.SOURCE_FAILED)
  val budget=Budget(limits,currentCoroutineContext()[Job]);val directory=privateDirectory(legacyCache(),limits.cacheBytes)
  try {
   val file=privateFile(directory,"container")
   workspace.openRead(container,expected,0).value().useContent({ actual -> withContext(NonCancellable) { withContext(Dispatchers.IO) { actual.closeContent() } } }) { reader ->
    Files.newOutputStream(file).use { out ->
     val b=ByteArray(65536);var count=0L
     while(true){budget.check();val n=reader.read(b,0,budget.reserveRead(b.size));if(n<0)break;if(n==0)reject(ArchiveCode.SOURCE_FAILED);count+=n;if(count>limits.compressedBytes)reject(ArchiveCode.LIMIT);budget.check(n.toLong());CacheQuota.reserve(directory,n.toLong());out.write(b,0,n)}
    }
   }
   if(expected!=null&&workspace.inspect(container).value().evidence!=expected)reject(ArchiveCode.SOURCE_FAILED)
   budget.check()
   val session=LegacyArchiveSession(workspace,directory,file,container,expected,format,pass,budget.forOperation(null),trees)
   try{session.index(budget);session}catch(e:Throwable){cleanupAfterFailure(e){session.close()};throw e}
  }catch(e:Throwable){cleanupAfterFailure(e){CacheQuota.remove(directory)};archiveFailure(e)}
  } } catch(e:Throwable){pass?.fill('\u0000');throw e}
 }
}

internal class LegacyArchiveSession internal constructor(private val workspace:FileWorkspace,private val directory:Path,private val file:Path,
 container:Location,expected:ObjectEvidence?,override val format:ArchiveFormat,private val password:CharArray?,private val budget:Budget,private val trees:PrivateTreeFactory=AndroidPrivateTrees):ArchiveSession() {
 private var acquisitions=listOf(ArchiveAcquisition(container,expected))
 override val acquisitionChain:List<ArchiveAcquisition> get()=acquisitions.toList()
 private var displayContainer=container
 override val container:Location get()=displayContainer
 private val mutex=Mutex();@Volatile private var closed=false;@Volatile private var closing=false
 private val contentOwners=ArchiveContentOwners();private val cleanupLock=Any();private var cleanupFailed=false
 override fun reserveContentOwner()=contentOwners.reserve()
 override fun inspectContentOwners(limit:Int)=contentOwners.inspect(limit)
 private var indexed=listOf<ArchiveMember>();private var expanded=0L;private var expandedPoisoned=false
 private val indexKeys=java.util.TreeMap<String,Boolean>();private var declaredTotal=0L
 private val compressed=Files.size(file)
 private fun check(operation:Budget=budget){if(closed||closing)reject(ArchiveCode.CLOSED);operation.check()}
 private fun add(rows:MutableList<ArchiveMember>,name:String,dir:Boolean,size:Long,supported:Boolean,mode:Metadata<PosixMode> = unknown(),modified:Metadata<java.time.Instant> = unknown()) {
  check();safeName(name,budget.limits)
  if((!dir&&name.endsWith('/'))||(dir&&size!=0L))reject(ArchiveCode.UNSAFE)
  if(rows.size>=budget.limits.entries||size<0||size>budget.limits.memberBytes)reject(ArchiveCode.LIMIT)
  val parts=safeName(name,budget.limits)
  // Reject duplicate files/dirs, prefix type conflicts and case-fold destination aliases.
  val key=java.text.Normalizer.normalize(parts.joinToString("/"),java.text.Normalizer.Form.NFC).lowercase(java.util.Locale.ROOT)
  budget.check(name.length.toLong()*parts.size)
  if(indexKeys.containsKey(key)||(!dir&&indexKeys.ceilingKey("$key/")?.startsWith("$key/")==true))reject(ArchiveCode.UNSAFE)
  var slash=key.indexOf('/')
  while(slash>=0){if(indexKeys[key.substring(0,slash)]==false)reject(ArchiveCode.UNSAFE);slash=key.indexOf('/',slash+1)}
  if(size>budget.limits.expandedBytes-declaredTotal||declaredTotal+size>maxOf(1L,compressed)*budget.limits.ratio)reject(ArchiveCode.LIMIT)
  indexKeys[key]=dir;declaredTotal+=size
  rows.add(ArchiveMember(rows.size,Location.Archive(container,name),dir,size,supported,EntryMetadata(mode=mode,modified=modified)))
 }
 private fun zipPreflight() {
  FileChannel.open(file).use {ZipGuard.header(it,budget.limits){budget.check()}}
 }
 private fun zip():ZipFile {zipPreflight();return ZipFile(file.toFile(),password).also{if(it.isSplitArchive)reject(ArchiveCode.UNSUPPORTED)}}
 private fun seven(operation:Budget):SevenZFile {
  val channel=FileChannel.open(file,StandardOpenOption.READ)
  try {
   SevenZGuard.header(channel,allowEncoded=true) // strict source fork budgets constructor/header decoding
   val wrapped=object:java.nio.channels.SeekableByteChannel {
    override fun read(dst:ByteBuffer):Int{check(operation);val n=channel.read(dst);if(n>0)operation.check(n.toLong());return n}
    override fun write(src:ByteBuffer):Int=throw UnsupportedOperationException()
    override fun position()=channel.position()
    override fun position(newPosition:Long):java.nio.channels.SeekableByteChannel{check(operation);channel.position(newPosition);return this}
    override fun size()=channel.size()
    override fun truncate(size:Long):java.nio.channels.SeekableByteChannel=throw UnsupportedOperationException()
    override fun isOpen()=channel.isOpen
    override fun close()=channel.close()
   }
   val seven=SevenZFile.builder().setReadBudget(operation.codecOperation()).setSeekableByteChannel(wrapped).setPassword(password).setMaxMemoryLimitKiB(budget.limits.decoderMemoryKiB).setTryToRecoverBrokenArchives(false).get()
   return seven
  }catch(e:Throwable){cleanupAfterFailure(e){channel.close()};when(e){
   is org.apache.commons.compress.archivers.sevenz.SevenZReadBudget.LimitException->reject(ArchiveCode.LIMIT)
   is org.apache.commons.compress.archivers.sevenz.SevenZReadBudget.UnsupportedException->reject(ArchiveCode.UNSUPPORTED)
   else->throw e
  }}
 }
 private fun tar(operation:Budget):GuardedTar {
  val raw=operation.input(Files.newInputStream(file),budget.limits.compressedBytes)
  try {
   val decoded=when(format){ArchiveFormat.TAR_GZ->GZIPInputStream(raw);ArchiveFormat.TAR_XZ->XZInputStream(raw,budget.limits.decoderMemoryKiB);else->raw}
   val expanded=operation.input(decoded,budget.limits.expandedBytes)
   val ratioGuard=object:FilterInputStream(expanded) {
    override fun read():Int {val b=ByteArray(1);return if(read(b,0,1)<0)-1 else b[0].toInt() and 255}
    override fun read(b:ByteArray,o:Int,l:Int):Int {val n=expanded.read(b,o,l);if(expanded.count>maxOf(1L,raw.count)*budget.limits.ratio)reject(ArchiveCode.LIMIT);return n}
    override fun skip(n:Long):Long {val b=ByteArray(65536);var total=0L;while(total<n){val count=read(b,0,minOf(b.size.toLong(),n-total).toInt());if(count<0)break;total+=count};return total}
   }
   return GuardedTar(ratioGuard,operation)
  }catch(e:Throwable){cleanupAfterFailure(e){raw.close()};throw e}
 }
 internal fun index(operation:Budget) {
  val rows=mutableListOf<ArchiveMember>()
  when(format) {
   ArchiveFormat.ZIP -> zip().use { z ->
    CommonsZip.builder().setPath(file).setCharset(java.nio.charset.Charset.forName("CP437")).setUseUnicodeExtraFields(false).get().use { commons ->
     val entries=commons.entries.toList();val headers=z.fileHeaders
     if(entries.size!=headers.size||entries.size>budget.limits.entries)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
     entries.forEachIndexed { i,e ->
      val raw=if(e.generalPurposeBit.usesUTF8ForNames())strictUtf8(e.rawName)else String(e.rawName,java.nio.charset.Charset.forName("CP437"))
      if(raw!=e.name||raw!=headers[i].fileName)reject(ArchiveCode.UNSAFE)
      if(e.compressedSize<0||e.size>maxOf(1L,e.compressedSize)*budget.limits.ratio)reject(ArchiveCode.LIMIT)
      val type=e.unixMode and 0xf000
      val mode=if(e.platform==org.apache.commons.compress.archivers.zip.ZipArchiveEntry.PLATFORM_UNIX&&e.unixMode!=0)Metadata.Reported(PosixMode(e.unixMode and 0xfff))else unknown()
      val extended=(e.getExtraField(org.apache.commons.compress.archivers.zip.X000A_NTFS.HEADER_ID) as? org.apache.commons.compress.archivers.zip.X000A_NTFS)?.modifyFileTime
       ?: (e.getExtraField(org.apache.commons.compress.archivers.zip.X5455_ExtendedTimestamp.HEADER_ID) as? org.apache.commons.compress.archivers.zip.X5455_ExtendedTimestamp)?.modifyFileTime
      val modified=extended?.let{Metadata.Reported(it.toInstant())}?:if(e.time!=-1L)Metadata.Synthetic(java.time.Instant.ofEpochMilli(e.time),"ZIP DOS local timestamp interpreted by library in ${java.time.ZoneId.systemDefault().id}; original zone/precision unavailable")else unknown()
      operation.check();add(rows,raw,e.isDirectory||type==0x4000,e.size,!e.isUnixSymlink&&type in setOf(0,0x8000,0x4000),mode,modified)
     }
    }
   }
   ArchiveFormat.SEVEN_Z -> seven(operation).use { s ->s.entries.forEach { e ->
    val attributes=if(e.hasWindowsAttributes) e.windowsAttributes else 0
    val unix=(attributes ushr 16) and 0xf000
    if(e.name?.contains('\ufffd')==true)reject(ArchiveCode.UNSAFE)
    val mode=if(e.hasWindowsAttributes&&unix!=0)Metadata.Reported(PosixMode((attributes ushr 16) and 0xfff))else unknown()
    val modified=if(e.hasLastModifiedDate)Metadata.Reported(e.lastModifiedTime.toInstant())else unknown()
    operation.check();add(rows,e.name?:reject(ArchiveCode.UNSAFE),e.isDirectory,e.size,!e.isAntiItem&&attributes and 0x400==0&&unix in setOf(0,0x8000,0x4000),mode,modified)
   } }
   else -> tar(operation).use { t ->while(true){check();val e=t.nextEntry?:break;operation.check();add(rows,e.name,e.isDirectory,e.size,e.linkFlag.toInt() in setOf(0,48,53),Metadata.Reported(PosixMode(e.mode and 0xfff)),Metadata.Reported(e.lastModifiedTime.toInstant()))};t.verifyEnd() }
  }
  indexed=rows.toList()
 }
 override suspend fun selectForExtraction(locations:List<Location.Archive>):ArchiveSelection {
  val frozen=locations.take(budget.limits.entries+1)
  if(frozen.isEmpty()||frozen.size>budget.limits.entries||frozen.distinct().size!=frozen.size)reject(ArchiveCode.INVALID)
  return withContext(Dispatchers.IO){mutex.withLock {
   val operation=budget.forOperation(currentCoroutineContext()[Job]);check(operation)
   ArchiveWorkspace.build(this@LegacyArchiveSession,workspace,indexed,operation).selection(frozen)
  }}
 }
 override suspend fun extract(selection:ArchiveSelection,outputName:String,options:ExtractionOptions,consent:ArchiveConsent):PrivateExtractionTree {
  val frozen=options.copy()
  if(selection.issuer!==this)reject(ArchiveCode.INVALID)
  return stageExtraction(this,selection,outputName,frozen,consent)
 }
 override suspend fun extractAll(outputName:String,options:ExtractionOptions,consent:ArchiveConsent):PrivateExtractionTree {
  val frozen=options.copy()
  val selection=selectForExtraction(listOf(Location.Archive(container,"")))
  return extract(selection,outputName,frozen,consent)
 }
 override suspend fun extractionContext(selection:ArchiveSelection):ExtractionContext=mutex.withLock {
  val operation=budget.forOperation(currentCoroutineContext()[Job]);check(operation)
  if(selection.issuer!==this)reject(ArchiveCode.INVALID)
  ExtractionContext(workspace,directory.parent,operation,trees,acquisitions.toList())
 }
 /** Borrowed facade for this explicitly opened snapshot. It never opens other containers. */
 override suspend fun workspace():ArchiveWorkspace=withContext(Dispatchers.IO){mutex.withLock {
  val operation=budget.forOperation(currentCoroutineContext()[Job]);check(operation)
  ArchiveWorkspace.build(this@LegacyArchiveSession,workspace,indexed,operation)
 } }
 override suspend fun validateOpen()=mutex.withLock {currentCoroutineContext().ensureActive();check()}
 // Delivered readers own their output, and pending/failed composites block snapshot
 // disposal. Budget reads remain accounted until their actual task has settled.
 override suspend fun readerAllowance(wanted:Int)=mutex.withLock {currentCoroutineContext().ensureActive();budget.reserveRead(wanted)}
 override suspend fun readerWork(bytes:Long)=mutex.withLock {currentCoroutineContext().ensureActive();budget.check(bytes)}
 override suspend fun list(emit:suspend(ArchiveMember)->Unit)=mutex.withLock {val operation=budget.forOperation(currentCoroutineContext()[Job]);check(operation);for(member in indexed){check(operation);emit(member)}}
 override suspend fun materialize(member:ArchiveMember,rawOutputName:String):PrivateArchiveOutput=ownedArchiveIo {mutex.withLock {
  val operation=budget.forOperation(currentCoroutineContext()[Job]);check(operation);if(indexed.getOrNull(member.ordinal)!==member||!member.supported||member.directory)reject(ArchiveCode.UNSUPPORTED)
  if(rawOutputName.endsWith('/')||safeName(rawOutputName,budget.limits).size!=1)reject(ArchiveCode.UNSAFE)
  if(expandedPoisoned||member.size>budget.limits.expandedBytes-expanded)reject(ArchiveCode.LIMIT)
  // Reserve the declared output BEFORE decode. Failed/short/cancelled attempts do not
  // refund it; an over-declared stream poisons future attempts rather than replaying work.
  expanded+=member.size
  val parent=privateDirectory(directory.parent,budget.limits.cacheBytes)
  try {
   val output=privateFile(parent,rawOutputName)
   val stream:InputStream=when(format){
    ArchiveFormat.ZIP -> {val z=zip();try{val input=z.getInputStream(z.fileHeaders[member.ordinal]);object:FilterInputStream(input){override fun close(){try{super.close()}finally{z.close()}}}}catch(e:Throwable){cleanupAfterFailure(e){z.close()};throw e}}
    ArchiveFormat.SEVEN_Z -> {val s=seven(operation);try{val input=s.getInputStream(s.entries.elementAt(member.ordinal));object:FilterInputStream(input){override fun close(){try{super.close()}finally{s.close()}}}}catch(e:Throwable){cleanupAfterFailure(e){s.close()};throw e}}
    else -> {val t=tar(operation);try{repeat(member.ordinal+1){if(t.nextEntry==null)reject(ArchiveCode.CORRUPT_OR_PASSWORD)};t}catch(e:Throwable){cleanupAfterFailure(e){t.close()};throw e}}
   }
   stream.use { input ->Files.newOutputStream(output).use { out ->val b=ByteArray(65536);var nbytes=0L
    while(true){check(operation);val n=input.read(b);if(n<0)break;if(n==0)reject(ArchiveCode.CORRUPT_OR_PASSWORD);nbytes+=n;operation.check(n.toLong())
     if(nbytes>member.size){expandedPoisoned=true;expanded=budget.limits.expandedBytes;reject(ArchiveCode.LIMIT)}
     if(nbytes>budget.limits.memberBytes||nbytes>maxOf(1L,compressed)*budget.limits.ratio)reject(ArchiveCode.LIMIT)
     CacheQuota.reserve(parent,n.toLong());out.write(b,0,n)
    };if(nbytes!=member.size)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
   } }
   syncPrivate(output);LegacyPrivateArchiveOutput(workspace,parent,output)
  }catch(e:Throwable){cleanupAfterFailure(e){CacheQuota.remove(parent)};archiveFailure(e)}
 } }
 override suspend fun openNested(member:ArchiveMember,nestedFormat:ArchiveFormat,consent:ArchiveConsent,password:CharArray?):ArchiveSession {
  // Own the password before materialize's first dispatch. Intermediate cleanup or logical
  // mapping failure must also release an already opened child, not discard its owner.
  val pass=ownedPassword(password)
  var output:PrivateArchiveOutput?=null
  var child:ArchiveSession?=null
  try {
   output=materialize(member,"nested.container")
   val source=output.source()
   child=ArchiveService(workspace,directory.parent,budget.limits,trees).open(source.location,source.expected,nestedFormat,consent,pass)
   val legacyChild=child as? LegacyArchiveSession?:reject(ArchiveCode.UNSUPPORTED)
   legacyChild.displayContainer=member.location
   legacyChild.acquisitions=acquisitions+legacyChild.acquisitions
   legacyChild.indexed=legacyChild.indexed.map{it.copy(location=Location.Archive(member.location,it.location.memberPath))}
   output.close();output=null
   return child
  }catch(failure:Throwable){
   withContext(NonCancellable+Dispatchers.IO) {
    cleanupAfterFailure(failure){child?.close()}
    cleanupAfterFailure(failure){output?.close()}
   }
   throw failure
  }finally{pass?.fill('\u0000')}
 }

 override fun close(){
  if(closed)return
  closing=true;contentOwners.stop() // Foreign input abort signals run outside the session mutex.
  contentOwners.requireQuiescent()
  if(!mutex.tryLock())reject(ArchiveCode.UNSUPPORTED) // A synchronous caller must not join active codec work.
  try{synchronized(cleanupLock){
   if(closed)return
   if(cleanupFailed)reject(ArchiveCode.UNSUPPORTED)
   try{CacheQuota.remove(directory);password?.fill('\u0000');closed=true}
   catch(failure:Throwable){cleanupFailed=true;throw failure} // Never replay ambiguous private disposal.
  }}finally{mutex.unlock()}
 }
 override fun toString()="ArchiveSession([private snapshot])"
}

/** Completed regular bytes owned by private cache, NEVER an archive identity token.
 * Keep alive until the caller has reconciled/finished any submitted real facade job. */
internal class LegacyPrivateArchiveOutput internal constructor(private val workspace:FileWorkspace,private val directory:Path,private val file:Path):PrivateArchiveOutput() {
 @Volatile private var closed=false
 override suspend fun source():SourceObject {
  if(closed)reject(ArchiveCode.CLOSED)
  val location=Location.Local(AbsolutePath(file.toAbsolutePath().toString()))
  val actual=workspace.inspect(location).value()
  if(actual.metadata.type.valueOrNull()!=EntryType.REGULAR_FILE||actual.evidence.objectToken==null||actual.evidence.revisionToken==null)reject(ArchiveCode.JOB_GUARANTEE_GAP)
  return SourceObject(location,actual.evidence)
 }
 /** Caller-selected real job policy/conflicts stay in existing facade; no CHECKED downgrade.
  * Explicit earlier-chosen binding is required and copied. The interim jobs executor
  * refuses bound requests until its coordinated implementation is available. */
 override suspend fun prepareCopy(destination:Location,binding:DirectoryBinding):OperationRequest.Copy {
  if(destination is Location.Archive)reject(ArchiveCode.UNSUPPORTED)
  if(binding.parent.location!=destination)reject(ArchiveCode.JOB_GUARANTEE_GAP)
  val ownedBinding=binding.copy(descendants=binding.descendants.toList())
  return OperationRequest.Copy(listOf(source()),destination,TransferOptions(copyVerification=CopyVerification.SHA256_READ_BACK,preserveModificationTime=false,preservePosixMode=false),expectedDestinationDirectory=ownedBinding)
 }
 override fun close(){closed=true;CacheQuota.remove(directory)}
}
