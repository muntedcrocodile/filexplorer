package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import java.nio.file.*
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32

class ArchiveFullHeaderTest {
 private lateinit var root:Path;private lateinit var cache:Path
 private val workspace=DiskWorkspace()
 @Before fun setup(){root=Files.createTempDirectory("archive-full-header");cache=Files.createDirectory(root.resolve("cache"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))}
 @After fun cleanup(){Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
 private suspend fun source(name:String,bytes:ByteArray)=workspace.source(Files.write(root.resolve(name),bytes))
 private fun fixture(name:String)=javaClass.getResourceAsStream("/sevenz/$name.7z")!!.use{it.readBytes()}
 private suspend fun members(session:ArchiveSession)=mutableListOf<ArchiveMember>().also{out->session.list{out.add(it)}}
 @Test fun realEncodedAndHiddenHeadersThroughFacadeRetainExactNamesAndBytes()=runBlocking<Unit> {
  for(name in listOf("encoded","hidden-aes")) {
   val src=source("$name.7z",fixture(name));val pass=if(name=="hidden-aes")"FixtureOnly".toCharArray()else null
   ArchiveService(workspace,cache).open(src.location,src.expected,ArchiveFormat.SEVEN_Z,ArchiveConsent.EXPLICIT_STAGING,pass).use { session ->
    val facade=session.workspace();val actual=members(session)
    assertEquals(if(name=="encoded")20 else 1,actual.size)
    for(member in actual) {
     assertEquals(member.location,(facade.inspect(member.location) as Outcome.Success).value.location)
     val reader=(facade.openRead(member.location,null) as Outcome.Success).value
     reader.useContent({ actual -> withContext(NonCancellable+Dispatchers.IO){actual.closeContent()} }){val out=java.io.ByteArrayOutputStream();val b=ByteArray(65536);while(true){val n=it.read(b);if(n<0)break;out.write(b,0,n)};assertEquals("archive fixture: café 雪\n",String(out.toByteArray()))}
    }
    assertEquals(src.expected,session.acquisitionChain.single().expected)
   }
  }
  assertEquals(0,Files.list(cache).use{it.count()})
 }
 @Test fun wrongHiddenPasswordCorruptionAndTruncationNeverRetainOwners()=runBlocking<Unit> {
  val normal=fixture("hidden-aes");val source=source("hidden.7z",normal)
  try{ArchiveService(workspace,cache).open(source.location,source.expected,ArchiveFormat.SEVEN_Z,ArchiveConsent.EXPLICIT_STAGING,"wrong".toCharArray()).close();fail("Wrong hidden password accepted")}catch(e:ArchiveException){assertTrue(e.code in setOf(ArchiveCode.CORRUPT_OR_PASSWORD,ArchiveCode.LIMIT))}
  assertEquals(0,Files.list(cache).use{it.count()})
  for(bytes in listOf(normal.copyOf(normal.size-8),normal.copyOf().also{it[33]=(it[33].toInt() xor 1).toByte()})) {
   val input=source("broken.7z",bytes)
   try{ArchiveService(workspace,cache).open(input.location,input.expected,ArchiveFormat.SEVEN_Z,ArchiveConsent.EXPLICIT_STAGING,"FixtureOnly".toCharArray()).use{session->session.materialize(members(session).single()).close()};fail("Broken encrypted data accepted")}catch(e:ArchiveException){assertTrue(e.code in setOf(ArchiveCode.CORRUPT_OR_PASSWORD,ArchiveCode.LIMIT))}
   assertEquals(0,Files.list(cache).use{it.count()})
  }
 }
 @Test fun headerPayloadAndFailedReopensShareActualSessionKdfBudget()=runBlocking<Unit> {
  val input=source("hidden.7z",fixture("hidden-aes"))
  ArchiveService(workspace,cache).open(input.location,input.expected,ArchiveFormat.SEVEN_Z,ArchiveConsent.EXPLICIT_STAGING,"FixtureOnly".toCharArray()).use { session ->
   val member=members(session).single()
   session.materialize(member).close() // header during index + reopened header + actual payload
   repeat(2) {
    try{session.materialize(member);fail("Shared KDF budget reset on reopen/failure")}catch(e:ArchiveException){assertEquals(ArchiveCode.LIMIT,e.code)}
    assertEquals(1,Files.list(cache).use{it.count()}) // only original session; no orphan output
   }
  }
  assertEquals(0,Files.list(cache).use{it.count()})
 }
 @Test fun hostileEncryptedHeaderIsRejectedByActualServiceInKillableProcess() {
  val bytes=fixture("hidden-aes");val pattern=byteArrayOf(6,0xf1.toByte(),7,1)
  val at=(bytes.indices.first{n->n+pattern.size<bytes.size&&bytes.copyOfRange(n,n+pattern.size).contentEquals(pattern)})+pattern.size+1
  bytes[at]=((bytes[at].toInt() and 0xc0) or 60).toByte()
  val h=java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN);val off=32+h.getLong(12).toInt();val size=h.getLong(20).toInt()
  val crc=CRC32();crc.update(bytes,off,size);h.putInt(28,crc.value.toInt());crc.reset();crc.update(bytes,12,20);h.putInt(8,crc.value.toInt())
  val file=Files.write(root.resolve("hostile.7z"),bytes)
  val process=ProcessBuilder(System.getProperty("java.home")+"/bin/java","-Xmx128m","-cp",System.getProperty("archive.test.classpath"),FullHeaderServiceProbe::class.java.name,file.toString(),cache.toString()).redirectErrorStream(true).start()
  if(!process.waitFor(8,TimeUnit.SECONDS)){process.destroyForcibly();assertTrue(process.waitFor(3,TimeUnit.SECONDS));fail("Codec service exceeded killable deadline")}
  val result=process.inputStream.readBytes().decodeToString().trim();assertEquals(result,0,process.exitValue());assertEquals("LIMIT clean",result)
  assertEquals(0,Files.list(cache).use{it.count()})
 }
}
object FullHeaderServiceProbe {
 @JvmStatic fun main(args:Array<String>)=runBlocking {
  val workspace=DiskWorkspace();val input=workspace.source(Paths.get(args[0]));val cache=Paths.get(args[1])
  try{ArchiveService(workspace,cache).open(input.location,input.expected,ArchiveFormat.SEVEN_Z,ArchiveConsent.EXPLICIT_STAGING,"FixtureOnly".toCharArray()).close();error("Unsafe header accepted")}
  catch(e:ArchiveException){check(e.code==ArchiveCode.LIMIT);check(Files.list(cache).use{it.count()}==0L);println("LIMIT clean")}
 }
}
