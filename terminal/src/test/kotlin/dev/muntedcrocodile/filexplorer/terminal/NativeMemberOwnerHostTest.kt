package dev.muntedcrocodile.filexplorer.terminal

import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors

/** Actual Kotlin owner/JNI/source-built host zsh + Native journals/data. Test-only
 * isolated negative mode registries do not assert production process exclusion.
 * Exact child fixture cleanup never authorizes production close/escaped-work disposal. */
class NativeMemberOwnerHostTest {
 private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
 private inner class Fixture {
  val path=Files.createTempDirectory("member-owner-家🙂-");val gate=PrivateIoGate.open{};val member=gate.enrollRoot(path){}
  val rootStore=Any();val rootLock=member.claimFile("root-owner",PrivateIoFilePurpose.OWNER_LOCK){}
  val binding=member.bindStore(rootLock,rootStore)
  val executor=Executors.newSingleThreadExecutor();val ui=executor.asCoroutineDispatcher();val scope=CoroutineScope(SupervisorJob()+ui)
  val context=object:ContextWrapper(null){
   override fun getFilesDir():File=error("No legacy HOME getter/FS allowed")
   override fun getNoBackupFilesDir():File=error("No legacy noBackup getter/FS allowed")
   override fun getApplicationInfo()=ApplicationInfo().also{it.nativeLibraryDir=File(System.getProperty("filexplorer.host.fixture"),"installed-lib").path}
  }
  val owner=PackagedTerminalOwner(context,ui,scope,hostFixtureExecutable={File(context.applicationInfo.nativeLibraryDir,"libfilexplorer_zsh.so")},
   hostMemberStoreOpenings=TerminalMemberStoreOpening(TerminalStoreModes()) to TerminalMemberStoreOpening(TerminalStoreModes()))
  val custody=HostPtyFixtureCustody(owner);var opening:TerminalPrivateStoreOpening?=null
  suspend fun bind(){owner.bindMemberStores(gate,member,binding,rootStore,path){check(opening==null);opening=it}}
  suspend fun close(){
   custody.close();scope.cancel();scope.coroutineContext[Job]!!.join();ui.close();executor.shutdownNow()
   // Fixture-owned exact physical closure, not logical session/store disposal.
   gate.closeAndJoin().ok();path.toFile().deleteRecursively()
  }
 }
 private suspend fun until(predicate:suspend()->Boolean)=withTimeout(8000){while(!predicate())delay(4)}
 private suspend fun Fixture.line(id:SessionId,text:String)=until{withContext(ui){owner.engine(id)!!.emulator.screen.screen.transcriptText.lineSequence().any{it==text||text.startsWith("READ:")&&it.startsWith(text)}}}
 private suspend fun Fixture.input(lease:SessionLease,text:String){
  val writer=owner.registerWriter(lease,InputOrigin.KEY).ok();val intent=owner.beginInput(writer).ok();val ticket=owner.enqueueInput(intent,text.toByteArray()).ok()
  assertEquals(InputWriteOutcome.Written,owner.flush(ticket));owner.releaseWriter(writer).ok()
 }
 @Test fun actualSameShellPendingCdPreservesStateAndBuiltinReadThroughNativeStores()=runBlocking<Unit>{
  assumeTrue(System.getProperty("filexplorer.host.owner")=="true")
  val f=Fixture()
  try{
   f.bind();assertEquals("OPEN",f.opening!!.snapshot().phase)
   assertTrue(f.owner.inspectRecovery() is TerminalRecoveryState.Ready)
   val cwd=Files.createDirectory(f.path.resolve("cwd-家🙂\nstart"));val target=Files.createDirectory(f.path.resolve("target-🙂\nend"))
   val lease=f.owner.openLease(ShellBinding.Local(Location.Local(AbsolutePath(cwd.toString()))),TerminalSize(80,24,0,0)).ok()
   f.custody.capture();val session=f.owner.session(lease).ok()
   f.input(lease,"FX_MEMBER=alive; print -r -- MEMBER_READY; IFS= read -r value; print -r -- READ:\$value\r")
   f.line(session.id,"MEMBER_READY")
   val initial=f.owner.latest(lease).ok()
   val request=DirectoryRequestFacts(NavigationRequestId("native-member-cd"),f.owner.nextNativeId(lease).ok(),initial.at,initial.address as AddressEvidence.Known,AbsolutePath(target.toString()))
   val op=f.owner.enqueue(lease,request).ok();assertFalse(f.owner.resolve(op).ok() is DirectoryStatus.Final)
   f.input(lease,"literal bytes\r");f.line(session.id,"READ:literal bytes")
   until{f.owner.resolve(op).ok() is DirectoryStatus.Final}
   val final=f.owner.resolve(op).ok() as DirectoryStatus.Final;assertEquals(DirectoryEffect.APPLIED,final.facts.effect)
   f.input(lease,"print -r -- KEEP:\$FX_MEMBER; print -r -- HOME:\$HOME\r")
   f.line(session.id,"KEEP:alive");f.line(session.id,"HOME:${f.path.resolve("terminal-home")}")
   assertTrue(Files.exists(f.path.resolve("terminal-owner/owner-v1.bin")))
   assertEquals(SelectedTerminfo.COMPILED,SelectedTerminfo.sha(Files.readAllBytes(f.path.resolve("terminal-terminfo/${SelectedTerminfo.GENERATION}/x/xterm-256color"))))
   f.owner.consume(final.receipt).ok();until{f.owner.recoveryMetadata().any{it.kind=="CD_REQUEST"&&it.consumed}}
   f.input(lease,"exit\r");until{f.owner.retainedSessions().any{it.first==session.id&&it.second is ShellSessionState.Exited}}
   f.owner.release(lease).ok();assertTrue(f.owner.shutdownDisposition() is ReleaseDisposition.Held)
   held+=f.opening!! // escaped-work metadata not cleared to force a success
  }finally{f.close()}
 }
 @Test fun untouchedNativeOwnerCanCloseActualEmptyStoresWithoutLegacyGetters()=runBlocking<Unit>{
  val f=Fixture()
  try{
   f.bind();assertTrue(f.owner.inspectRecovery() is TerminalRecoveryState.Ready)
   assertEquals(ReleaseDisposition.ClosedReaped,f.owner.shutdownDisposition())
   assertEquals("CLOSED",f.opening!!.snapshot().phase)
  }finally{f.close()}
 }
 @Test fun actualCapturedCancellationBeforeValidationHasTypedUntouchedRetirementWithoutFallback()=runBlocking<Unit>{
  val f=Fixture();val original=CancellationException("Before terminal member validation")
  try{
   var opening:TerminalPrivateStoreOpening?=null
   try{f.owner.bindMemberStores(f.gate,f.member,f.binding,f.rootStore,f.path){actual->opening=actual;assertTrue(hasTerminalRetirementDependencyOnCurrentThread());assertTrue(runBlocking(NonCancellable){f.owner.shutdownDisposition()} is ReleaseDisposition.Held)
    try{runBlocking(NonCancellable){f.owner.bindMemberStores(f.gate,f.member,f.binding,f.rootStore,f.path){error("No recursive capture")}};fail("Recursive opening")}
    catch(_:IllegalStateException){}
    throw original};fail()}
   catch(actual:CancellationException){assertTrue(generateSequence<Throwable>(actual){it.cause}.any{it===original})}
   assertEquals("CAPTURED",opening!!.snapshot().phase)
   assertTrue(f.owner.inspectRecovery() is TerminalRecoveryState.Blocked)
   assertFalse(Files.exists(f.path.resolve("terminal-owner.native-lock")))
   assertEquals(ReleaseDisposition.ClosedReaped,f.owner.shutdownDisposition())
   assertEquals("CLOSED",opening.snapshot().phase)
  }finally{f.close()}
 }
 @Test fun unboundProductionOwnerRefusesBeforeAnyLegacyContextFilesystemGetter()=runBlocking<Unit>{
  val f=Fixture()
  try{
   val deniedContext=object:ContextWrapper(null){
    override fun getFilesDir():File=error("No legacy files getter")
    override fun getNoBackupFilesDir():File=error("No legacy noBackup getter")
    override fun getApplicationInfo():ApplicationInfo=error("No executable getter before Native binding")
   }
   val actual=PackagedTerminalOwner(deniedContext,f.ui,f.scope)
   assertTrue(actual.inspectRecovery() is TerminalRecoveryState.Blocked)
   assertTrue(actual.openLease(ShellBinding.Local(Location.Local(AbsolutePath(f.path.toString()))),TerminalSize(80,24,0,0)) is Outcome.Failed)
   assertTrue(actual.retainedSessions().isEmpty())
  }finally{f.close()}
 }
 companion object{private val held=mutableListOf<Any>()}
}
