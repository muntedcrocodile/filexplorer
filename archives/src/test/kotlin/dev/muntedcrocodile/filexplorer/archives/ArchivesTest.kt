package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.*
import org.junit.Assert.*
import java.nio.file.*
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import org.apache.commons.compress.archivers.tar.*
import org.apache.commons.compress.archivers.zip.*
import org.apache.commons.compress.archivers.sevenz.SevenZFile

/** Host fixture workspace issues actual inode/file-content observations, not archive IDs.
 * It is a test adapter; it does not certify Android LocalStorageBackend/job guarantees. */
internal class DiskWorkspace:FileWorkspace by BackendFileWorkspace(BackendRegistry(emptyList())) {
 var lastExpected:ObjectEvidence?=null;var reads=0
 private fun path(l:Location)=Paths.get((l as Location.Local).navigationPath.value)
 override suspend fun inspect(location:Location):Outcome<DirectoryEntry> {
  val p=path(location);val attrs=Files.readAttributes(p,"unix:dev,ino,ctime,size,lastModifiedTime",LinkOption.NOFOLLOW_LINKS)
  val size=Metadata.Reported(Files.size(p));val directory=Files.isDirectory(p);val bytes=if(directory)byteArrayOf()else Files.readAllBytes(p)
  val hash=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
  return Outcome.Success(DirectoryEntry(location,p.fileName.toString(),EntryMetadata(type=Metadata.Reported(if(directory)EntryType.DIRECTORY else EntryType.REGULAR_FILE),sizeBytes=size),ObjectEvidence("fixture:${Files.readString(Paths.get("/proc/sys/kernel/random/boot_id")).trim()}:${attrs["dev"]}:${attrs["ino"]}",hash,size)))
 }
 override suspend fun openRead(location:Location,expected:ObjectEvidence?,offsetBytes:Long):Outcome<ContentReader> {
  lastExpected=expected;reads++
  if(expected!=null&&(inspect(location) as Outcome.Success).value.evidence!=expected)return Outcome.Failed(Failure(FailureCode.CHANGED,"Fixture changed"))
  val input=java.nio.channels.FileChannel.open(path(location));input.position(offsetBytes)
  return Outcome.Success(object:ContentReader,AsyncContentClose {
   private val calls=Mutex();private val stopped=java.util.concurrent.atomic.AtomicBoolean()
   private var attempted=false;private var failure:Failure?=null
   override suspend fun read(buffer:ByteArray,offset:Int,length:Int)=calls.withLock{
    check(!stopped.get());input.read(java.nio.ByteBuffer.wrap(buffer,offset,length))
   }
   override fun abort(){stopped.set(true)}
   override suspend fun closeAndJoin():Outcome<Unit> = withContext(NonCancellable+Dispatchers.IO){calls.withLock{
    stopped.set(true);failure?.let{return@withLock Outcome.Failed(it)}
    if(!attempted){attempted=true;try{input.close()}catch(_:Exception){
     val reason=Failure(FailureCode.IO,"Actual fixture channel close failed");failure=reason;return@withLock Outcome.Failed(reason)
    }}
    Outcome.Success(Unit) // Actual synchronous channel close after every real mutex-serialized read; no detached tasks.
   }}
   override fun close(){runBlocking{when(val result=closeAndJoin()){is Outcome.Success->Unit;is Outcome.Failed->throw ContentCloseException(result.failure)}}}
  })
 }
 suspend fun source(path:Path):SourceObject {val l=Location.Local(AbsolutePath(path.toString()));return SourceObject(l,(inspect(l) as Outcome.Success).value.evidence)}
}
class ArchivesTest {
 private lateinit var root:Path;private lateinit var cache:Path
 private val w=DiskWorkspace()
 @Before fun setup(){root=Files.createTempDirectory("archives-test");cache=Files.createDirectory(root.resolve("cache"),java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")))}
 @After fun cleanup(){Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
 private fun source(name:String,bytes:ByteArray):Path=Files.write(root.resolve(name),bytes)
 private suspend fun members(s:ArchiveSession)=mutableListOf<ArchiveMember>().also{rows->s.list{rows.add(it)}}
 private suspend fun data(output:PrivateArchiveOutput):ByteArray {
  val src=output.source();val reader=(w.openRead(src.location,src.expected,0) as Outcome.Success).value
  val out=java.io.ByteArrayOutputStream();reader.use{val b=ByteArray(8192);while(true){val n=it.read(b);if(n<0)break;out.write(b,0,n)}};return out.toByteArray()
 }
 @Test fun genuineZipTarGzipXzAndEncryptedZipRoundTripThroughWorkspace()=runBlocking<Unit> {
  val bytes="Unicode café 雪 🦎\n".repeat(20).toByteArray();val original=source("input",bytes);val src=w.source(original)
  val before=java.security.Security.getProviders().map{it.name}
  for(format in listOf(ArchiveFormat.ZIP,ArchiveFormat.TAR,ArchiveFormat.TAR_GZ,ArchiveFormat.TAR_XZ)) {
   for(encrypt in if(format==ArchiveFormat.ZIP)listOf(false,true)else listOf(false)) {
    val pass=if(encrypt)"fixture-password".toCharArray()else null
    ArchiveCreator(w,cache).create(listOf(CreationSource("space/café 雪 🦎.txt",src)),format,"output.bin",ArchiveConsent.EXPLICIT_STAGING,pass).use { output ->
     val staged=output.source()
     ArchiveService(w,cache).open(staged.location,staged.expected,format,ArchiveConsent.EXPLICIT_STAGING,pass).use { session ->
      assertEquals(staged.expected,session.acquisitionChain.single().expected);assertEquals(staged.expected,w.lastExpected)
      val member=members(session).single();assertEquals("space/café 雪 🦎.txt",member.location.memberPath)
      session.materialize(member).use { assertArrayEquals(bytes,data(it));assertEquals(staged.expected,session.acquisitionChain.single().expected) }
     }
    }
   }
  }
  assertEquals(before,java.security.Security.getProviders().map{it.name})
 }
 @Test fun encryptedZipWrongPasswordAndTruncationNeverProduceCompletedOutput()=runBlocking<Unit> {
  val src=w.source(source("input","secret archive bytes".toByteArray()))
  ArchiveCreator(w,cache).create(listOf(CreationSource("file",src)),ArchiveFormat.ZIP,"encrypted.zip",ArchiveConsent.EXPLICIT_STAGING,"correct".toCharArray()).use { output ->
   val s=output.source()
   ArchiveService(w,cache).open(s.location,s.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING,"wrong".toCharArray()).use { session ->
    try{session.materialize(members(session).single());fail("Wrong password accepted")}catch(e:ArchiveException){assertEquals(ArchiveCode.CORRUPT_OR_PASSWORD,e.code)}
   }
   val bytes=data(output);val truncated=source("truncated.zip",bytes.copyOf(bytes.size-12))
   try{ArchiveService(w,cache).open(w.source(truncated).location,null,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING);fail("Truncated accepted")}catch(_:ArchiveException){}
  }
 }
 @Test fun genuinePlainHeaderEncryptedSevenZPayloadWrongPasswordAndCorruption()=runBlocking<Unit> {
  val bytes=javaClass.getResourceAsStream("/sevenz/plain-aes.7z")!!.readBytes();val p=source("encrypted.7z",bytes);val src=w.source(p)
  ArchiveService(w,cache).open(src.location,src.expected,ArchiveFormat.SEVEN_Z,ArchiveConsent.EXPLICIT_STAGING,"FixtureOnly".toCharArray()).use { session ->
   session.materialize(members(session).single()).use { assertEquals("archive fixture: café 雪\n",String(data(it))) }
  }
  ArchiveService(w,cache).open(src.location,src.expected,ArchiveFormat.SEVEN_Z,ArchiveConsent.EXPLICIT_STAGING,"wrong".toCharArray()).use { session ->
   try{session.materialize(members(session).single());fail("Wrong7z password accepted")}catch(e:ArchiveException){assertEquals(ArchiveCode.CORRUPT_OR_PASSWORD,e.code)}
  }
  val changed=bytes.copyOf().also{it[33]=(it[33].toInt() xor 1).toByte()};val broken=source("corrupt.7z",changed)
  try {ArchiveService(w,cache).open(w.source(broken).location,null,ArchiveFormat.SEVEN_Z,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,"FixtureOnly".toCharArray()).use{session->session.materialize(members(session).single()).close()};fail("Corrupt accepted")}catch(_:ArchiveException){}
 }
 @Test fun unsafeDuplicateAbsoluteDriveBackslashAndPrefixCollisionsNeverAlias()=runBlocking<Unit> {
  for(names in listOf(listOf("../escape"),listOf("/absolute"),listOf("C:/drive"),listOf("bad\\name"),listOf("same","same"),listOf("File","file"),listOf("parent","parent/child"))) {
   val file=root.resolve("unsafe.zip")
   ZipArchiveOutputStream(file.toFile()).use { out ->for(name in names){out.putArchiveEntry(ZipArchiveEntry(name));out.write(byteArrayOf(1));out.closeArchiveEntry()}}
   if(names.any{it.contains('\\')}) {
    val raw=Files.readAllBytes(file);val good="bad/name".toByteArray();val bad="bad\\name".toByteArray()
    for(i in 0..raw.size-good.size)if(raw.copyOfRange(i,i+good.size).contentEquals(good))bad.copyInto(raw,i)
    Files.write(file,raw)
   }
   try{ArchiveService(w,cache).open(w.source(file).location,null,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING).close();fail("Unsafe archive accepted: $names")}catch(e:ArchiveException){assertEquals(ArchiveCode.UNSAFE,e.code)}
  }
 }
 @Test fun tarLinksAndDevicesAreReportedUnsupportedAndCannotBecomeOutputs()=runBlocking<Unit> {
  val file=root.resolve("special.tar")
  TarArchiveOutputStream(Files.newOutputStream(file)).use { out ->
   for((name,flag)in listOf("link" to TarConstants.LF_SYMLINK,"hard" to TarConstants.LF_LINK,"fifo" to TarConstants.LF_FIFO,"block" to TarConstants.LF_BLK)) {
    val e=TarArchiveEntry(name,flag).apply { linkName="../../outside" };out.putArchiveEntry(e);out.closeArchiveEntry()
   }
  }
  ArchiveService(w,cache).open(w.source(file).location,null,ArchiveFormat.TAR,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING).use { s ->
   val all=members(s);assertEquals(4,all.size);assertTrue(all.none{it.supported})
   for(m in all)try{s.materialize(m);fail("Special extracted")}catch(e:ArchiveException){assertEquals(ArchiveCode.UNSUPPORTED,e.code)}
  }
 }
 @Test fun boundsSourceChangeConsentCancellationAndExactPrivateCopyPreparation()=runBlocking<Unit> {
  val src=w.source(source("input",ByteArray(4096){1}))
  ArchiveCreator(w,cache).create(listOf(CreationSource("file",src)),ArchiveFormat.ZIP,"result.zip",ArchiveConsent.EXPLICIT_STAGING).use { out ->
   val archive=out.source()
   try{ArchiveService(w,cache,ArchiveLimits(memberBytes=100)).open(archive.location,archive.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING);fail("Size bound ignored")}catch(e:ArchiveException){assertEquals(ArchiveCode.LIMIT,e.code)}
   val count=w.reads
   try{ArchiveService(w,cache).open(archive.location,null,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING);fail("Implicit unversioned download")}catch(_:ArchiveException){}
   assertEquals(count,w.reads)
   val chosen=Files.createDirectory(root.resolve("chosen-destination"));val identity=w.source(chosen)
   val binding=DirectoryBinding(DirectoryIdentity(identity.location,identity.expected.objectToken!!))
   val copy=out.prepareCopy(identity.location,binding)
   assertEquals(binding,copy.expectedDestinationDirectory)
   try{out.prepareCopy(Location.Local(AbsolutePath("/different-destination")),binding);fail("Chosen parent binding discarded")}catch(e:ArchiveException){assertEquals(ArchiveCode.JOB_GUARANTEE_GAP,e.code)}
   assertEquals(archive,copy.sources.single());assertNotNull(copy.sources.single().expected.objectToken)
   ArchiveService(w,cache).open(archive.location,archive.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING).use { s ->
    val entered=CompletableDeferred<Unit>();val job=launch { s.list{entered.complete(Unit);awaitCancellation()} }
    entered.await();withTimeout(2000){job.cancelAndJoin()}
   }
  }
  val path=Paths.get((src.location as Location.Local).navigationPath.value);Files.write(path,byteArrayOf(7))
  try{ArchiveCreator(w,cache).create(listOf(CreationSource("file",src)),ArchiveFormat.TAR,"stale.tar",ArchiveConsent.EXPLICIT_STAGING);fail("Expected evidence dropped")}catch(e:ArchiveException){assertEquals(ArchiveCode.SOURCE_FAILED,e.code)}
 }
 @Test fun nestedArchivesOpenOnlyExplicitlyAndRetainContainerMemberAddresses()=runBlocking<Unit> {
  val src=w.source(source("nested-input","nested bytes".toByteArray()))
  ArchiveCreator(w,cache).create(listOf(CreationSource("inside.txt",src)),ArchiveFormat.ZIP,"inner.zip",ArchiveConsent.EXPLICIT_STAGING).use { inner ->
   ArchiveCreator(w,cache).create(listOf(CreationSource("inner.zip",inner.source())),ArchiveFormat.TAR,"outer.tar",ArchiveConsent.EXPLICIT_STAGING).use { outer ->
    val source=outer.source()
    ArchiveService(w,cache).open(source.location,source.expected,ArchiveFormat.TAR,ArchiveConsent.EXPLICIT_STAGING).use { outerSession ->
     val entry=members(outerSession).single();assertEquals("inner.zip",entry.location.memberPath)
     outerSession.openNested(entry,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING).use { nested ->
      assertEquals(entry.location,nested.container)
      assertEquals(source.expected,nested.acquisitionChain.first().expected)
      assertEquals(2,nested.acquisitionChain.size)
      val file=members(nested).single();assertEquals(Location.Archive(entry.location,"inside.txt"),file.location)
      nested.materialize(file).use{assertEquals("nested bytes",String(data(it)))}
     }
    }
   }
  }
 }
 @Test fun aggregateCacheAndEntryAndCompressedDownloadBudgetsFailWithoutRetainedOutputs()=runBlocking<Unit> {
  val src=w.source(source("limit-input",ByteArray(4096){1}))
  try{ArchiveCreator(w,cache,ArchiveLimits(cacheBytes=16)).create(listOf(CreationSource("file",src)),ArchiveFormat.ZIP,"too-big.zip",ArchiveConsent.EXPLICIT_STAGING);fail("Cache budget ignored")}catch(e:ArchiveException){assertEquals(ArchiveCode.LIMIT,e.code)}
  assertEquals(0,Files.list(cache).use{it.count()})
  ArchiveCreator(w,cache).create(listOf(CreationSource("one",src),CreationSource("two",src)),ArchiveFormat.TAR,"two.tar",ArchiveConsent.EXPLICIT_STAGING).use { out ->
   val source=out.source()
   try{ArchiveService(w,cache,ArchiveLimits(entries=1)).open(source.location,source.expected,ArchiveFormat.TAR,ArchiveConsent.EXPLICIT_STAGING);fail("Entry bound ignored")}catch(e:ArchiveException){assertEquals(ArchiveCode.LIMIT,e.code)}
   try{ArchiveService(w,cache,ArchiveLimits(compressedBytes=16)).open(source.location,source.expected,ArchiveFormat.TAR,ArchiveConsent.EXPLICIT_STAGING);fail("Download bound ignored")}catch(e:ArchiveException){assertEquals(ArchiveCode.LIMIT,e.code)}
  }
  assertEquals(0,Files.list(cache).use{it.count()})
 }
 @Test fun visibleAesWorkBudgetIsPasswordBytesTimesIterationsNotOnlyPower() {
  val path=source("kdf-bytes.7z",javaClass.getResourceAsStream("/sevenz/plain-aes.7z")!!.readBytes())
  val channel=java.nio.channels.FileChannel.open(path);SevenZGuard.header(channel)
  SevenZFile.builder().setReadBudget(Budget(ArchiveLimits(),null).codecOperation()).setSeekableByteChannel(channel).setMaxMemoryLimitKiB(32768).setTryToRecoverBrokenArchives(false).get().use { seven ->
   assertTrue(SevenZGuard.graph(seven,11,ArchiveLimits(),Files.size(path))>1000000)
   try{SevenZGuard.graph(seven,128,ArchiveLimits(kdfByteRounds=20000000),Files.size(path));fail("KDF byte-work ignored")}catch(e:ArchiveException){assertEquals(ArchiveCode.LIMIT,e.code)}
  }
 }

 @Test fun gnuLongNamesPaxPathsAndCorruptGzipTrailerAreChecked()=runBlocking<Unit> {
  val src=w.source(source("long-input","long bytes".toByteArray()))
  val longName="long/"+"é".repeat(80)+".txt"
  ArchiveCreator(w,cache).create(listOf(CreationSource(longName,src)),ArchiveFormat.TAR_GZ,"long.tar.gz",ArchiveConsent.EXPLICIT_STAGING).use{out->
   val source=out.source()
   ArchiveService(w,cache).open(source.location,source.expected,ArchiveFormat.TAR_GZ,ArchiveConsent.EXPLICIT_STAGING).use{s->val member=members(s).single();assertEquals(longName,member.location.memberPath);s.materialize(member).use{assertEquals("long bytes",String(data(it)))}}
   val corrupted=data(out).also{it[it.size-8]=(it[it.size-8].toInt() xor 1).toByte()};val bad=w.source(this@ArchivesTest.source("bad-crc.gz",corrupted))
   try{ArchiveService(w,cache).open(bad.location,bad.expected,ArchiveFormat.TAR_GZ,ArchiveConsent.EXPLICIT_STAGING).close();fail("Gzip CRC ignored")}catch(e:ArchiveException){assertEquals(ArchiveCode.CORRUPT_OR_PASSWORD,e.code)}
  }
  val path=root.resolve("pax.tar")
  TarArchiveOutputStream(Files.newOutputStream(path),"UTF-8").use{out->out.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);val e=TarArchiveEntry(longName).apply{size=3};out.putArchiveEntry(e);out.write(byteArrayOf(1,2,3));out.closeArchiveEntry()}
  val source=w.source(path)
  ArchiveService(w,cache).open(source.location,source.expected,ArchiveFormat.TAR,ArchiveConsent.EXPLICIT_STAGING).use{s->assertEquals(longName,members(s).single().location.memberPath)}
 }

 @Test fun legacyCp437NamesAndHostilePaxSizeHaveExplicitBoundedResults()=runBlocking<Unit> {
  val path=root.resolve("legacy.zip")
  ZipArchiveOutputStream(path.toFile()).use { out->out.setEncoding("CP437");out.setUseLanguageEncodingFlag(false);out.putArchiveEntry(ZipArchiveEntry("café.txt"));out.write(byteArrayOf(7));out.closeArchiveEntry() }
  val source=w.source(path)
  ArchiveService(w,cache).open(source.location,source.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING).use{s->val member=members(s).single();assertEquals("café.txt",member.location.memberPath);s.materialize(member).use{assertArrayEquals(byteArrayOf(7),data(it))}}
  val header=ByteArray(512);TarArchiveEntry("PaxHeader",TarConstants.LF_PAX_EXTENDED_HEADER_LC).apply{size=1024L*1024*1024}.writeEntryHeader(header)
  val huge=w.source(this@ArchivesTest.source("huge-header.tar",header))
  try{ArchiveService(w,cache).open(huge.location,huge.expected,ArchiveFormat.TAR,ArchiveConsent.EXPLICIT_STAGING).close();fail("Huge metadata header accepted")}catch(e:ArchiveException){assertEquals(ArchiveCode.LIMIT,e.code)}
 }

 @Test fun completedMemberOwnershipSurvivesSessionCloseUntilCallerReleasesIt()=runBlocking<Unit> {
  val src=w.source(source("retained-input","retained output".toByteArray()))
  ArchiveCreator(w,cache).create(listOf(CreationSource("file.txt",src)),ArchiveFormat.ZIP,"archive.zip",ArchiveConsent.EXPLICIT_STAGING).use { archive ->
   val source=archive.source()
   val session=ArchiveService(w,cache).open(source.location,source.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING)
   val output=session.materialize(members(session).single());session.close()
   output.use { assertEquals("retained output",String(data(it))) }
  }
  assertEquals(0,Files.list(cache).use{it.count()})
 }
 @Test fun truncatedTarCannotBecomeASuccessfulEmptyListing()=runBlocking<Unit> {
  for(bytes in listOf(byteArrayOf(),ByteArray(100),ByteArray(512))) {
   val source=w.source(this@ArchivesTest.source("incomplete.tar",bytes))
   try{ArchiveService(w,cache).open(source.location,source.expected,ArchiveFormat.TAR,ArchiveConsent.EXPLICIT_STAGING).close();fail("Truncated TAR accepted")}catch(e:ArchiveException){assertEquals(ArchiveCode.CORRUPT_OR_PASSWORD,e.code)}
  }
 }
 @Test fun unknownCrashRetainedCacheIsNotDiscardedOrOverwritten()=runBlocking<Unit> {
  val orphan=Files.createDirectory(cache.resolve("archive-retained-from-previous-owner"))
  val input=w.source(source("orphan-input",byteArrayOf(1)));val reads=w.reads
  try{ArchiveService(w,cache).open(input.location,input.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING);fail("Unknown cache ownership ignored")}catch(e:ArchiveException){assertEquals(ArchiveCode.UNSUPPORTED,e.code)}
  assertEquals(reads,w.reads);assertTrue(Files.exists(orphan))
 }

 @Test fun ownedCacheCleanupNeverTraversesAnUnexpectedSymlink()=runBlocking<Unit> {
  val src=w.source(source("cleanup-input",byteArrayOf(1)))
  val outside=Files.createDirectory(root.resolve("outside"));val keep=Files.write(outside.resolve("keep"),byteArrayOf(9))
  val output=ArchiveCreator(w,cache).create(listOf(CreationSource("file",src)),ArchiveFormat.ZIP,"output.zip",ArchiveConsent.EXPLICIT_STAGING)
  val owned=Paths.get((output.source().location as Location.Local).navigationPath.value).parent
  Files.createSymbolicLink(owned.resolve("unexpected-link"),outside)
  output.close();assertArrayEquals(byteArrayOf(9),Files.readAllBytes(keep));assertFalse(Files.exists(owned))
 }

 @Test fun highPowerClearHeaderAndEncodedEncryptedHeadersAreRejectedInKillableProcesses() {
  val original=javaClass.getResourceAsStream("/sevenz/plain-aes.7z")!!.readBytes()
  val buffer=java.nio.ByteBuffer.wrap(original).order(java.nio.ByteOrder.LITTLE_ENDIAN)
  val start=32+buffer.getLong(12).toInt();val length=buffer.getLong(20).toInt()
  var changed=false
  for(i in start until original.size-6)if(original.copyOfRange(i,i+4).contentEquals(byteArrayOf(6,0xf1.toByte(),7,1))) {
   original[i+5]=((original[i+5].toInt() and 0xc0) or 60).toByte();changed=true
  }
  assertTrue(changed)
  fun crc(offset:Int,n:Int)=CRC32().apply{update(original,offset,n)}.value.toInt()
  buffer.putInt(28,crc(start,length));buffer.putInt(8,crc(12,20))
  val high=source("high.7z",original)
  val cases=mutableListOf(high to "LIMIT")
  val dictionary=javaClass.getResourceAsStream("/sevenz/plain-aes.7z")!!.readBytes()
  val dictBuffer=java.nio.ByteBuffer.wrap(dictionary).order(java.nio.ByteOrder.LITTLE_ENDIAN)
  var found=false
  for(i in start until dictionary.size-4)if(dictionary[i]==0x21.toByte()&&dictionary[i+1]==0x21.toByte()&&dictionary[i+2]==1.toByte()){dictionary[i+3]=40;found=true;break}
  assertTrue(found)
  fun dictCrc(offset:Int,n:Int)=CRC32().apply{update(dictionary,offset,n)}.value.toInt()
  dictBuffer.putInt(28,dictCrc(start,length));dictBuffer.putInt(8,dictCrc(12,20))
  cases.add(source("dictionary.7z",dictionary) to "LIMIT")
  for(name in listOf("hidden-aes","encoded"))cases.add(source("$name.7z",javaClass.getResourceAsStream("/sevenz/$name.7z")!!.readBytes()) to "UNSUPPORTED")
  for((path,expected)in cases){
   val p=ProcessBuilder(System.getProperty("java.home")!!+"/bin/java","-Xmx128m","-cp",System.getProperty("archive.test.classpath")!!,HostileProbe::class.java.name,path.toString()).redirectErrorStream(true).start()
   if(!p.waitFor(8,TimeUnit.SECONDS)){p.destroyForcibly();p.waitFor(3,TimeUnit.SECONDS);fail("Codec exceeded killable-process deadline")}
   val text=String(p.inputStream.readBytes());assertEquals(text,0,p.exitValue());assertEquals(expected,text.trim())
  }
 }
}
object HostileProbe {
 @JvmStatic fun main(args:Array<String>) {
  try {
   val channel=java.nio.channels.FileChannel.open(Paths.get(args[0]));SevenZGuard.header(channel)
   SevenZFile.builder().setReadBudget(Budget(ArchiveLimits(),null).codecOperation()).setSeekableByteChannel(channel).setPassword("FixtureOnly".toCharArray()).setMaxMemoryLimitKiB(32768).setTryToRecoverBrokenArchives(false).get().use { s ->
    SevenZGuard.graph(s,11,ArchiveLimits());s.getInputStream(s.entries.first()).use{it.readAllBytes()}
   }
   kotlin.system.exitProcess(3)
  }catch(e:ArchiveException){println(e.code.name)}
  catch(_:org.apache.commons.compress.archivers.sevenz.SevenZReadBudget.LimitException){println("LIMIT")}
  catch(_:org.apache.commons.compress.archivers.sevenz.SevenZReadBudget.UnsupportedException){println("UNSUPPORTED")}
 }
}
