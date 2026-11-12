package dev.muntedcrocodile.filexplorer.editor
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.*
import java.util.concurrent.TimeUnit

/** Separate-process probes catch the POSIX close-another-descriptor lock-release bug. */
class DraftStoreDuplicateOpeningTest {
 private class Io:DraftOpeningIo{val owners=mutableListOf<FileChannel>();override fun owner(path:Path)=super.owner(path).also{owners+=it}}
 private fun blocked(root:Path):Boolean {
  val code="import fcntl,sys\nf=open(sys.argv[1], 'r+b')\ntry:\n fcntl.lockf(f, fcntl.LOCK_EX|fcntl.LOCK_NB)\nexcept BlockingIOError:\n sys.exit(23)\nsys.exit(0)\n"
  val p=ProcessBuilder("/usr/bin/python3","-c",code,root.resolve("owner.lock").toString()).start()
  try{check(p.waitFor(5,TimeUnit.SECONDS));return p.exitValue()==23}finally{if(p.isAlive){p.destroyForcibly();check(p.waitFor(5,TimeUnit.SECONDS))}}
 }
 @Test fun refusedSameRootAndAncestorAliasOpenNoDescriptorAndDoNotReleaseOriginalKernelLock()=runBlocking {
  val root=Files.createTempDirectory("private-draft-duplicate-");val actual=root.resolve("actual");Files.createDirectory(actual)
  val state=actual.resolve("drafts");val alias=root.resolve("alias");Files.createSymbolicLink(alias,actual)
  val firstIo=Io();var first:DraftStoreOpening?=null;val store=FileDraftStore.openOwned(state,Dispatchers.IO,firstIo){first=it}
  try{assertTrue(blocked(state));assertTrue(first!!.snapshot().processMembershipHeld)
   for(path in listOf(state,alias.resolve("drafts"))){val duplicateIo=Io();var duplicate:DraftStoreOpening?=null
    try{FileDraftStore.openOwned(path,Dispatchers.IO,duplicateIo){duplicate=it};fail("Duplicate accepted")}catch(error:EditorFailure){assertEquals(FailureCode.CONFLICT,error.failure.code)}
    assertTrue(duplicateIo.owners.isEmpty());assertFalse(duplicate!!.snapshot().ownerChannelRetained);assertFalse(duplicate!!.snapshot().processMembershipHeld);assertTrue(blocked(state))
   }
   store.close();assertFalse(first!!.snapshot().processMembershipHeld);assertFalse(blocked(state))
   val fresh=FileDraftStore(state);fresh.close()
  }finally{store.close();root.toFile().deleteRecursively()}
 }
 @Test fun unmanagedJvmOverlapRetainsRefusedActualDescriptorInsteadOfDroppingOtherLock()=runBlocking {
  val root=Files.createTempDirectory("private-draft-unmanaged-");val state=Files.createDirectory(root.resolve("drafts"));val other=FileChannel.open(state.resolve("owner.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE);val lock=other.lock()
  val io=Io();var opening:DraftStoreOpening?=null
  try{try{FileDraftStore.openOwned(state,Dispatchers.IO,io){opening=it};fail("Unmanaged overlap accepted")}catch(error:OverlappingFileLockException){assertSame(opening,retainedDraftStoreOpening(error))}
   assertTrue(io.owners.single().isOpen);assertTrue(lock.isValid);assertTrue(blocked(state));assertTrue(opening!!.snapshot().processMembershipHeld)
   repeat(2){assertTrue(opening!!.closeAndJoin() is Outcome.Failed)};assertTrue(io.owners.single().isOpen);assertTrue(blocked(state))
  }finally{lock.release();other.close();io.owners.forEach{it.close()};root.toFile().deleteRecursively()}
 }
}
