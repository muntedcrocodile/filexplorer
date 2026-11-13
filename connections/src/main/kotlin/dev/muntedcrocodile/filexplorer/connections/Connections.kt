package dev.muntedcrocodile.filexplorer.connections

import dev.muntedcrocodile.filexplorer.core.*
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.UUID
import dev.muntedcrocodile.filexplorer.storage.PrivateIoMember
import dev.muntedcrocodile.filexplorer.storage.PrivateIoStoreBinding

/** Serialized explicit operations. Call disk/crypto operations on a worker thread. No timers,
 * automatic jobs, remote connections, trust discovery or silent recovery are installed. */
class Connections private constructor(private val owner:ConnectionsOwner,private val opening:ConnectionStateOpening,
 directory:Path,keys:CredentialKeys,fault:(String)->Unit,member:PrivateIoMember?=null) : AutoCloseable {
 private val disk:ConnectionDiskState
 private val privateBinding:PrivateIoStoreBinding?
 private val cipher:CredentialCipher
 private var state:State
 init {
  opening.attachService(this) // actual partial service BEFORE PrivateState/FS/crypto
  disk=if(member==null)PrivateState(directory,opening,fault)else GatePrivateState(directory,member,opening,fault)
  val bytes=disk.load()
  state=bytes?.let(Codec::state)?:State(UUID.randomUUID().toString(),emptyMap()).also{disk.save(Codec.state(it))}
  cipher=CredentialCipher(keys)
  privateBinding=(disk as? GatePrivateState)?.bind(this)
 }
 /** Resource continuity only, not whole graph/mapping authority. */
 fun privateIoBinding():ConnectionResult<PrivateIoStoreBinding> = result{privateBinding?:fail(ConnectionCode.UNSUPPORTED)}
 private val memory = mutableMapOf<String,ConnectionCredentials>()
 private val prepared = mutableMapOf<String,MutableList<PreparedConnection>>()
 private val claims = PreparedClaims()
 private var closed = false
 @Volatile private var closeRequested=false
 private var activeOperations=0
 private var closeFailed=false
 private val closeExecutor=Any()
 private var legacyLease:ConnectionServiceLease?=null
 internal val admissionOpen:Boolean get()=!closeRequested
 internal fun bindLegacy(lease:ConnectionServiceLease){check(legacyLease==null);legacyLease=lease}
 private var poisoned = false
 companion object {
  fun open(directory: Path, keys: CredentialKeys = AndroidKeyStoreKeys()): ConnectionResult<Connections> = openForTest(directory,keys) {}
  internal fun openForTest(directory: Path, keys: CredentialKeys, fault: (String) -> Unit): ConnectionResult<Connections> = ConnectionsOwner.legacy.legacy(directory,keys,fault)
  fun inspectOpenings():List<ConnectionsOpeningFacts> = ConnectionsOwner.legacy.inspect()
  internal fun construct(owner:ConnectionsOwner,opening:ConnectionStateOpening,directory:Path,keys:CredentialKeys,fault:(String)->Unit,member:PrivateIoMember?=null)=Connections(owner,opening,directory,keys,fault,member)
 }
 private fun available() { if (closed||closeRequested) fail(ConnectionCode.CLOSED); if (poisoned) fail(ConnectionCode.RECOVERY_REQUIRED) }
 private inline fun <T> operation(action:()->T):ConnectionResult<T> = result {
  available();activeOperations++
  try{action()}finally{activeOperations--}
 }
 private fun record(id: String, expected: Long? = null): Record {
  available()
  val r = state.records[id] ?: fail(ConnectionCode.NOT_FOUND)
  if (expected != null && r.profile.revision != expected) fail(ConnectionCode.CONFLICT)
  return r
 }
 private fun revoke(id: String) { prepared.remove(id)?.forEach { it.close() }; claims.revoke(id) }
 private fun commit(next: State) {
  try { disk.save(Codec.state(next)); state = next }
  catch (cancel: java.util.concurrent.CancellationException) { opening.failure(cancel);poisoned=true;claims.invalidateAll();throw cancel }
  catch (failure: Exception) { opening.failure(failure);poisoned = true; claims.invalidateAll(); fail(ConnectionCode.AMBIGUOUS) }
 }
 private fun clearCredential(id: String): ConnectionCredentials {
  val r = record(id)
  memory[id]?.let { return it.duplicate() }
  val blob = r.encrypted ?: fail(ConnectionCode.KEY_UNAVAILABLE)
  val clear = cipher.open(blob,Codec.binding(state.id,r.profile))
  return try {
   val secret=Codec.secret(clear)
   try { secret.validate(r.profile.spec); secret } catch(e:Exception) { secret.close(); throw e }
  } finally { clear.fill(0) }
 }
 private fun encrypt(p: SavedConnection, secret: ConnectionCredentials): Encrypted {
  secret.validate(p.spec)
  val clear = Codec.secret(secret)
  return try { cipher.seal(clear,Codec.binding(state.id,p)) } finally { clear.fill(0) }
 }
 @Synchronized fun list(): ConnectionResult<List<SavedConnection>> = operation { available(); state.records.values.map { it.profile } }
 @Synchronized fun create(spec: ConnectionSpec, approval: TrustApproval): ConnectionResult<SavedConnection> = operation {
  available(); spec.validate(); require(approval == TrustApproval.EXPLICIT_CALLER_APPROVAL)
  if (state.records.size >= 128) fail(ConnectionCode.INVALID)
  val p = SavedConnection(UUID.randomUUID().toString(),1,spec,false)
  commit(state.copy(records=state.records + (p.id to Record(p,null)))); p
 }
 /** Any spec edit requires explicit approval and rebinds retained ciphertext with fresh key/IV.
  * Locked/invalid keys refuse before state mutation, preserving the existing secret record. */
 @Synchronized fun replace(id: String, revision: Long, spec: ConnectionSpec, approval: TrustApproval): ConnectionResult<SavedConnection> = operation {
  val r = record(id,revision); spec.validate(); require(approval == TrustApproval.EXPLICIT_CALLER_APPROVAL)
  val p = SavedConnection(id,Math.addExact(revision,1),spec,r.encrypted != null)
  val blob = if (r.encrypted != null) clearCredential(id).use { encrypt(p,it) } else null
  memory[id]?.validate(spec)
  commit(state.copy(records=state.records + (id to Record(p,blob)))); revoke(id); p
 }
 /** Explicit replacement. Saving is OFF unless the caller deliberately passes remember=true. */
 @Synchronized fun replaceCredentials(id: String, revision: Long, input: ConnectionCredentials, remember: Boolean = false): ConnectionResult<SavedConnection> = operation {
  val r = record(id,revision); input.validate(r.profile.spec)
  val owned = input.duplicate()
  try {
   val p = SavedConnection(id,Math.addExact(revision,1),r.profile.spec,remember)
   val blob = if (remember) encrypt(p,owned) else null
   commit(state.copy(records=state.records + (id to Record(p,blob))))
   revoke(id); memory.remove(id)?.close()
   if (!remember) memory[id] = owned.duplicate()
   p
  } finally { owned.close() }
 }
 @Synchronized fun rotate(id: String, revision: Long): ConnectionResult<SavedConnection> = operation {
  val r = record(id,revision)
  if (r.encrypted == null) fail(ConnectionCode.INVALID)
  clearCredential(id).use { secret ->
   val p = SavedConnection(id,Math.addExact(revision,1),r.profile.spec,true)
   val blob = encrypt(p,secret)
   commit(state.copy(records=state.records + (id to Record(p,blob)))); revoke(id); p
  }
 }
 @Synchronized fun forgetCredentials(id: String, revision: Long): ConnectionResult<SavedConnection> = operation {
  val r = record(id,revision)
  if (r.encrypted == null && memory[id] == null) fail(ConnectionCode.NOT_FOUND)
  val p = SavedConnection(id,Math.addExact(revision,1),r.profile.spec,false)
  commit(state.copy(records=state.records + (id to Record(p,null)))); revoke(id); memory.remove(id)?.close(); p
 }
 @Synchronized fun forgetProfile(id: String, revision: Long): ConnectionResult<Unit> = operation {
  record(id,revision); commit(state.copy(records=state.records - id)); revoke(id); memory.remove(id)?.close()
 }
 @Synchronized fun prepare(id: String): ConnectionResult<PreparedConnection> = prepareRecord(id,null)
 /** Exact persisted revision is checked BEFORE secret/key acquisition. */
 @Synchronized fun prepare(context: ConnectionAccountContext): ConnectionResult<PreparedConnection> = prepareRecord(context.profileId,context.revision)
 private fun prepareRecord(id: String, revision: Long?): ConnectionResult<PreparedConnection> = operation {
  val r = record(id,revision); prepared[id]?.removeAll { it.isClosed }; if ((prepared[id]?.size ?: 0) >= 128) fail(ConnectionCode.CONFLICT); r.profile.spec.validate() // static validation before secret/key acquisition
  if (r.profile.spec.protocol == RemoteProtocol.SMB3 && org.slf4j.LoggerFactory.getILoggerFactory() !is org.slf4j.helpers.NOPLoggerFactory) fail(ConnectionCode.KEY_UNAVAILABLE)
  val secret = clearCredential(id)
  try {
   secret.validate(r.profile.spec)
   PreparedConnection(r.profile,secret).also { prepared.getOrPut(id) { mutableListOf() }.add(it) }
  } catch (e: Exception) { secret.close(); throw e }
 }
 /** Actual object membership and persisted revision checked before any claim allocation. */
 @Synchronized fun claimPrepared(actual:PreparedConnection):ConnectionResult<PreparedClaim> = operation {
  available()
  if(prepared[actual.context.profileId]?.any{it===actual}!=true||actual.isClosed)fail(ConnectionCode.INVALID)
  record(actual.context.profileId,actual.context.revision)
  claims.claim(actual)
 }
 @Synchronized fun resolvePrepared(claim:PreparedClaim):ConnectionResult<PreparedClaimFacts> = result {claims.resolve(claim)}
 fun releasePreparedClaim(claim:PreparedClaim):ConnectionResult<Unit> = result {claims.release(claim)}
 @Synchronized fun watchPreparedClaims():ConnectionResult<PreparedWatchStart> = operation {available();claims.watch()}
 /** Wait never holds the Connections store monitor; no user callback is invoked. */
 fun awaitPreparedClaims(watch:PreparedClaimWatch,afterSequence:Long,maxWaitMillis:Int):ConnectionResult<PreparedClaimBatch> = result {claims.await(watch,afterSequence,maxWaitMillis)}
 fun releasePreparedWatch(watch:PreparedClaimWatch):ConnectionResult<Unit> = result {claims.releaseWatch(watch)}
 /** Close request stops NEW admission, but original actual children remain until explicit release.
  * No registry/claims/store monitor is held during native descriptor closure. */
 internal fun finishClose(excluding:ConnectionServiceLease?):ConnectionServiceRelease=synchronized(closeExecutor){
  synchronized(this){
   closeRequested=true
   if(closeFailed)return ConnectionServiceRelease.HeldUnconfirmed(owner.facts(opening))
   if(closed)return ConnectionServiceRelease.ReleasedService
  }
  if(owner.otherLeases(this,excluding)!=0)return ConnectionServiceRelease.HeldReferences(owner.facts(opening))
  synchronized(this){
   if(activeOperations!=0||prepared.values.any{rows->rows.any{!it.isClosed}}||claims.hasMembers())return ConnectionServiceRelease.HeldReferences(owner.facts(opening))
  }
  try {
   disk.close() // actual prior store operations settled; no new admission possible
   synchronized(this){
    claims.close();prepared.values.flatten().forEach{it.close()};prepared.clear()
    memory.values.forEach{it.close()};memory.clear();closed=true
   }
   ConnectionServiceRelease.ReleasedService
  }catch(primary:Throwable){
   opening.failure(primary);synchronized(this){closeFailed=true;poisoned=true}
   if(primary is java.util.concurrent.CancellationException)throw primary
   if(primary !is Exception)throw primary
   ConnectionServiceRelease.HeldUnconfirmed(owner.facts(opening))
  }
 }
 override fun close() {
  synchronized(this){if(closed)return;if(closeFailed)throw ConnectionException(ConnectionCode.IO)}
  val result=legacyLease?.let{owner.closeLegacy(it)}?:finishClose(null)
  when(result){ConnectionServiceRelease.ReleasedService,ConnectionServiceRelease.ReleasedReference->Unit
   is ConnectionServiceRelease.HeldReferences->throw ConnectionException(ConnectionCode.CONFLICT)
   is ConnectionServiceRelease.HeldUnconfirmed->throw ConnectionException(ConnectionCode.IO)}
 }

 override fun toString() = "Connections([private state])"
}

