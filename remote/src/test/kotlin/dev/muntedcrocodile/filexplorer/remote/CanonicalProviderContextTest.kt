package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import okhttp3.*
import okio.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import kotlin.coroutines.*

/** Real private resources/owned provider tasks. Scripted response, no network/auth/TLS proof. */
class CanonicalProviderContextTest {
    private class Positive:AbstractCoroutineContextElement(Key){companion object Key:CoroutineContext.Key<Positive>}
    private class OtherNegative:AbstractCoroutineContextElement(Key),NegativeRetirementContext{companion object Key:CoroutineContext.Key<OtherNegative>}
    private val location=Location.Remote(RemoteEndpoint(EndpointId("provider-context"),RemoteProtocol.SFTP,"example.invalid",22),AbsolutePath("/private"))
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    @Test fun smbActualIoBlockingCallbackCarriesOnlyNegativeElements()=runBlocking {
        val file=Files.createTempFile("canonical-smb-context-", ".private");Files.write(file,byteArrayOf(11))
        val registry=OwnedIoRegistry("context");val manager=CanonicalIoOwners("context",registry)
        val owner=manager.reserve(CanonicalIoRequest(CanonicalIoKind.INSPECT,location)).ok()
        val profile=SmbProfile(RemoteEndpoint(EndpointId("smb-context-only"),RemoteProtocol.SMB3,"example.invalid",445,"share"),SmbCredentials{error("No network/credentials")})
        val custody=SmbOwnedCustody();var actual:SmbConnection?=null;var channel:FileChannel?=null;val other=OtherNegative()
        try{
            withContext(Positive()+other){owner.call {
                assertNull(currentCoroutineContext()[Positive]);assertSame(other,currentCoroutineContext()[OtherNegative])
                channel=acquire({FileChannel.open(file)},{it.close()})
                actual=acquire({SmbConnection.owned(profile,{},custody)},{retireSmb(it)},{it.close()})
                actual!!.io {
                    val context=actual!!.ownedCallbackContext()
                    runBlocking(NonCancellable+context){withContext(Dispatchers.IO){
                        assertNull(currentCoroutineContext()[Positive]);assertSame(other,currentCoroutineContext()[OtherNegative])
                        assertNotNull(manager.globalRetirementRefusal());assertTrue(channel!!.isOpen)
                    }}
                }
            }}
            try{actual!!.ownedCallbackContext();fail("Only actual registered IO may supply callback context")}catch(_:IllegalStateException){}
            manager.retire(owner).ok();assertFalse(channel!!.isOpen);assertTrue(actual!!.closeDisposition().retired)
            assertTrue(registry.inspectOwnedIo(10).ok().entries.isEmpty());assertArrayEquals(byteArrayOf(11),Files.readAllBytes(file))
        }finally{channel?.close();actual?.awaitLocalRetirement();Files.delete(file)}
    }
    private class Body:ResponseBody(){
        val file=Files.createTempFile("canonical-dav-context-", ".private").also{Files.write(it,byteArrayOf(7,19))}
        val fd=FileChannel.open(file);var closes=0
        private val actual=object:Source{
            override fun timeout()=Timeout.NONE
            override fun read(sink:Buffer,byteCount:Long):Long{if(byteCount==0L)return 0;val b=ByteBuffer.allocate(minOf(byteCount,32768).toInt());val n=fd.read(b);if(n>0)sink.write(b.array(),0,n);return n.toLong()}
            override fun close(){closes++;fd.close()}
        }.buffer()
        override fun contentLength()=2L
        override fun contentType():MediaType?=null
        override fun source()=actual
    }
    @Test fun davKnownResultCallbackPreservesNegativeThroughBlockingAndIoDispatch()=runBlocking {
        val manager=CanonicalIoOwners("context",OwnedIoRegistry("context"));val owner=manager.reserve(CanonicalIoRequest(CanonicalIoKind.INSPECT,location)).ok()
        val body=Body();val other=OtherNegative();var callback=false
        val profile=WebDavProfile(RemoteEndpoint(EndpointId("dav-context-only"),RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443),WebDavCredentials{error("No network/credentials")})
        val base=OkHttpClient.Builder().addInterceptor{chain->Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("Scripted private body").body(body).build()}.build()
        var actual:DavOwnedTransport?=null
        try{
            withContext(Positive()+other){owner.call{
                actual=acquire({DavOwnedTransport(profile,base,{Request.Builder().url("https://example.invalid/private").build()})},{
                    val r=it.awaitLocalRetirement();check(r.retired&&!r.failed)
                },{it.signalClose()})
                actual!!.execute{withContext(NonCancellable+Dispatchers.IO){
                    assertNull(currentCoroutineContext()[Positive]);assertSame(other,currentCoroutineContext()[OtherNegative])
                    assertNotNull(manager.globalRetirementRefusal());assertTrue(body.fd.isOpen);callback=true
                }}
            }}
            assertTrue(callback);assertTrue(body.fd.isOpen);manager.retire(owner).ok()
            assertFalse(body.fd.isOpen);assertEquals(1,body.closes);assertTrue(actual!!.disposition().retired)
        }finally{actual?.awaitLocalRetirement();body.fd.close();Files.delete(body.file);base.connectionPool.evictAll();base.dispatcher.executorService.shutdown()}
    }
    @Test fun davIndependentWriterPreflightPreservesNegativeWithoutCallerAuthority()=runBlocking {
        val file=Files.createTempFile("canonical-writer-context-", ".private");Files.write(file,byteArrayOf(23))
        val manager=CanonicalIoOwners("context",OwnedIoRegistry("context"))
        val owner=manager.reserve(CanonicalIoRequest(CanonicalIoKind.INSPECT,location)).ok()
        val other=OtherNegative();var fd:FileChannel?=null;var preflights=0
        val writer=DavObservedWriter(8,beforeRequest={
            assertNull(currentCoroutineContext()[Positive]);assertSame(other,currentCoroutineContext()[OtherNegative])
            assertNotNull(manager.globalRetirementRefusal())
            assertEquals(1,fd!!.read(ByteBuffer.allocate(1)));preflights++
            throw java.io.IOException("Controlled pre-effect stop")
        },open={error("No network/request allocation")},capture={error("No response")},retire={},
            abortOwner={},closeOwner={},complete={_,_->error("No receipt")})
        try{
            withContext(Positive()+other){owner.call{
                fd=acquire({FileChannel.open(file)},{it.close()})
                try{writer.finish();fail("Controlled preflight must fail")}catch(_:java.io.IOException){}
            }}
            assertEquals(1,preflights);writer.closeAndJoin();manager.retire(owner).ok();assertFalse(fd!!.isOpen)
        }finally{writer.closeAndJoin();fd?.close();Files.delete(file)}
    }
}
