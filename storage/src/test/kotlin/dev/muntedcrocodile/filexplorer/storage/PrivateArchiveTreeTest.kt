package dev.muntedcrocodile.filexplorer.storage
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
class PrivateArchiveTreeTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.message)}
 private suspend fun fixture(action:suspend(PrivateArchiveTreeNamespace,PrivateIoMember,Path,PrivateIoGate)->Unit){
  val root=Files.createTempDirectory("archive-tree-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(root){}
  val lock=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){};val actual=Any();val context=gate.initializeEvidence{}
  val ns=PrivateArchiveTreeNamespace.open(member,member.bindStore(lock,actual),actual,context){}
  try{action(ns,member,root,gate)}finally{
   gate.closeAndJoin().ok()
   // Controlled fixture teardown only. No production recursive cleanup authority.
   Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::delete)}
  }
 }
 private fun limits(entries:Int=10000,depth:Int=256)=PrivateArchiveTreeBounds(entries,depth,2560000,100000,System.nanoTime()+60000000000L)
 @Test fun tenThousandActualFilesUseSequentialDescriptorsAndIndependentInodeGuard()=runBlocking{fixture{ns,member,path,gate->
  var retained:PrivateArchiveTreeProducer?=null;val p=ns.begin("tree",limits()){retained=it};assertSame(p,retained)
  repeat(10000){i->
   var writer:PrivateArchiveTreeWriter?=null
   val w=p.file(p.root,"f$i",1){writer=it};assertSame(w,writer);w.write(byteArrayOf((i%127).toByte()))
   val f=w.sealAndClose{};assertEquals(1L,f.sizeBytes);assertEquals("f$i",f.rawName);w.closeAndJoin().ok()
   assertTrue(gate.snapshot().ownedResources<10)
  }
  assertEquals(10000,p.files().size);assertArrayEquals(byteArrayOf((9999%127).toByte()),Files.readAllBytes(path.resolve("tree/f9999")))
  val manifest=p.sealManifest{}.ok();assertEquals(10001,manifest.entries.size)
  assertEquals(64,manifest.sha256.length)
  Files.createLink(path.resolve("alias"),path.resolve("tree/f9999"))
  var failed:PrivateIoFileOpening?=null
  try{member.claimFile("alias",PrivateIoFilePurpose.SNAPSHOT_READ){failed=it};fail()}catch(e:StorageFailure){assertEquals(FailureCode.DENIED,e.failure.code)}
  failed!!.close().ok();p.freezeAndJoin().ok()
 }}
 @Test fun deepIssuedDirectoriesDoNotAccumulateDescriptorsAndNamesCannotEscape()=runBlocking{fixture{ns,_,path,gate->
  val p=ns.begin("tree",limits()){ };var d=p.root
  repeat(128){d=p.directory(d,"d$it"){};assertTrue(gate.snapshot().ownedResources<10)}
  for(name in listOf("..","/outside","a/b","a\\b")){try{p.file(d,name,1){};fail()}catch(_:IllegalArgumentException){}catch(_:StorageFailure){}}
  // Invalid caller input may poison this producer, never create an escape or a successful output.
  assertFalse(Files.exists(path.resolve("outside")));p.freezeAndJoin().ok()
 }}
 @Test fun preexistingRootIsNeverAdoptedAndForeignTokenNeverCreates()=runBlocking{fixture{ns,_,path,_->
  Files.createDirectory(path.resolve("tree"));Files.write(path.resolve("tree/keep"),byteArrayOf(9))
  var p:PrivateArchiveTreeProducer?=null
  try{ns.begin("tree",limits()){p=it};fail()}catch(_:StorageFailure){}
  assertEquals(PrivateArchiveTreeState.UNKNOWN,p!!.state());assertArrayEquals(byteArrayOf(9),Files.readAllBytes(path.resolve("tree/keep")))
  p!!.freezeAndJoin().ok()
 }}
 @Test fun actualCancelledWriterRemainsUnknownAndClosesOriginalResource()=runBlocking{fixture{ns,_,path,_->
  val p=ns.begin("tree",limits()){};val w=p.file(p.root,"partial",10){};w.write(byteArrayOf(1,2));w.abort();w.closeAndJoin().ok()
  assertEquals(PrivateArchiveTreeState.UNKNOWN,p.state());assertArrayEquals(byteArrayOf(1,2),Files.readAllBytes(path.resolve("tree/partial")))
  try{p.file(p.root,"late",1){};fail()}catch(_:IllegalStateException){}
  p.freezeAndJoin().ok()
 }}
 @Test fun actualSealCallbackAndForeignDirectoryTokenCannotRetireOrCreate()=runBlocking{fixture{ns,_,_,_->
  val p=ns.begin("tree",limits()){}
  val foreign=PrivateArchiveTreeDirectory(p,0,"tree",0,p.root.creationFacts)
  try{p.file(foreign,"foreign",1){};fail()}catch(_:IllegalArgumentException){}
  val w=p.file(p.root,"actual",1){};w.write(byteArrayOf(7))
  w.sealAndClose{runBlocking{
   assertTrue(p.freezeAndJoin() is Outcome.Failed)
   assertTrue(withContext(Dispatchers.IO){w.closeAndJoin()} is Outcome.Failed)
  }}
  assertTrue(w.snapshot().sealedAndClosed);assertTrue(w.snapshot().closeConfirmed)
  assertEquals(1,p.snapshot().sealedFiles);p.freezeAndJoin().ok()
 }}
 @Test fun blockedActualSealHasResponsiveFactsAndAbortWithoutConcurrentRawClose()=runBlocking{fixture{ns,_,_,_->
  val p=ns.begin("tree",limits()){};val w=p.file(p.root,"actual",1){};w.write(byteArrayOf(7))
  val entered=CountDownLatch(1);val release=CountDownLatch(1)
  val sealing=async(Dispatchers.IO){try{w.sealAndClose{entered.countDown();check(release.await(5,TimeUnit.SECONDS))};false}catch(_:Exception){true}}
  try{
   assertTrue(entered.await(5,TimeUnit.SECONDS))
   assertTrue(w.snapshot().acquisitionDelivered);assertFalse(w.snapshot().closeConfirmed)
   w.abort();assertEquals(PrivateArchiveTreeState.UNKNOWN,p.snapshot().state)
   assertTrue(p.freezeAndJoin() is Outcome.Failed);assertFalse(w.snapshot().closeConfirmed)
   release.countDown();assertTrue(sealing.await());w.closeAndJoin().ok();assertTrue(w.snapshot().closeConfirmed)
   assertFalse(w.snapshot().sealedAndClosed);p.freezeAndJoin().ok()
  }finally{release.countDown()}
 }}
 @Test fun finalManifestHasExactNamesRealDirectorySizeAndRejectsFurtherCreation()=runBlocking{fixture{ns,_,path,gate->
  val p=ns.begin("tree",limits()){};val d=p.directory(p.root,"界"){}
  val w=p.file(d,".hidden",3){};w.write(byteArrayOf(1,2,3));val f=w.sealAndClose{}
  var charged=0L;val manifest=p.sealManifest{charged+=it}.ok()
  assertTrue(charged>0);assertEquals(PrivateArchiveTreeState.SEALED,p.state())
  assertEquals(listOf("tree","界",".hidden"),manifest.entries.map{it.rawName})
  assertEquals(listOf(-1,0,1),manifest.entries.map{it.parentIndex});assertEquals(f.sha256,manifest.entries.last().sha256)
  assertEquals((Files.getAttribute(path.resolve("tree"),"unix:size") as Number).toLong(),manifest.entries.first().nativeStat[6])
  assertNotEquals(3L,manifest.entries.first().nativeStat[6])
  try{p.file(p.root,"late",1){};fail()}catch(_:IllegalStateException){}
  try{(manifest.entries as MutableList).clear();fail()}catch(_:UnsupportedOperationException){}
  gate.closeAndJoin().ok()
 }}
 @Test fun finalManifestRejectsUnexpectedNodesAndChangedOrAliasedFilesWithoutAdoption()=runBlocking{
  for(kind in listOf("extra","changed","alias","link"))fixture{ns,_,path,_->
   val p=ns.begin("tree",limits()){};val w=p.file(p.root,"file",1){};w.write(byteArrayOf(7));w.sealAndClose{}
   when(kind){
    "extra"->Files.write(path.resolve("tree/extra"),byteArrayOf(9))
    "changed"->Files.write(path.resolve("tree/file"),byteArrayOf(8))
    "alias"->Files.createLink(path.resolve("alias"),path.resolve("tree/file"))
    "link"->{Files.delete(path.resolve("tree/file"));Files.createSymbolicLink(path.resolve("tree/file"),Path.of("../owner.lock"))}
   }
   assertTrue(kind,p.sealManifest{} is Outcome.Failed);assertEquals(PrivateArchiveTreeState.UNKNOWN,p.state())
   assertTrue(p.sealManifest{fail("Uncertain manifest retried")} is Outcome.Failed)
   p.freezeAndJoin().ok()
  }
 }
 @Test fun cancelledManifestLedgerPreservesOriginalAndNeverRetriesFrozenWork()=runBlocking{fixture{ns,_,_,_->
  val p=ns.begin("tree",limits()){};val cancel=java.util.concurrent.CancellationException("Original manifest ledger")
  var calls=0
  try{p.sealManifest{if(++calls==3)throw cancel};fail()}catch(actual:java.util.concurrent.CancellationException){assertSame(cancel,actual)}
  assertEquals(PrivateArchiveTreeState.UNKNOWN,p.state())
  assertTrue(p.sealManifest{fail("Manifest work reset")} is Outcome.Failed);p.freezeAndJoin().ok()
 }}
}
