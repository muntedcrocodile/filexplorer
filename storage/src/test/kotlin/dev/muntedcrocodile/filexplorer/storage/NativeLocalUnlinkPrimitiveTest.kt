package dev.muntedcrocodile.filexplorer.storage

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/** Actual isolated Linux JNI effects, not a job/catalog/namespace authority test
 * or Android proof. Only this fixture's temporary user directory is mutated. */
class NativeLocalUnlinkPrimitiveTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.message)}
 private class F(val root:Path,val gate:PrivateIoGate){
  val user=root.resolve("user");val resources=ArrayList<PrivateIoResource>()
  fun slot()=PrivateIoResource(gate).also{resources+=it;gate.reserve(it)}
  fun held(path:Path)=slot().also{nativeResult(NativePrivateIo.userMetadata0(it.token,privatePathBytes(path.toString())))}
  fun ordinary(resource:PrivateIoResource):Long=LongArray(3).also{nativeResult(NativePrivateIo.userFacts0(resource.token,it))}[1]
 }
 private fun fixture(action:(F)->Unit)=runBlocking{
  val root=Files.createTempDirectory("native-unlink-");Files.createDirectory(root.resolve("user"));Files.createDirectory(root.resolve("private"))
  val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root.resolve("private")){}
  member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){}
  val f=F(root,gate)
  try{action(f)}finally{
   for(resource in f.resources.asReversed())resource.closeNow().ok()
   gate.closeAndJoin().ok()
   Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::delete)}
  }
 }
 @Test fun actualHeldFileUnlinkSyncAndOnceCloseLeaveNoNamespaceEntry()=fixture{f->
  val path=f.user.resolve("stage");Files.write(path,byteArrayOf(1,2,3))
  val parent=f.held(f.user);val leaf=f.held(path)
  nativeResult(NativePrivateIo.userUnlinkFile0(parent.token,leaf.token,privateComponentBytes("stage")))
  assertFalse(Files.exists(path));assertEquals(0L,leaf.stat(true).values[3]);assertEquals(1L,f.ordinary(parent));assertEquals(0L,f.ordinary(leaf))
  assertNotEquals(0,NativePrivateIo.userUnlinkFile0(parent.token,leaf.token,privateComponentBytes("stage")))
  assertEquals(1L,f.ordinary(parent)) // No pathname retry/no-op upgrade or second ordinary open.
 }
 @Test fun changedLeafRefusesBeforeOrdinaryDirectoryAcquisition()=fixture{f->
  val path=f.user.resolve("stage");Files.write(path,byteArrayOf(1));val parent=f.held(f.user);val leaf=f.held(path)
  Files.move(path,f.user.resolve("original"));Files.write(path,byteArrayOf(2))
  assertEquals(116,NativePrivateIo.userUnlinkFile0(parent.token,leaf.token,privateComponentBytes("stage")))
  assertEquals(0L,f.ordinary(parent));assertArrayEquals(byteArrayOf(2),Files.readAllBytes(path));assertArrayEquals(byteArrayOf(1),Files.readAllBytes(f.user.resolve("original")))
 }
 @Test fun hardlinkAndSymbolicLinkNeverBecomeRegularFileCleanup()=fixture{f->
  val path=f.user.resolve("stage");Files.write(path,byteArrayOf(1));Files.createLink(f.user.resolve("alias"),path)
  val parent=f.held(f.user);val leaf=f.held(path)
  assertNotEquals(0,NativePrivateIo.userUnlinkFile0(parent.token,leaf.token,privateComponentBytes("stage")))
  assertEquals(0L,f.ordinary(parent));assertTrue(Files.exists(path));assertTrue(Files.exists(f.user.resolve("alias")))
  Files.createSymbolicLink(f.user.resolve("link"),Path.of("stage"))
  val nextParent=f.held(f.user);val link=f.held(f.user.resolve("link"))
  assertNotEquals(0,NativePrivateIo.userUnlinkFile0(nextParent.token,link.token,privateComponentBytes("link")))
  assertEquals(0L,f.ordinary(nextParent));assertTrue(Files.isSymbolicLink(f.user.resolve("link")))
 }
 @Test fun protectedOwnerAliasRefusesWithoutOrdinaryAcquisitionOrUnlink()=fixture{f->
  val alias=f.user.resolve("owner-alias");Files.createLink(alias,f.root.resolve("private/owner.lock"))
  val parent=f.held(f.user);val leaf=f.slot()
  assertEquals(13,NativePrivateIo.userMetadata0(leaf.token,privatePathBytes(alias.toString())))
  assertEquals(13,NativePrivateIo.userUnlinkFile0(parent.token,leaf.token,privateComponentBytes("owner-alias")))
  assertEquals(0L,f.ordinary(parent));assertEquals(0L,f.ordinary(leaf));assertTrue(Files.exists(alias));assertTrue(Files.exists(f.root.resolve("private/owner.lock")))
 }
}
