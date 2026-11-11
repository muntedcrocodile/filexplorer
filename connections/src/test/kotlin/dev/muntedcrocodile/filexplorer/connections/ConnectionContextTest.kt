package dev.muntedcrocodile.filexplorer.connections

import dev.muntedcrocodile.filexplorer.core.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.*
import java.util.UUID

class ConnectionContextTest {
 private fun <T> ConnectionResult<T>.ok():T=when(this){is ConnectionResult.Success->value;is ConnectionResult.Failed->error("Unexpected ${code.name}")}
 private fun pin():String {
  val bytes=java.io.ByteArrayOutputStream();java.io.DataOutputStream(bytes).apply{writeInt(11);write("ssh-ed25519".toByteArray());writeInt(32);write(ByteArray(32){it.toByte()})}
  return "ssh-ed25519 "+java.util.Base64.getEncoder().encodeToString(bytes.toByteArray())
 }
 @Test fun allProtocolsHaveStableRevisionQualifiedContextAndPreparationDoesNotRewriteDisk(){
  val root=Files.createTempDirectory("connection-context-");val directory=root.resolve("private");val keys=ConnectionsTest.TestKeys()
  try{Connections.open(directory,keys).ok().use{store->
   for(protocol in RemoteProtocol.entries){
    var p=store.create(ConnectionSpec(protocol,"example.invalid",if(protocol==RemoteProtocol.SFTP)22 else if(protocol==RemoteProtocol.SMB3)445 else 443,share=if(protocol==RemoteProtocol.SMB3)"share"else null,sshPins=if(protocol==RemoteProtocol.SFTP)listOf(pin())else emptyList()),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()
    ConnectionCredentials("secret-account", "secret-password".toCharArray(),if(protocol==RemoteProtocol.SMB3)"secret-domain"else "").use{p=store.replaceCredentials(p.id,p.revision,it,true).ok()}
    val bytes=Files.readAllBytes(directory.resolve("profiles.bin"))
    repeat(3){store.prepare(p.context).ok().use{prepared->
     assertEquals(p.context,prepared.context);assertEquals(p.context.endpointId,prepared.endpoint.id)
     val actual=prepared.sftp?.endpoint?:prepared.smb?.endpoint?:prepared.webDav!!.endpoint
     assertEquals(prepared.endpoint,actual);assertEquals(p.context,ConnectionAccountContext.fromEndpointId(actual.id))
     assertFalse(actual.id.value.contains("secret"));assertNotEquals(EndpointId(p.id),actual.id)
    }}
    assertArrayEquals(bytes,Files.readAllBytes(directory.resolve("profiles.bin")))
   }
  }}finally{Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
 }
 @Test fun staleRevisionFailsBeforeEncryptedCredentialAcquisitionAndReopenKeepsExactContext(){
  val root=Files.createTempDirectory("context-reopen-");val path=root.resolve("private");val keys=ConnectionsTest.TestKeys();lateinit var context:ConnectionAccountContext;lateinit var endpoint:RemoteEndpoint
  try{
   Connections.open(path,keys).ok().use{store->
    val initial=store.create(ConnectionSpec(RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()
    val current=ConnectionCredentials("secret-account",charArrayOf('p')).use{store.replaceCredentials(initial.id,initial.revision,it,true).ok()};context=current.context
    val calls=keys.acquisitions;assertEquals(ConnectionCode.CONFLICT,(store.prepare(initial.context) as ConnectionResult.Failed).code);assertEquals(calls,keys.acquisitions)
    store.prepare(context).ok().use{endpoint=it.endpoint};assertTrue(keys.acquisitions>calls)
   }
   val before=Files.readAllBytes(path.resolve("profiles.bin"))
   Connections.open(path,keys).ok().use{store->store.prepare(context).ok().use{assertEquals(context,it.context);assertEquals(endpoint,it.endpoint)}}
   assertArrayEquals(before,Files.readAllBytes(path.resolve("profiles.bin")))
  }finally{Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
 }
 @Test fun namespaceChangesForAccountAndTrustEditsWithoutAliasingOldPreparedContext(){
  val root=Files.createTempDirectory("context-edit-");val keys=ConnectionsTest.TestKeys()
  try{Connections.open(root.resolve("private"),keys).ok().use{store->
   var p=store.create(ConnectionSpec(RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()
   p=ConnectionCredentials("first",charArrayOf('p')).use{store.replaceCredentials(p.id,p.revision,it).ok()}
   val old=store.prepare(p.context).ok();val oldEndpoint=old.endpoint
   p=ConnectionCredentials("second",charArrayOf('q')).use{store.replaceCredentials(p.id,p.revision,it).ok()}
   assertEquals(oldEndpoint,old.endpoint);assertEquals(ConnectionCode.CONFLICT,(store.prepare(old.context) as ConnectionResult.Failed).code)
   store.prepare(p.context).ok().use{assertNotEquals(oldEndpoint.id,it.endpoint.id);assertEquals(oldEndpoint.host,it.endpoint.host)}
   val account=p.context;p=store.replace(p.id,p.revision,ConnectionSpec(RemoteProtocol.HTTPS_WEBDAV,"other.invalid",443),TrustApproval.EXPLICIT_CALLER_APPROVAL).ok()
   assertNotEquals(account.endpointId,p.context.endpointId);old.close()
  }}finally{Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
 }
 @Test fun unqualifiedMalformedAndNoncanonicalNamespacesDoNotParse(){
  val id=UUID.randomUUID().toString();val context=ConnectionAccountContext(id,1)
  for(value in listOf(id,"filexplorer-account-v1:$id:01","filexplorer-account-v1:$id:0","filexplorer-account-v1:$id:-1","filexplorer-account-v1:$id:1:activation","filexplorer-account-v1:$id:9223372036854775808","x".repeat(200))){assertNull(ConnectionAccountContext.fromEndpointId(EndpointId(value)))}
  assertEquals(context,ConnectionAccountContext.fromEndpointId(context.endpointId))
 }
}