/** Explicit user-intent import through FileWorkspace, never a direct user filesystem path.
 * Bytes may change during an unversioned read; no immutable source claim is made. */
object PrivateKeyImport {
 enum class Intent { EXPLICIT_USER_IMPORT }
 /** New source-bound calling boundary. Legacy Location overload below remains unchanged. */
 suspend fun read(workspace: FileWorkspace, source: SourceObject, intent: Intent,
  consent: ConnectionImportConsent, evidence: ImportEvidenceChoice = ImportEvidenceChoice.STRONG_SOURCE): ConnectionResult<ImportedConnectionBytes> {
  require(intent == Intent.EXPLICIT_USER_IMPORT)
  return BoundConnectionImport.read(workspace,source,consent,evidence,ConnectionImportKind.PRIVATE_KEY)
 }
 fun supplied(bytes: ByteArray, intent: Intent): ConnectionResult<ImportedConnectionBytes> {
  require(intent == Intent.EXPLICIT_USER_IMPORT)
  return BoundConnectionImport.supplied(bytes,ConnectionImportKind.PRIVATE_KEY)
 }
 suspend fun read(workspace: FileWorkspace, location: Location, intent: Intent): ConnectionResult<ByteArray> {
  require(intent == Intent.EXPLICIT_USER_IMPORT)
  val opened = workspace.openRead(location,null)
  if (opened !is Outcome.Success) return ConnectionResult.Failed(ConnectionCode.IO)
  val out = object : ByteArrayOutputStream() { fun wipe() { buf.fill(0); reset() } }
  val buffer = ByteArray(16384)
  return try {
   opened.value.useContent({ actual -> kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { actual.closeContent() } } }) { reader ->
    while(true) {
     val n=reader.read(buffer)
     if(n == -1) break
     if(n !in 1..buffer.size || out.size() > 1048576-n) fail(ConnectionCode.INVALID)
     out.write(buffer,0,n)
    }
   }
   if(out.size() == 0) fail(ConnectionCode.INVALID)
   ConnectionResult.Success(out.toByteArray())
  } catch (e: java.util.concurrent.CancellationException) { throw e }
  catch (e: ConnectionException) { ConnectionResult.Failed(e.code) }
  catch (_: Exception) { ConnectionResult.Failed(ConnectionCode.IO) }
  finally { buffer.fill(0); out.wipe() }
 }
}
