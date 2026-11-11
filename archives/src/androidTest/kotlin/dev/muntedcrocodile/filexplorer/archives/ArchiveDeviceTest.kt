package dev.muntedcrocodile.filexplorer.archives

import android.test.InstrumentationTestCase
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
   SevenZFile.builder().setSeekableByteChannel(channel).setPassword("FixtureOnly".toCharArray()).setMaxMemoryLimitKiB(32768).setTryToRecoverBrokenArchives(false).get().use { archive ->
    SevenZGuard.graph(archive,11,ArchiveLimits(),Files.size(path))
    archive.getInputStream(archive.entries.first()).use { assertEquals("archive fixture: café 雪\n",String(it.readBytes())) }
   }
   val out=java.io.ByteArrayOutputStream()
   XZOutputStream(out,LZMA2Options(1)).use{it.write(byteArrayOf(1,2,3))}
   assertTrue(XZInputStream(out.toByteArray().inputStream(),32768).use{it.readBytes()}.contentEquals(byteArrayOf(1,2,3)))
   assertEquals(providers,Security.getProviders().map{it.name})
  }finally{Files.deleteIfExists(path)}
 }
}
