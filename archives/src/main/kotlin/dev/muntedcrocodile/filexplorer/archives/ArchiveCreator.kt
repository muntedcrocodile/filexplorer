package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import java.io.*
import java.nio.file.*
import java.util.zip.GZIPOutputStream
import net.lingala.zip4j.io.outputstream.ZipOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.*
import org.apache.commons.compress.archivers.tar.*
import org.tukaani.xz.*

data class CreationSource(val rawName:String,val source:SourceObject)
/** Generates a new immutable-by-ownership private regular output, no in-place archive edit.
 * User inputs are exclusively opened through FileWorkspace with original expected evidence. */
class ArchiveCreator private constructor(private val workspace:FileWorkspace,private val privateCache:Path?,private val limits:ArchiveLimits,
 private val native:NativeArchiveCreator?) {
 constructor(workspace:FileWorkspace,privateCache:Path,limits:ArchiveLimits=ArchiveLimits()):this(workspace,privateCache,limits,null)
 constructor(workspace:FileWorkspace,contents:ArchivePrivateContents,limits:ArchiveLimits=ArchiveLimits()):this(workspace,null,limits,NativeArchiveCreator(workspace,contents,limits))
 fun inspectNativeOutputs(limit:Int=100):Outcome<ArchiveCreationCustodySnapshot> = native?.inspect(limit)
  ?:Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"This creator has no native archive pool"))
 suspend fun quiesceNativeOutputs():Outcome<Unit> = native?.quiesce()
  ?:Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"This creator has no native archive pool"))
 suspend fun createOwned(inputs:List<CreationReadSource>,format:ArchiveFormat,outputName:String,consent:ArchiveConsent,password:CharArray?=null,
  retain:(PrivateArchiveOutput)->Unit):PrivateArchiveOutput = (native?:reject(ArchiveCode.UNSUPPORTED)).create(inputs,format,outputName,consent,password,retain)
 suspend fun create(inputs:List<CreationSource>,format:ArchiveFormat,outputName:String,consent:ArchiveConsent,password:CharArray?=null):PrivateArchiveOutput {
  if(native!=null){
   // Caller collections can execute arbitrary iteration code. Own the chosen
   // password first, exactly as createOwned does, and erase it on freeze failure.
   val pass=ownedPassword(password)
   try{
   val frozen=ArrayList<CreationReadSource>();val iterator=inputs.iterator()
   while(iterator.hasNext()){
    if(frozen.size>=limits.entries)reject(ArchiveCode.LIMIT)
    val input=iterator.next()
    val request=try{StrictReadRequest(input.source,limits.memberBytes+1).owned()}catch(_:IllegalArgumentException){reject(ArchiveCode.UNSUPPORTED)}
    frozen+=CreationReadSource.Strict(input.rawName,request)
   }
   return native.create(frozen,format,outputName,consent,pass){}
   }finally{pass?.fill('\u0000')}
  }
  // Snapshot bounded caller data before the first suspension/dispatch. Validation and all
  // later source IO use these same immutable elements, never the caller's mutable list.
  val ownedInputs=inputs.take(limits.entries+1)
  val pass=ownedPassword(password)
  try { return ownedArchiveIo {
  if(format==ArchiveFormat.SEVEN_Z||pass!=null&&format!=ArchiveFormat.ZIP)reject(ArchiveCode.UNSUPPORTED)
  if(ownedInputs.size !in 1..limits.entries||pass!=null&&pass.isEmpty()||outputName.endsWith('/')||safeName(outputName,limits).size!=1)reject(ArchiveCode.LIMIT)
  val budget=Budget(limits,currentCoroutineContext()[Job])
  val names=java.util.TreeSet<String>()
  for(input in ownedInputs) {
   if(input.rawName.endsWith('/'))reject(ArchiveCode.UNSAFE)
   val parts=safeName(input.rawName,limits);budget.check(input.rawName.length.toLong()*parts.size)
   val name=java.text.Normalizer.normalize(input.rawName,java.text.Normalizer.Form.NFC).lowercase(java.util.Locale.ROOT)
   if(name in names||names.ceiling("$name/")?.startsWith("$name/")==true)reject(ArchiveCode.UNSAFE)
   var slash=name.indexOf('/')
   while(slash>=0){if(name.substring(0,slash) in names)reject(ArchiveCode.UNSAFE);slash=name.indexOf('/',slash+1)}
   names.add(name)
  }
  val directory=privateDirectory(checkNotNull(privateCache),limits.cacheBytes)
  try {
   val path=privateFile(directory,outputName)
   var compressed=0L;var expanded=0L
   val raw=Files.newOutputStream(path)
   val bounded=object:FilterOutputStream(raw) {
    override fun write(b:Int){write(byteArrayOf(b.toByte()),0,1)}
    override fun write(b:ByteArray,o:Int,n:Int){budget.check(n.toLong());compressed+=n;if(compressed>limits.compressedBytes)reject(ArchiveCode.LIMIT);CacheQuota.reserve(directory,n.toLong());out.write(b,o,n)}
   }
   suspend fun copy(input:CreationSource,out:OutputStream,size:Long) {
    workspace.openRead(input.source.location,input.source.expected,0).value().useContent({ actual -> withContext(NonCancellable) { withContext(Dispatchers.IO) { actual.closeContent() } } }) { reader ->
     val bytes=ByteArray(65536);var count=0L
     while(true){budget.check();val n=reader.read(bytes,0,budget.reserveRead(bytes.size));if(n<0)break;if(n==0)reject(ArchiveCode.SOURCE_FAILED);count+=n;expanded+=n
      if(count>size||count>limits.memberBytes||expanded>limits.expandedBytes)reject(ArchiveCode.LIMIT)
      budget.check(n.toLong());out.write(bytes,0,n)
     };if(count!=size||workspace.inspect(input.source.location).value().evidence!=input.source.expected)reject(ArchiveCode.SOURCE_FAILED)
    }
   }
   suspend fun size(input:CreationSource):Long {
    val observed=workspace.inspect(input.source.location).value()
    if(observed.metadata.type.valueOrNull()!=EntryType.REGULAR_FILE)reject(ArchiveCode.UNSUPPORTED)
    val size=observed.metadata.sizeBytes.valueOrNull()?:reject(ArchiveCode.SOURCE_FAILED)
    if(size<0||size>limits.memberBytes)reject(ArchiveCode.LIMIT)
    return size
   }
   bounded.use { sink ->
    if(format==ArchiveFormat.ZIP) ZipOutputStream(sink,pass).use { zip ->
     for(input in ownedInputs){val size=size(input);val p=ZipParameters().apply {
      fileNameInZip=input.rawName;compressionMethod=CompressionMethod.DEFLATE;entrySize=size
      isEncryptFiles=pass!=null;if(pass!=null){encryptionMethod=EncryptionMethod.AES;aesKeyStrength=AesKeyStrength.KEY_STRENGTH_256}
     };zip.putNextEntry(p);copy(input,zip,size);zip.closeEntry()}
    } else {
     val compressedOut=when(format){ArchiveFormat.TAR_GZ->GZIPOutputStream(sink);ArchiveFormat.TAR_XZ->XZOutputStream(sink,LZMA2Options(1));else->sink}
     TarArchiveOutputStream(compressedOut,"UTF-8").use { tar ->
      tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU)
      for(input in ownedInputs){val size=size(input);val entry=TarArchiveEntry(input.rawName).apply { this.size=size; mode=420 };tar.putArchiveEntry(entry);copy(input,tar,size);tar.closeArchiveEntry()}
     }
    }
   }
   syncPrivate(path);LegacyPrivateArchiveOutput(workspace,directory,path)
  }catch(e:Throwable){cleanupAfterFailure(e){CacheQuota.remove(directory)};archiveFailure(e)}
  } }finally{pass?.fill('\u0000')}
 }
}
