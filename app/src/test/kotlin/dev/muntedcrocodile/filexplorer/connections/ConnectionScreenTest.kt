package dev.muntedcrocodile.filexplorer.connections

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.runtime.*
import dev.muntedcrocodile.filexplorer.jobs.FileJobJournal
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.util.concurrent.LinkedBlockingQueue
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec

private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Unexpected ${failure.code}")}
class ConnectionScreenTest {
 private class Keys:CredentialKeys {
  val keys=mutableMapOf<String,SecretKey>();var acquisitions=0;var onCreate:(()->Unit)?=null
  override fun create(id:String):SecretKey{onCreate?.invoke();acquisitions++;return KeyGenerator.getInstance("AES").apply{init(256)}.generateKey().also{keys[id]=it}}
  override fun existing(id:String)=keys.getValue(id).also{acquisitions++}
 }
 private class Fixture {
  val parent=Files.createTempDirectory("connection-screen-");val user=Files.createDirectory(parent.resolve("user"));val root=parent.resolve("runtime");val keys=Keys();val disk=DiskBackend()
  var assemblyGate:(suspend(String)->Unit)?=null
  val owner=ApplicationRuntimeOwner(RuntimeAssembly({root},{listOf(disk)},{FileJobJournal(it.resolve("host"))},keys,checkpoint={assemblyGate?.invoke(it)}))
  val model=ConnectionScreenModel(owner)
  suspend fun screen()=model.prepare().ok()
  suspend fun done(id:ConnectionScreenHandle,action:ConnectionActionHandle)=withTimeout(5000){model.states.first{it[id]?.actions?.any{a->a.id==action&&!a.active}==true}.getValue(id).actions.single{it.id==action}}
  suspend fun profile(id:ConnectionScreenHandle):ConnectionAccountContext {
   val result=done(id,model.saveMetadata(id,ConnectionForm(protocol=RemoteProtocol.HTTPS_WEBDAV,host="example.invalid",port="443"),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok());assertEquals(ConnectionActionPhase.SUCCEEDED,result.phase);return result.resultingContext!!
  }
  suspend fun select(id:ConnectionScreenHandle,path:Path,kind:ConnectionImportKind=ConnectionImportKind.PRIVATE_KEY)=done(id,model.selectSource(id,disk.location(path),kind).ok()).selection!!
  suspend fun close(){model.shutdown();owner.shutdown();Files.walk(parent).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
 }
 private suspend fun fixture(block:suspend CoroutineScope.(Fixture)->Unit)=coroutineScope{val f=Fixture();try{withTimeout(20000){block(f)}}finally{f.close()}}
 private class Plain(val username:String,val password:CharArray,val domain:String,val key:ByteArray,val phrase:CharArray?):AutoCloseable{
  override fun close(){password.fill('\u0000');key.fill(0);phrase?.fill('\u0000')};override fun toString()="Plain([test secret redacted])"
 }
 /** Independent readback of the ACTUAL encrypted private journal with the explicitly injected
  * ephemeral host JCA key. No production codec/helper exposure or reflective private access. */
 private fun decrypt(f:Fixture):Plain {
  val stored=Files.readAllBytes(f.root.resolve("connections/profiles.bin"));val body=stored.copyOfRange(32,stored.size)
  val input=java.io.DataInputStream(body.inputStream())
  fun bytes():ByteArray=ByteArray(input.readInt()).also(input::readFully)
  fun text()=String(bytes(),Charsets.UTF_8)
  assertEquals(0x4658434e,input.readInt());assertEquals(1,input.readInt());text();val globalEnd=body.size-input.available();assertEquals(1,input.readInt());val begin=body.size-input.available()
  text();input.readLong();text();text();input.readInt();text();text();text();repeat(input.readInt()){text()};bytes();val metadataEnd=body.size-input.available();assertTrue(input.readBoolean());val alias=text();val nonce=bytes();val ciphertext=bytes()
  val cipher=Cipher.getInstance("AES/GCM/NoPadding");cipher.init(Cipher.DECRYPT_MODE,f.keys.keys.getValue(alias),GCMParameterSpec(128,nonce));cipher.updateAAD(body.copyOfRange(0,globalEnd)+body.copyOfRange(begin,metadataEnd));val clear=cipher.doFinal(ciphertext)
  try{
   val secret=java.io.DataInputStream(clear.inputStream())
   fun field()=ByteArray(secret.readInt()).also(secret::readFully)
   fun chars()=CharArray(secret.readInt()){secret.readChar()}
   val user=String(field(),Charsets.UTF_8);val pass=chars();val domain=String(field(),Charsets.UTF_8);val key=field();val phrase=if(secret.readBoolean())chars()else null;assertEquals(0,secret.available());return Plain(user,pass,domain,key,phrase)
  }finally{clear.fill(0)}
 }
 @Test fun requestedOnlyMetadataAndMemoryDefaultPerformNoAutomaticAuthOrCrypto()=runBlocking{fixture{f->
  assertEquals(RuntimePhase.CLOSED,f.owner.state.value.phase);assertFalse(Files.exists(f.root));val id=f.screen();assertTrue(f.model.states.value.getValue(id).profiles.isEmpty());assertEquals(0,f.keys.acquisitions);assertEquals(0,f.disk.inspections)
  val context=f.profile(id);val password="memory-only-sentinel".toCharArray();val action=f.model.replaceCredentials(id,context,"account",password).ok();val result=f.done(id,action)
  assertEquals(ConnectionActionPhase.SUCCEEDED,result.phase);assertFalse(f.model.states.value.getValue(id).profiles.single().remembered);assertEquals(0,f.keys.acquisitions);assertTrue(f.model.states.value.getValue(id).routes.isEmpty());assertArrayEquals("memory-only-sentinel".toCharArray(),password)
  val stored=String(Files.readAllBytes(f.root.resolve("connections/profiles.bin")),Charsets.ISO_8859_1);assertFalse(stored.contains("account"));assertFalse(stored.contains("sentinel"))
  f.owner.shutdown().ok();val fresh=f.screen();val connect=f.done(fresh,f.model.connect(fresh,result.resultingContext!!).ok());assertEquals(ConnectionActionPhase.FAILED,connect.phase);assertTrue(f.model.states.value.getValue(fresh).routes.isEmpty());assertEquals(0,f.keys.acquisitions)
 }}
 @Test fun frozenPasswordPersistsActualCiphertextAndCallerBufferIsNeverWiped()=runBlocking{fixture{f->
  val id=f.screen();val context=f.profile(id);val password="original-password-sentinel".toCharArray()
  val action=f.model.replaceCredentials(id,context,"private-account",password,remember=true).ok();password.fill('x');val result=f.done(id,action)
  assertEquals(ConnectionActionPhase.SUCCEEDED,result.phase);assertTrue(f.model.states.value.getValue(id).profiles.single().remembered)
  decrypt(f).use{assertEquals("private-account",it.username);assertArrayEquals("original-password-sentinel".toCharArray(),it.password)}
  assertTrue(password.all{it=='x'});val state=f.model.states.value.toString();assertFalse(state.contains("private-account"));assertFalse(state.contains("original-password-sentinel"))
  val disk=String(Files.readAllBytes(f.root.resolve("connections/profiles.bin")),Charsets.ISO_8859_1);assertFalse(disk.contains("private-account"));assertFalse(disk.contains("original-password-sentinel"))
 }}
 @Test fun staleContextAndInvalidPublicInputDoNotReplaceSecretsOrMintCurrentRevision()=runBlocking{fixture{f->
  val id=f.screen();val old=f.profile(id);val saved=f.done(id,f.model.replaceCredentials(id,old,"account",charArrayOf('p'),remember=true).ok());val bytes=Files.readAllBytes(f.root.resolve("connections/profiles.bin"));val calls=f.keys.acquisitions
  val stale=f.done(id,f.model.replaceCredentials(id,old,"other",charArrayOf('q'),remember=true).ok());assertEquals(ConnectionCode.CONFLICT,stale.code);assertArrayEquals(bytes,Files.readAllBytes(f.root.resolve("connections/profiles.bin")));assertEquals(calls,f.keys.acquisitions)
  val connect=f.done(id,f.model.connect(id,old).ok());assertEquals(FailureCode.CHANGED,connect.failure!!.code);assertEquals(calls,f.keys.acquisitions)
  val invalid=f.done(id,f.model.saveMetadata(id,ConnectionForm(context=saved.resultingContext,protocol=RemoteProtocol.HTTPS_WEBDAV,host="example.invalid",port="0"),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok());assertEquals(ConnectionCode.INVALID,invalid.code);assertArrayEquals(bytes,Files.readAllBytes(f.root.resolve("connections/profiles.bin")))
 }}
 @Test fun actualLocalSourceImportRetainsOriginalEvidenceAndIssuerBoundBytes()=runBlocking{fixture{f->
  val path=Files.writeString(f.user.resolve("key"),"opaque private material");val id=f.screen();val other=f.screen();val selection=f.select(id,path)
  assertTrue(f.model.importSource(other,selection,ConnectionImportConsent(1048577)) is Outcome.Failed)
  val read=f.done(id,f.model.importSource(id,selection,ConnectionImportConsent(1048577)).ok());assertEquals(ConnectionActionPhase.SUCCEEDED,read.phase);val imported=f.model.states.value.getValue(id).imports.single();assertEquals(23,imported.size);assertEquals(23L,imported.report.observedBytes)
  assertEquals(f.model.states.value.getValue(id).selections.single().source,imported.report.source);assertEquals(1048577L,read.importPlan!!.consent.maxObservedBytes)
  val p=f.profile(other);assertTrue(f.model.replaceCredentials(other,p,"account",charArrayOf('p'),key=imported.id) is Outcome.Failed)
  assertFalse(f.model.states.value.toString().contains("opaque private material"));f.model.releaseImport(id,imported.id).ok();assertTrue(f.model.states.value.getValue(id).imports.isEmpty());assertTrue(f.model.releaseImport(id,imported.id) is Outcome.Failed)
 }}
 @Test fun importedPrivateKeyAndPassphraseCopiesAreFrozenIntoActualEncryptedStore()=runBlocking{fixture{f->
  val id=f.screen();val wire=java.io.ByteArrayOutputStream();java.io.DataOutputStream(wire).apply{writeInt(11);write("ssh-ed25519".toByteArray());writeInt(32);write(ByteArray(32))};val pin="ssh-ed25519 "+java.util.Base64.getEncoder().encodeToString(wire.toByteArray())
  val p=f.done(id,f.model.saveMetadata(id,ConnectionForm(protocol=RemoteProtocol.SFTP,host="example.invalid",port="22",authentication=Authentication.PRIVATE_KEY,sshPins=pin),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()).resultingContext!!
  val caller="opaque supplied encrypted-key bytes".toByteArray();val imported=f.model.importSupplied(id,ConnectionImportKind.PRIVATE_KEY,caller).ok();caller.fill(0);val key=f.done(id,imported).imported!!
  val phrase="original-phrase".toCharArray();val action=f.model.replaceCredentials(id,p,"account",charArrayOf(),key=key,passphrase=phrase,remember=true).ok();phrase.fill('x');f.model.releaseImport(id,key).ok();assertEquals(ConnectionActionPhase.SUCCEEDED,f.done(id,action).phase)
  decrypt(f).use{assertArrayEquals("opaque supplied encrypted-key bytes".toByteArray(),it.key);assertArrayEquals("original-phrase".toCharArray(),it.phrase)}
 }}
 @Test fun changedLocalSourceBeforeAndDuringReadRefusesWithoutRetainingSecretOwner()=runBlocking{fixture{f->
  val file=Files.writeString(f.user.resolve("key"),"original key bytes");val id=f.screen();val selected=f.select(id,file);Files.writeString(file,"different source bytes")
  val stale=f.done(id,f.model.importSource(id,selected,ConnectionImportConsent(1048577)).ok());assertEquals(ConnectionCode.CHANGED,stale.code);assertTrue(f.model.states.value.getValue(id).imports.isEmpty())
  val fresh=f.select(id,file);var changed=false;var closes=0;f.disk.afterReadClose={closes++};f.disk.beforeRead={_,_->if(!changed){changed=true;Files.writeString(file,"changed during actual read")}}
  val during=f.done(id,f.model.importSource(id,fresh,ConnectionImportConsent(1048577)).ok());assertEquals(ConnectionCode.CHANGED,during.code);assertEquals(1,closes);assertTrue(f.model.states.value.getValue(id).imports.isEmpty())
 }}
 @Test fun actualReadCancellationJoinsAndReleasesImportReservationForNextAcquisition()=runBlocking{fixture{f->
  val file=Files.writeString(f.user.resolve("key"),"actual key bytes");val id=f.screen();val selected=f.select(id,file);val entered=CompletableDeferred<Unit>();var closes=0;f.disk.afterReadClose={closes++};f.disk.beforeRead={_,_->entered.complete(Unit);awaitCancellation()}
  val action=f.model.importSource(id,selected,ConnectionImportConsent(1048577)).ok();entered.await();f.model.cancelAction(id,action).ok();val cancelled=f.done(id,action);assertEquals(ConnectionActionPhase.CANCELLED,cancelled.phase);assertEquals(1,closes);assertTrue(f.model.states.value.getValue(id).imports.isEmpty())
  f.disk.beforeRead=null;val next=f.done(id,f.model.importSource(id,selected,ConnectionImportConsent(1048577)).ok());assertEquals(ConnectionActionPhase.SUCCEEDED,next.phase)
 }}
 @Test fun publicCaImportsAndTrustEditsRequireExplicitOwnedCertificateChoice()=runBlocking{fixture{f->
  val id=f.screen();val p=f.profile(id);val bytes=javaClass.getResourceAsStream("/connections-public-test-ca.pem")!!.use{it.readBytes()};val path=Files.write(f.user.resolve("public-ca.pem"),bytes)
  val selected=f.select(id,path,ConnectionImportKind.PRIVATE_CA);val imported=f.done(id,f.model.importSource(id,selected,ConnectionImportConsent(65537)).ok()).imported!!
  val result=f.done(id,f.model.saveMetadata(id,ConnectionForm(p,RemoteProtocol.HTTPS_WEBDAV,"example.invalid","443",caChoice=NativeCaChoice.IMPORTED,ca=imported),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok());assertEquals(ConnectionActionPhase.SUCCEEDED,result.phase)
  assertTrue(f.model.states.value.getValue(id).profiles.single().hasPrivateCa);assertEquals(1,f.model.states.value.getValue(id).profiles.single().publicCaFingerprints.size);assertEquals(0,f.keys.acquisitions)
  val incompatible=f.model.replaceCredentials(id,result.resultingContext!!,"account",charArrayOf('p'),key=imported);assertTrue(incompatible is Outcome.Failed)
 }}
 @Test fun sourceExactCapAndWeakDefaultAreExplicitRefusalsWithNoBiggerRetry()=runBlocking{fixture{f->
  val file=Files.writeString(f.user.resolve("key"),"abc");val id=f.screen();val selected=f.select(id,file);var reads=0;f.disk.beforeRead={_,_->reads++}
  val limit=f.done(id,f.model.importSource(id,selected,ConnectionImportConsent(3)).ok());assertEquals(ConnectionCode.LIMIT,limit.code);assertEquals(1,reads);assertTrue(f.model.states.value.getValue(id).imports.isEmpty())
  f.disk.weakEvidence=true;val weak=f.select(id,file);val before=reads;val refused=f.done(id,f.model.importSource(id,weak,ConnectionImportConsent(4)).ok());assertEquals(ConnectionCode.UNSUPPORTED,refused.code);assertEquals(before,reads)
  assertTrue(f.model.selectSource(id,Location.Archive(f.disk.location(file),"key"),ConnectionImportKind.PRIVATE_KEY) is Outcome.Failed)
 }}
 @Test fun boundsAreSimultaneouslyLiveAndClosedScreensClearImportsWithoutForgettingProfiles()=runBlocking{fixture{f->
  val id=f.screen();f.profile(id);repeat(2){val result=f.done(id,f.model.importSupplied(id,ConnectionImportKind.PRIVATE_KEY,ByteArray(1048576){1}).ok());assertEquals(ConnectionActionPhase.SUCCEEDED,result.phase)}
  assertTrue(f.model.importSupplied(id,ConnectionImportKind.PRIVATE_KEY,byteArrayOf(1)) is Outcome.Failed);val released=f.model.states.value.getValue(id).imports.first().id;f.model.releaseImport(id,released).ok();f.done(id,f.model.importSupplied(id,ConnectionImportKind.PRIVATE_KEY,byteArrayOf(1)).ok())
  f.model.close(id).ok();assertTrue(f.model.states.value.isEmpty());val fresh=f.screen();assertEquals(1,f.model.states.value.getValue(fresh).profiles.size);assertTrue(f.model.states.value.getValue(fresh).imports.isEmpty())
  repeat(40){val screen=f.screen();f.model.close(screen).ok()};assertTrue(f.model.states.value.size<=ConnectionScreenModel.MAX_SCREENS)
 }}
 @Test fun cancellationAfterActualSynchronousCommitRetainsRealRevisionInsteadOfReplayOrFalseNoEffect()=runBlocking{fixture{f->
  val id=f.screen();val p=f.profile(id);val entered=CompletableDeferred<Unit>();val release=java.util.concurrent.CountDownLatch(1);f.keys.onCreate={entered.complete(Unit);check(release.await(5,java.util.concurrent.TimeUnit.SECONDS))}
  val action=f.model.replaceCredentials(id,p,"account",charArrayOf('p'),remember=true).ok();entered.await();val cancel=async{f.model.cancelAction(id,action)};withTimeout(5000){f.model.states.first{it[id]?.actions?.any{a->a.id==action&&a.cancellationRequested}==true}};release.countDown();cancel.await().ok()
  val actual=f.done(id,action);assertEquals(ConnectionActionPhase.SUCCEEDED,actual.phase);assertEquals(p.revision+1,actual.resultingContext!!.revision);assertEquals(actual.resultingContext,f.model.states.value.getValue(id).profiles.single().context)
 }}
 @Test fun pendingStoreFailureStaysAttentionAndNeverSilentlyResetsOrReplays()=runBlocking{fixture{f->
  val id=f.screen();f.profile(id);val file=f.root.resolve("connections/profiles.bin");val before=Files.readAllBytes(file);val pending=f.root.resolve("connections/profiles.pending");Files.writeString(pending,"explicit test pending record")
  val failed=f.done(id,f.model.saveMetadata(id,ConnectionForm(protocol=RemoteProtocol.HTTPS_WEBDAV,host="other.invalid",port="443"),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok());assertEquals(ConnectionActionPhase.NEEDS_ATTENTION,failed.phase);assertEquals(ConnectionCode.AMBIGUOUS,failed.code)
  assertArrayEquals(before,Files.readAllBytes(file));assertTrue(Files.exists(pending));val refresh=f.done(id,f.model.refresh(id).ok());assertEquals(ConnectionCode.RECOVERY_REQUIRED,refresh.code);assertEquals(ConnectionActionPhase.NEEDS_ATTENTION,refresh.phase)
 }}
 @Test fun actualAmbiguousCommitFailureRemainsAttentionWhenCallerCancellationWinsAwait()=runBlocking{fixture{f->
  val id=f.screen();val p=f.profile(id);val entered=CompletableDeferred<Unit>();val release=java.util.concurrent.CountDownLatch(1)
  f.keys.onCreate={entered.complete(Unit);check(release.await(5,java.util.concurrent.TimeUnit.SECONDS))}
  val action=f.model.replaceCredentials(id,p,"account",charArrayOf('p'),remember=true).ok();entered.await();Files.writeString(f.root.resolve("connections/profiles.pending"),"explicit conflicting pending")
  val cancel=async{f.model.cancelAction(id,action)};withTimeout(5000){f.model.states.first{it[id]?.actions?.any{a->a.id==action&&a.cancellationRequested}==true}};release.countDown();cancel.await().ok()
  val result=f.done(id,action);assertEquals(ConnectionActionPhase.NEEDS_ATTENTION,result.phase);assertEquals(ConnectionCode.AMBIGUOUS,result.code);assertTrue(result.cancellationRequested)
 }}
 @Test fun oldScreenNeverRebindsToNewRuntimeAndClosedHandlesFailBeforeActions()=runBlocking{fixture{f->
  val id=f.screen();val p=f.profile(id);f.owner.shutdown().ok();withTimeout(5000){f.model.states.first{it[id]?.runtimeAvailable==false}};f.owner.open().ok()
  assertTrue(f.model.connect(id,p) is Outcome.Failed);val fresh=f.screen();assertNotEquals(id,fresh);assertEquals(p,f.model.states.value.getValue(fresh).profiles.single().context);f.model.close(id).ok();assertTrue(f.model.refresh(id) is Outcome.Failed)
 }}
 private class Delivery:CoroutineDispatcher(){val queue=LinkedBlockingQueue<Runnable>();override fun dispatch(context:kotlin.coroutines.CoroutineContext,block:Runnable){queue.put(block)};fun next()=queue.poll(5,java.util.concurrent.TimeUnit.SECONDS)?:error("Caller dispatch did not arrive")}
 @Test fun discardedOuterImportActionHandleKeepsActualBytesDiscoverableAndReleasable()=runBlocking{fixture{f->
  val id=f.screen();val bytes="caller supplied private material".toByteArray();val queued=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();val dispatch=Delivery()
  val caller=launch(dispatch){withContext(Dispatchers.IO){val action=f.model.importSupplied(id,ConnectionImportKind.PRIVATE_KEY,bytes).ok();queued.complete(Unit);release.await();action};error("Scalar result should be discarded")}
  dispatch.next().run();queued.await();bytes.fill('x'.code.toByte())
  val actual=f.model.states.value.getValue(id).actions.single();val done=f.done(id,actual.id);assertEquals(ConnectionActionPhase.SUCCEEDED,done.phase)
  release.complete(Unit);val response=dispatch.next();caller.cancel();response.run();caller.join()
  val owned=f.model.states.value.getValue(id).imports.single();assertEquals(done.imported,owned.id);assertEquals(32,owned.size);f.model.releaseImport(id,owned.id).ok();assertTrue(f.model.states.value.getValue(id).imports.isEmpty());assertTrue(bytes.all{it=='x'.code.toByte()})
 }}
 @Test fun discardedPreparedScreenReturnIsDiscoverableAndReleasesOnlyItsOwnCustody()=runBlocking{fixture{f->
  val ready=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>();f.assemblyGate={point->if(point=="jobs"){ready.complete(Unit);release.await()}}
  val dispatch=Delivery();val caller=launch(dispatch){f.model.prepare();error("Return should be discarded")};dispatch.next().run();ready.await();release.complete(Unit);val response=dispatch.next();caller.cancel();response.run();caller.join()
  val id=f.model.states.value.keys.single();f.model.close(id).ok();assertTrue(f.model.states.value.isEmpty());assertEquals(RuntimePhase.OPEN,f.owner.state.value.phase)
 }}
}
