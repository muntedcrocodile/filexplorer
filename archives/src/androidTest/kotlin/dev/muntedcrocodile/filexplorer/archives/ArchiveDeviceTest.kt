package dev.muntedcrocodile.filexplorer.archives

import android.test.InstrumentationTestCase
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.runBlocking
import java.nio.file.attribute.PosixFilePermissions
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.security.Security
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.tukaani.xz.*

/** Compiled/dexed only. Future device run exercises actual codec/JCA/reflection linkage. */
@Suppress("DEPRECATION")
class ArchiveDeviceTest:InstrumentationTestCase() {
 fun testActualPlainHeaderAesSevenZAndXzWithoutProviderReplacement() {
  val providers=Security.getProviders().map{it.name}
  val path=Files.createTempFile(instrumentation.targetContext.cacheDir.toPath(),"archive-device-",".7z")
  try {
   instrumentation.context.assets.open("plain-aes.7z").use{input->Files.newOutputStream(path).use{input.copyTo(it)}}
   val channel=FileChannel.open(path);SevenZGuard.header(channel)
   SevenZFile.builder().setReadBudget(Budget(ArchiveLimits(),null).codecOperation()).setSeekableByteChannel(channel).setPassword("FixtureOnly".toCharArray()).setMaxMemoryLimitKiB(32768).setTryToRecoverBrokenArchives(false).get().use { archive ->
    SevenZGuard.graph(archive,11,ArchiveLimits(),Files.size(path))
    archive.getInputStream(archive.entries.first()).use { assertEquals("archive fixture: café 雪\n",String(it.readBytes())) }
   }
   val out=java.io.ByteArrayOutputStream()
   XZOutputStream(out,LZMA2Options(1)).use{it.write(byteArrayOf(1,2,3))}
   assertTrue(XZInputStream(out.toByteArray().inputStream(),32768).use{it.readBytes()}.contentEquals(byteArrayOf(1,2,3)))
   assertEquals(providers,Security.getProviders().map{it.name})
  }finally{Files.deleteIfExists(path)}
 }
 fun testExplicitWorkspaceWithActualAndroidLocalEvidence()=runBlocking<Unit> {
  val providers=Security.getProviders().map{it.name}
  val root=Files.createTempDirectory(instrumentation.targetContext.cacheDir.toPath(),"archive-workspace-device-")
  try {
   val cache=Files.createDirectory(root.resolve("owned"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
   val path=Files.write(root.resolve("input"),"actual Android bytes".toByteArray())
   val base:FileWorkspace=BackendFileWorkspace(BackendRegistry(listOf(LocalStorageBackend())))
   val location=Location.Local(AbsolutePath(path.toString()))
   val observed=(base.inspect(location) as Outcome.Success).value
   ArchiveCreator(base,cache).create(listOf(CreationSource("dir/.café 雪",SourceObject(location,observed.evidence))),ArchiveFormat.ZIP,"created.zip",ArchiveConsent.EXPLICIT_STAGING).use { output ->
    val source=output.source()
    ArchiveService(base,cache).open(source.location,source.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING).use { session ->
     val w=session.workspace();val rows=mutableListOf<DirectoryEntry>()
     assertTrue(w.list(w.root){if(it is ListingEvent.Entries)rows.addAll(it.entries)} is Outcome.Success)
     assertTrue(rows.single().metadata.type is Metadata.Synthetic)
     val directory=rows.single().location;rows.clear()
     assertTrue(w.list(directory){if(it is ListingEvent.Entries)rows.addAll(it.entries)} is Outcome.Success)
     val member=rows.single();assertEquals(".café 雪",member.rawName);assertNull(member.evidence.objectToken)
     val reader=(w.openRead(member.location,member.evidence,7) as Outcome.Success).value
     reader.use {val buffer=ByteArray(64);val n=it.read(buffer);assertEquals("Android bytes",String(buffer,0,n));assertEquals(-1,it.read(buffer))}
    }
   }
   assertEquals(providers,Security.getProviders().map{it.name})
  }finally{Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
 }

 fun testStrictEncodedAndHiddenHeaderBudgetPath() {
  val providers=Security.getProviders().map{it.name}
  for(name in listOf("encoded.7z","hidden-aes.7z")) {
   val path=Files.createTempFile(instrumentation.targetContext.cacheDir.toPath(),"full-header-",".7z")
   try {
    instrumentation.context.assets.open(name).use{input->Files.newOutputStream(path).use{input.copyTo(it)}}
    val channel=FileChannel.open(path);SevenZGuard.header(channel,allowEncoded=true)
    val view=Budget(ArchiveLimits(),null).codecOperation()
    SevenZFile.builder().setReadBudget(view).setSeekableByteChannel(channel).setPassword(if(name=="hidden-aes.7z")"FixtureOnly".toCharArray()else null as CharArray?).setMaxMemoryLimitKiB(32768).get().use { archive ->
     archive.getInputStream(archive.entries.first()).use{assertEquals("archive fixture: café 雪\n",String(it.readBytes()))}
    }
    assertEquals(0L,view.memoryReserved)
   }finally{Files.deleteIfExists(path)}
  }
  assertEquals(providers,Security.getProviders().map{it.name})
 }

 fun testActualAndroidOwnedExtractionTreeAndBoundCopyPreparation()=runBlocking<Unit> {
  val providers=Security.getProviders().map{it.name}
  val root=Files.createTempDirectory(instrumentation.targetContext.cacheDir.toPath(),"archive-tree-device-")
  try {
   val cache=Files.createDirectory(root.resolve("owned"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
   val destination=Files.createDirectory(root.resolve("chosen"))
   val input=Files.write(root.resolve("input"),"Android tree café 雪".toByteArray())
   val workspace:FileWorkspace=BackendFileWorkspace(BackendRegistry(listOf(LocalStorageBackend())))
   suspend fun observed(path:java.nio.file.Path)=(workspace.inspect(Location.Local(AbsolutePath(path.toString()))) as Outcome.Success).value
   val source=observed(input);val parent=observed(destination)
   val binding=DirectoryBinding(DirectoryIdentity(parent.location,parent.evidence.objectToken!!))
   val service=ArchiveService(workspace,cache)
   ArchiveCreator(workspace,cache).create(listOf(CreationSource("dir/.café 雪",SourceObject(source.location,source.evidence))),ArchiveFormat.ZIP,"created.zip",ArchiveConsent.EXPLICIT_STAGING).use{archive->
    val opened=archive.source()
    service.open(opened.location,opened.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING).use{session->
     session.extractAll("new-output",consent=ArchiveConsent.EXPLICIT_STAGING).use{tree->
      val staged=tree.source();val entry=(workspace.inspect(staged.location) as Outcome.Success).value
      assertEquals(EntryType.DIRECTORY,entry.metadata.type.valueOrNull());assertNotNull(staged.expected.objectToken);assertNotNull(staged.expected.revisionToken)
      val file=Location.Local(AbsolutePath((staged.location as Location.Local).navigationPath.value+"/dir/.café 雪"))
      val current=(workspace.inspect(file) as Outcome.Success).value
      (workspace.openRead(file,current.evidence,0) as Outcome.Success).value.use{reader->
       val b=ByteArray(128);val n=reader.read(b);assertEquals("Android tree café 雪",String(b,0,n));assertEquals(-1,reader.read(b))
      }
      val request=tree.prepareCopy(parent.location,binding)
      assertEquals(listOf(staged),request.sources);assertEquals(binding,request.expectedDestinationDirectory)
      assertEquals(CopyVerification.SHA256_READ_BACK,request.options.copyVerification)
      assertFalse(Files.exists(destination.resolve("new-output")))
      assertEquals(64,tree.report.entries.single{!it.directory}.sha256!!.length)
     }
     assertTrue(service.retainedCleanupFailures().isEmpty());assertEquals(0,PrivateTreeDescriptors.count())
    }
   }
   assertEquals(0L,Files.list(cache).use{it.count()});assertEquals(providers,Security.getProviders().map{it.name})
  }finally{Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
 }

}
