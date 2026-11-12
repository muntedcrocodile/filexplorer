package dev.muntedcrocodile.filexplorer.connections

import dev.muntedcrocodile.filexplorer.core.*
import org.junit.*
import org.junit.Assert.*
import java.nio.file.*
import java.security.Security
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.coroutines.startCoroutine

class ConnectionsTest {
 private lateinit var parent: Path
 private lateinit var path: Path
 private val keys = TestKeys()
 private val approval = TrustApproval.EXPLICIT_CALLER_APPROVAL
 @Before fun setup() { parent=Files.createTempDirectory("connections-test"); path=parent.resolve("private") }
 @After fun cleanup() { Files.walk(parent).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
 internal class TestKeys : CredentialKeys {
  val values=mutableMapOf<String,SecretKey>(); var blocked=false; var acquisitions=0
  override fun create(id: String): SecretKey { if(blocked) fail(ConnectionCode.KEY_UNAVAILABLE); acquisitions++; return KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { values[id]=it } }
  override fun existing(id: String): SecretKey { if(blocked) fail(ConnectionCode.KEY_UNAVAILABLE); acquisitions++; return values[id] ?: fail(ConnectionCode.KEY_UNAVAILABLE) }
 }
 private fun <T> ConnectionResult<T>.ok(): T = when(this) { is ConnectionResult.Success -> value; is ConnectionResult.Failed -> throw AssertionError(code.name) }
 private fun ConnectionResult<*>.bad(code: ConnectionCode) { assertTrue(this is ConnectionResult.Failed); assertEquals(code,(this as ConnectionResult.Failed).code) }
 private fun spec(host: String="example.invalid")=ConnectionSpec(RemoteProtocol.HTTPS_WEBDAV,host,443)
 private fun secret()=ConnectionCredentials("private-user-unique", "private-password-unique".toCharArray())
 @Test fun savedCiphertextReopensAndContainsNoClearAccountOrPassword() {
  val before=Security.getProviders().map { it.name }
  lateinit var id:String
  Connections.open(path,keys).ok().use { s ->
   val p=s.create(spec(),approval).ok(); id=p.id
   secret().use { s.replaceCredentials(id,p.revision,it,true).ok() }
  }
  val bytes=Files.readAllBytes(path.resolve("profiles.bin"))
  assertFalse(String(bytes,Charsets.ISO_8859_1).contains("private-user-unique"))
  assertFalse(String(bytes,Charsets.ISO_8859_1).contains("private-password-unique"))
  Connections.open(path,keys).ok().use { s -> s.prepare(id).ok().use { assertNotNull(it.webDav); assertNull(it.smb) } }
  assertEquals(before,Security.getProviders().map { it.name })
 }
 @Test fun memoryOnlyIsDefaultAndHeldClosePreservesPreparedUntilExplicitDrain() {
  val s=Connections.open(path,keys).ok()
  val p=s.create(spec(),approval).ok()
  secret().use { assertFalse(s.replaceCredentials(p.id,p.revision,it).ok().remembered) }
  val prepared=s.prepare(p.id).ok()
  try{s.close();fail("Live actual prepared must hold close")}catch(e:ConnectionException){assertEquals(ConnectionCode.CONFLICT,e.code)}
  assertFalse(prepared.isClosed);assertEquals(0,keys.acquisitions)
  s.prepare(p.id).bad(ConnectionCode.CLOSED)
  prepared.close();s.close();s.close() // only confirmed close permits idempotent success
  Connections.open(path,keys).ok().use { it.prepare(p.id).bad(ConnectionCode.KEY_UNAVAILABLE) }
  assertTrue(prepared.toString().contains("redacted"))
 }
 @Test fun rotateUpdateAndForgetAreRealPersistedChangesWithFreshKeys() {
  Connections.open(path,keys).ok().use { s ->
   var p=s.create(spec(),approval).ok()
   secret().use { p=s.replaceCredentials(p.id,p.revision,it,true).ok() }
   val first=Files.readAllBytes(path.resolve("profiles.bin"))
   val old=s.prepare(p.id).ok()
   p=s.rotate(p.id,p.revision).ok()
   assertFalse(first.contentEquals(Files.readAllBytes(path.resolve("profiles.bin"))))
   p=s.replace(p.id,p.revision,spec("other.invalid"),approval).ok()
   assertEquals("other.invalid",s.prepare(p.id).ok().webDav!!.endpoint.host)
   assertEquals(3,keys.values.size)
   p=s.forgetCredentials(p.id,p.revision).ok()
   s.prepare(p.id).bad(ConnectionCode.KEY_UNAVAILABLE)
   s.forgetCredentials(p.id,p.revision).bad(ConnectionCode.NOT_FOUND)
   old.close()
   s.forgetProfile(p.id,p.revision).ok(); assertTrue(s.list().ok().isEmpty())
  }
  Connections.open(path,keys).ok().use { assertTrue(it.list().ok().isEmpty()) }
 }
 @Test fun lockedKeyAndInvalidationNeverRewriteCiphertextOrResetMetadata() {
  var id=""
  Connections.open(path,keys).ok().use { s -> val p=s.create(spec(),approval).ok(); id=p.id; secret().use { s.replaceCredentials(id,p.revision,it,true).ok() } }
  val original=Files.readAllBytes(path.resolve("profiles.bin")); keys.blocked=true
  Connections.open(path,keys).ok().use { s ->
   assertEquals(1,s.list().ok().size); s.prepare(id).bad(ConnectionCode.KEY_UNAVAILABLE)
   val p=s.list().ok().single(); s.replace(id,p.revision,spec("new.invalid"),approval).bad(ConnectionCode.KEY_UNAVAILABLE)
  }
  assertArrayEquals(original,Files.readAllBytes(path.resolve("profiles.bin")))
  keys.blocked=false; keys.values.clear()
  Connections.open(path,keys).ok().use { it.prepare(id).bad(ConnectionCode.KEY_UNAVAILABLE) }
 }
 @Test fun aeadTamperWrongKeyAndCrossProfileAndEndpointSwapsFail() {
  val cipher=CredentialCipher(keys)
  val a=SavedConnection(java.util.UUID.randomUUID().toString(),1,spec(),true)
  val b=SavedConnection(java.util.UUID.randomUUID().toString(),1,spec(),true)
  val aad=Codec.binding("store",a)
  val encrypted=cipher.seal("secret-bytes".toByteArray(),aad)
  assertEquals(12,encrypted.nonce.size)
  assertEquals("secret-bytes",String(cipher.open(encrypted,aad)))
  for(binding in listOf(Codec.binding("store",b),Codec.binding("other-store",a),Codec.binding("store",SavedConnection(a.id,1,spec("other.invalid"),true)))) {
   try { cipher.open(encrypted,binding); fail("Swap accepted") } catch(e:ConnectionException) { assertEquals(ConnectionCode.AUTHENTICATION_FAILED,e.code) }
  }
  val tampered=encrypted.copy(bytes=encrypted.bytes.copyOf().also { it[0]=(it[0].toInt() xor 1).toByte() })
  try { cipher.open(tampered,aad); fail("Tamper accepted") } catch(e:ConnectionException) { assertEquals(ConnectionCode.AUTHENTICATION_FAILED,e.code) }
  keys.values[encrypted.key]=KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
  try { cipher.open(encrypted,aad); fail("Wrong key accepted") } catch(e:ConnectionException) { assertEquals(ConnectionCode.AUTHENTICATION_FAILED,e.code) }
 }
 @Test fun duplicateOwnerAndCorruptUnknownSchemaDoNotResetFiles() {
  Connections.open(path,keys).ok().use { Connections.open(path,keys).bad(ConnectionCode.LOCKED) }
  val file=path.resolve("profiles.bin")
  val state=Files.readAllBytes(file)
  Files.write(file,byteArrayOf(1,2,3)); Connections.open(path,keys).bad(ConnectionCode.CORRUPT); assertEquals(3,Files.size(file))
  val body=state.copyOfRange(32,state.size); java.nio.ByteBuffer.wrap(body).putInt(4,999)
  Files.write(file,java.security.MessageDigest.getInstance("SHA-256").digest(body)+body)
  Connections.open(path,keys).bad(ConnectionCode.UNKNOWN_SCHEMA)
 }
 @Test fun crashBeforeRenamePreservesCommittedStateAndRequiresExplicitRecovery() {
  Connections.open(path,keys).ok().close()
  val original=Files.readAllBytes(path.resolve("profiles.bin"))
  Connections.openForTest(path,keys) { if(it=="before-rename") throw java.io.IOException() }.ok().use { s ->
   s.create(spec(),approval).bad(ConnectionCode.AMBIGUOUS)
   s.list().bad(ConnectionCode.RECOVERY_REQUIRED)
  }
  assertArrayEquals(original,Files.readAllBytes(path.resolve("profiles.bin")))
  Connections.open(path,keys).bad(ConnectionCode.RECOVERY_REQUIRED)
 }
 @Test fun crashAfterRenameReopensCompleteNewState() {
  Connections.open(path,keys).ok().close()
  Connections.openForTest(path,keys) { if(it=="after-rename") throw java.io.IOException() }.ok().use { it.create(spec(),approval).bad(ConnectionCode.AMBIGUOUS) }
  Connections.open(path,keys).ok().use { assertEquals(1,it.list().ok().size) }
 }
 @Test fun protocolFactoriesAndStaticValidationDoNotAcquireKeysOrStartNetwork() {
  Connections.open(path,keys).ok().use { s ->
   val bad=ConnectionSpec(RemoteProtocol.HTTPS_WEBDAV,"user:password@example.invalid",443)
   s.create(bad,approval).bad(ConnectionCode.INVALID); assertEquals(0,keys.acquisitions)
   val p=s.create(ConnectionSpec(RemoteProtocol.SMB3,"example.invalid",24445,"files"),approval).ok()
   ConnectionCredentials("user","password".toCharArray(),"DOMAIN").use { s.replaceCredentials(p.id,p.revision,it).ok() }
   s.prepare(p.id).ok().use { assertNotNull(it.smb); assertNull(it.sftp) }
   assertEquals(0,keys.acquisitions)
   assertFalse(p.spec.exportedAddress().contains("user"))
  }
 }

 @Test fun encryptedRecordSwapOnDiskFailsAfterRealReopen() {
  Connections.open(path,keys).ok().use { s ->
   repeat(2) { val p=s.create(spec(),approval).ok(); secret().use { s.replaceCredentials(p.id,p.revision,it,true).ok() } }
  }
  val file=path.resolve("profiles.bin")
  val state=Codec.state(Files.readAllBytes(file)); val rows=state.records.values.toList()
  val changed=state.copy(records=state.records + (rows[0].profile.id to rows[0].copy(encrypted=rows[1].encrypted)))
  Files.write(file,Codec.state(changed))
  Connections.open(path,keys).ok().use { it.prepare(rows[0].profile.id).bad(ConnectionCode.AUTHENTICATION_FAILED) }
 }
 @Test fun sftpEncryptedKeyAndPrivateCaFactoryUseExplicitImportedTrust() {
  val wire=java.io.ByteArrayOutputStream()
  java.io.DataOutputStream(wire).apply { writeInt(11); write("ssh-ed25519".toByteArray()); writeInt(32); write(ByteArray(32){it.toByte()}) }
  val pin="ssh-ed25519 "+java.util.Base64.getEncoder().encodeToString(wire.toByteArray())
  Connections.open(path,keys).ok().use { s ->
   var p=s.create(ConnectionSpec(RemoteProtocol.SFTP,"example.invalid",22,authentication=Authentication.PRIVATE_KEY,sshPins=listOf(pin)),approval).ok()
   ConnectionCredentials("account",charArrayOf(),privateKey="supplied encrypted key bytes".toByteArray(),passphrase="phrase".toCharArray()).use { p=s.replaceCredentials(p.id,p.revision,it,true).ok() }
   s.prepare(p.id).ok().use { assertNotNull(it.sftp); assertNull(it.webDav); assertEquals(p.context.endpointId,it.sftp!!.endpoint.id) }
   val ca=javaClass.getResourceAsStream("/public-test-ca.pem")!!.use { it.readBytes() }
   val dav=s.create(ConnectionSpec(RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443,privateCa=ca),approval).ok()
   ca.fill(0)
   secret().use { s.replaceCredentials(dav.id,dav.revision,it).ok() }
   s.prepare(dav.id).ok().use { assertNotNull(it.webDav) }
  }
 }
 @Test fun missingCommittedFileCannotSilentlyResetAnExistingStore() {
  Connections.open(path,keys).ok().close()
  Files.delete(path.resolve("profiles.bin"))
  Connections.open(path,keys).bad(ConnectionCode.CORRUPT)
 }
 @Test fun nonceAndAuthenticationBindingCoverProtocolAndRevision() {
  val c=CredentialCipher(keys); val p=SavedConnection(java.util.UUID.randomUUID().toString(),1,spec(),true)
  val first=c.seal(byteArrayOf(1),Codec.binding("store",p)); val next=c.seal(byteArrayOf(1),Codec.binding("store",p))
  assertNotEquals(first.key,next.key); assertFalse(first.nonce.contentEquals(next.nonce))
  val changed=SavedConnection(p.id,2,p.spec,true)
  try { c.open(first,Codec.binding("store",changed)); fail("Revision swap accepted") } catch(e:ConnectionException) { assertEquals(ConnectionCode.AUTHENTICATION_FAILED,e.code) }
 }

 @Test fun sequentialPreparedLifetimesDoNotExhaustLiveCapAndConcurrentCloseRevokeIsSafe() {
  Connections.open(path,keys).ok().use { s ->
   var p=s.create(spec(),approval).ok(); secret().use { p=s.replaceCredentials(p.id,p.revision,it).ok() }
   repeat(300) { s.prepare(p.id).ok().use { prepared ->
    assertFalse(prepared.isClosed)
    val field=prepared.webDav!!.javaClass.getDeclaredField("credentials").apply { isAccessible=true }
    val supplier=field.get(prepared.webDav) as dev.muntedcrocodile.filexplorer.remote.WebDavCredentials
    val one=supplier.acquire(); val two=supplier.acquire(); assertNotSame(one,two)
    one.close(); two.close()
   } }
   val live=List(128) { s.prepare(p.id).ok() }
   s.prepare(p.id).bad(ConnectionCode.CONFLICT)
   live.first().close(); s.prepare(p.id).ok().close()
   val close=Thread { repeat(20) { live.forEach { it.close() } } }
   close.start(); p=s.forgetCredentials(p.id,p.revision).ok(); close.join(3000)
   assertFalse(close.isAlive); assertTrue(live.all { it.isClosed })
   s.prepare(p.id).bad(ConnectionCode.KEY_UNAVAILABLE)
  }
 }

 @Test fun forgettingRevokesFutureSuppliersButNotAlreadyAcquiredRemoteCopies() {
  Connections.open(path,keys).ok().use { s ->
   var p=s.create(spec(),approval).ok(); secret().use { p=s.replaceCredentials(p.id,p.revision,it).ok() }
   val prepared=s.prepare(p.id).ok()
   val supplier=prepared.webDav!!.javaClass.getDeclaredField("credentials").apply { isAccessible=true }.get(prepared.webDav) as dev.muntedcrocodile.filexplorer.remote.WebDavCredentials
   val copy=supplier.acquire()
   s.forgetCredentials(p.id,p.revision).ok()
   try { supplier.acquire(); fail("Revoked supplier accepted") } catch(e:ConnectionException) { assertEquals(ConnectionCode.CLOSED,e.code) }
   val chars=copy.javaClass.getDeclaredField("password").apply { isAccessible=true }.get(copy) as CharArray
   assertTrue(chars.any { it != '\u0000' }); copy.close(); assertTrue(chars.all { it == '\u0000' })
  }
 }

 @Test fun explicitWorkspaceKeyImportBoundsAndClosesOnFailure() {
  var closed=false
  val base=dev.muntedcrocodile.filexplorer.storage.BackendFileWorkspace(dev.muntedcrocodile.filexplorer.storage.BackendRegistry(emptyList()))
  val workspace=object : FileWorkspace by base {
   override suspend fun openRead(location:Location, expected:ObjectEvidence?, offsetBytes:Long): Outcome<ContentReader> = Outcome.Success(object:ContentReader {
    var remaining=1048577
    override suspend fun read(buffer:ByteArray,offset:Int,length:Int):Int { if(remaining==0) return -1; val n=minOf(length,remaining); java.util.Arrays.fill(buffer,offset,offset+n,1.toByte()); remaining-=n; return n }
    override fun close() { closed=true }
   })
  }
  var answer:ConnectionResult<ByteArray>?=null
  val operation:suspend () -> Unit = { answer=PrivateKeyImport.read(workspace,Location.Local(AbsolutePath("/user-intent")),PrivateKeyImport.Intent.EXPLICIT_USER_IMPORT) }
  operation.startCoroutine(object:kotlin.coroutines.Continuation<Unit> {
   override val context=kotlin.coroutines.EmptyCoroutineContext
   override fun resumeWith(result:Result<Unit>) { result.getOrThrow() }
  })
  answer!!.bad(ConnectionCode.INVALID); assertTrue(closed)
 }
}
