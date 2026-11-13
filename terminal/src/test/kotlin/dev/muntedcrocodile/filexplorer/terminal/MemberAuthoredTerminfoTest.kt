package dev.muntedcrocodile.filexplorer.terminal

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Selected source-built authored data + actual native private controls. No
 * executable/process/session adoption, Android execution or full xterm claim. */
class MemberAuthoredTerminfoTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
 private fun selected():Map<String,ByteArray>{
  val source=Path.of(System.getProperty("filexplorer.host.fixture")).resolve("assets/filexplorer-shell/terminfo")
  assumeTrue("Prepare exact selected source-built interop assets",Files.isRegularFile(source.resolve("manifest.txt")))
  return listOf("manifest.txt","x/xterm-256color").associateWith{Files.readAllBytes(source.resolve(it))}.also{SelectedTerminfo.validate(it.getValue("manifest.txt"),it.getValue("x/xterm-256color"))}
 }
 private inner class Fixture{
  val path=Files.createTempDirectory("native-terminfo-家🙂-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(path){}
  val modes=TerminalStoreModes();val opening=TerminalMemberStoreOpening(modes)
  suspend fun teardown(){gate.closeAndJoin().ok();path.toFile().deleteRecursively()}
 }
 @Test fun exactAuthoredBytesIndexAndUnicodeDataRootRemainStableAcrossPrepareAndReopen()=runBlocking<Unit>{
  val assets=selected();val f=Fixture();val actual=MemberAuthoredTerminfo.openOwned(f.member,f.path,{assets.getValue(it).inputStream()},f.opening){}
  try{
   f.gate.validateStoreBinding(actual.binding,actual)
   val root=actual.prepare();val retained=f.gate.snapshot().ownedResources
   repeat(20){assertEquals(root,actual.prepare());assertEquals(retained,f.gate.snapshot().ownedResources)}
   assertArrayEquals(assets.getValue("x/xterm-256color"),Files.readAllBytes(root.resolve("x/xterm-256color")))
   assertEquals(SelectedTerminfo.COMPILED,SelectedTerminfo.sha(Files.readAllBytes(root.resolve("x/xterm-256color"))))
   assertEquals(setOf("index",SelectedTerminfo.GENERATION),Files.list(root.parent).use{it.map{p->p.fileName.toString()}.toList().toSet()})
   actual.close()
   val again=MemberAuthoredTerminfo.openOwned(f.member,f.path,{assets.getValue(it).inputStream()},TerminalMemberStoreOpening(f.modes)){}
   try{assertEquals(root,again.prepare())}finally{again.close()}
  }finally{actual.close();f.teardown()}
 }
 @Test fun committedCorruptionAndAssetCloseUncertaintyNeverResetOrReleaseOriginalOwner()=runBlocking<Unit>{
  val assets=selected();val f=Fixture();val actual=MemberAuthoredTerminfo.openOwned(f.member,f.path,{assets.getValue(it).inputStream()},f.opening){}
  try{
   val path=actual.prepare().resolve("x/xterm-256color")
   Files.write(path,Files.readAllBytes(path).also{it[10]=(it[10].toInt()xor 1).toByte()})
   val corrupt=Files.readAllBytes(path)
   try{actual.prepare();fail()}catch(_:IllegalStateException){}
   assertArrayEquals(corrupt,Files.readAllBytes(path));assertTrue(f.opening.snapshot().ownerRetained)
   try{actual.close();fail()}catch(_:IOException){};held+=actual
  }finally{f.teardown()}
  val g=Fixture();var closes=0
  val stream=object:ByteArrayInputStream(assets.getValue("manifest.txt")){
   override fun close(){super.close();closes++;throw IOException("After actual asset close")}
  }
  val uncertain=MemberAuthoredTerminfo.openOwned(g.member,g.path,{stream},g.opening){}
  try{
   try{uncertain.prepare();fail()}catch(_:IOException){}
   repeat(2){try{uncertain.close();fail()}catch(_:IOException){}}
   assertEquals(1,closes);assertEquals(1,g.opening.snapshot().uncertainResources);assertTrue(g.opening.snapshot().ownerRetained);held+=uncertain
  }finally{g.teardown()}
 }
 @Test fun invalidRepresentationRefusesBeforeNativeOrAssetEffectsAndOriginalCallbackCancelsUntouched()=runBlocking<Unit>{
  val f=Fixture();var assets=0;val original=CancellationException("Before selected data FS")
  try{
   val untouched=TerminalMemberStoreOpening(f.modes)
   try{MemberAuthoredTerminfo.openOwned(f.member,f.path,{error("No assets")},untouched){throw original};fail()}catch(actual:CancellationException){assertSame(original,actual)}
   untouched.closeAndJoin().ok()
   for(value in listOf("bad:root","bad\nroot","bad\troot")){
    val opening=TerminalMemberStoreOpening(TerminalStoreModes())
    try{MemberAuthoredTerminfo.openOwned(f.member,f.path.resolve(value),{assets++;error("No assets")},opening){};fail()}catch(_:IllegalStateException){}
    assertFalse(opening.snapshot().ownerRetained);assertEquals(0,opening.snapshot().resources)
   }
   assertEquals(0,assets);assertFalse(Files.exists(f.path.resolve("terminal-terminfo.native-lock")))
  }finally{f.teardown()}
 }
 companion object{private val held=mutableListOf<Any>()}
}
