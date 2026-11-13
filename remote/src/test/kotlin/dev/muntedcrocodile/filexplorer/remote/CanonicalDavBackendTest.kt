package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okio.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Actual private FileChannels/OkHttp tasks/native unconnected sockets with SCRIPTED HTTP
 * responses. This is backend lifetime/parser/dispatch evidence, NOT auth/TLS/DAV-server proof. */
class CanonicalDavBackendTest {
    private class Body(val path:Path):ResponseBody(){
        val fd=FileChannel.open(path,StandardOpenOption.READ);val closes=AtomicInteger()
        private val input=object:Source{
            override fun timeout()=Timeout.NONE
            override fun read(sink:Buffer,byteCount:Long):Long{
                if(byteCount==0L)return 0
                val buffer=ByteBuffer.allocate(minOf(byteCount,8192).toInt());val n=fd.read(buffer)
                if(n>0)sink.write(buffer.array(),0,n);return n.toLong()
            }
            override fun close(){closes.incrementAndGet();fd.close()}
        }.buffer()
        override fun contentLength()=Files.size(path)
        override fun contentType()="application/xml".toMediaType()
        override fun source()=input
    }
    private class Raw(val fault:Boolean):OwnedDavSocket("example.invalid",443,1000){
        var closes=0
        override fun closeNativeSocket(){closes++;super.closeNativeSocket();if(fault)throw IOException("After native close")}
        fun teardown()=super.closeNativeSocket()
    }
    private class Fixture:AutoCloseable {
        val root=Files.createTempDirectory("canonical-dav-private-")
        val bytes="actual café\r\n".toByteArray()
        val payload=Files.write(root.resolve("payload"),bytes)
        val profile=WebDavProfile(RemoteEndpoint(EndpointId("canonical-dav-script"),RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443),WebDavCredentials{error("Scripted test has no auth/network")})
        val location=Location.Remote(profile.endpoint,AbsolutePath("/chosen/file"))
        val requests=CopyOnWriteArrayList<Pair<String,Map<String,String>>>()
        val bodies=CopyOnWriteArrayList<Body>();val raws=CopyOnWriteArrayList<Raw>();val clients=CopyOnWriteArrayList<OkHttpClient>()
        var getCloseFault=false;var listingCount=0;var tag="\"original\""
        fun xml(directory:Boolean):String {
            fun member(href:String,collection:Boolean,etag:String=tag)="<d:response><d:href>$href</d:href><d:propstat><d:prop><d:resourcetype>${if(collection)"<d:collection/>" else ""}</d:resourcetype><d:getcontentlength>${if(collection)0 else bytes.size}</d:getcontentlength><d:getetag>$etag</d:getetag><d:resource-id><d:href>urn:uuid:${if(collection)"parent" else href.substringAfterLast('/')}</d:href></d:resource-id></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
            return "<d:multistatus xmlns:d=\"DAV:\">"+if(directory){
                member("/chosen/",true)+(0 until listingCount).joinToString(""){member("/chosen/file$it",false)}+"</d:multistatus>"
            }else member("/chosen/file",false)+"</d:multistatus>"
        }
        val backend=WebDavStorageBackend.canonicalForTests(listOf(profile),WebDavStorageBackend.CanonicalRequestFactory{p,loc,method,headers,_,_->
            requests+=method to headers.toMap()
            val file=if(method=="GET")payload else Files.writeString(root.resolve("response-${requests.size}"),xml(loc.path.value.endsWith('/')))
            val body=Body(file).also{bodies+=it};val raw=Raw(getCloseFault&&method=="GET").also{raws+=it}
            val base=OkHttpClient.Builder().addInterceptor{chain->Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(if(method=="PROPFIND")207 else 200).message("Scripted private file").header("ETag",tag).body(body).build()}.build().also{clients+=it}
            DavOwnedTransport(p,base,{Request.Builder().url("https://example.invalid"+loc.path.value).method(method,null).build()},{raw})
        })
        val workspace=BackendFileWorkspace(BackendRegistry(listOf(backend)))
        override fun close(){backend.close();bodies.forEach{it.fd.close()};raws.forEach{it.teardown()};clients.forEach{it.connectionPool.evictAll();it.dispatcher.executorService.shutdown()};Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
    }
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    @Test fun exactOriginalEtagAndActualBytesReachFacadeWithTypedAsyncClose()=runBlocking{Fixture().use{f->
        val entry=f.workspace.inspect(f.location).ok();assertTrue(entry.metadata.type is Metadata.Synthetic)
        val reader=f.workspace.openRead(f.location,entry.evidence).ok();assertTrue(reader is AsyncContentClose)
        val output=java.io.ByteArrayOutputStream();val buffer=ByteArray(5)
        while(true){val n=reader.read(buffer);if(n == -1)break;output.write(buffer,0,n)}
        assertArrayEquals(f.bytes,output.toByteArray());assertEquals("\"original\"",f.requests.single{it.first=="GET"}.second["If-Match"])
        reader.closeContent();assertTrue(f.bodies.all{!it.fd.isOpen&&it.closes.get()==1});assertTrue(f.raws.all{it.closes==1})
        assertTrue(f.backend.inspectOwnedIo(100).ok().entries.isEmpty());assertTrue(f.backend.inspectCanonicalIo(100).ok().entries.isEmpty())
    }}
    @Test fun changedOriginalRepresentationRefusesBeforeAnyGet()=runBlocking{Fixture().use{f->
        val original=f.workspace.inspect(f.location).ok();f.tag="\"replacement\""
        assertEquals(FailureCode.CHANGED,(f.workspace.openRead(f.location,original.evidence) as Outcome.Failed).failure.code)
        assertFalse(f.requests.any{it.first=="GET"});assertTrue(f.bodies.all{!it.fd.isOpen&&it.closes.get()==1})
        assertTrue(f.backend.inspectOwnedIo(10).ok().entries.isEmpty())
    }}
    @Test fun cancelledBackpressureJoinsActualParserAndSourceBeforeRelease()=runBlocking{Fixture().use{f->
        f.listingCount=10000;val entered=CompletableDeferred<Unit>();var entries=0
        val original=CancellationException("Original listing consumer");var caught:Throwable?=null
        val caller=launch{try{f.workspace.list(f.location.copy(path=AbsolutePath("/chosen/"))){event->
            if(event is ListingEvent.Entries){entries+=event.entries.size;entered.complete(Unit);awaitCancellation()}
        };fail("Cancelled scan")}catch(e:CancellationException){caught=e;throw e}}
        withTimeout(5000){entered.await()};assertEquals(128,entries);caller.cancel(original);withTimeout(5000){caller.join()}
        assertTrue(generateSequence(caught){it.cause}.any{it===original});assertTrue(f.bodies.all{!it.fd.isOpen&&it.closes.get()==1})
        assertTrue(f.backend.inspectOwnedIo(10).ok().entries.isEmpty());assertTrue(f.raws.all{it.closes==1})
    }}
    @Test fun actualGetCloseFailureRemainsHeldAfterOriginalReaderFailure()=runBlocking{Fixture().use{f->
        val original=f.workspace.inspect(f.location).ok();f.getCloseFault=true
        val reader=f.workspace.openRead(f.location,original.evidence).ok();val bytes=ByteArray(100)
        assertEquals(f.bytes.size,reader.read(bytes));assertTrue((reader as AsyncContentClose).closeAndJoin() is Outcome.Failed)
        val held=f.backend.inspectOwnedIo(10).ok();assertTrue(held.entries.isNotEmpty());assertTrue(held.entries.any{it.phase==ObservedReadState.CLOSE_FAILED})
        assertTrue(reader.closeAndJoin() is Outcome.Failed);assertEquals(1,f.raws.last().closes)
        assertTrue(f.bodies.last().fd.isOpen);assertEquals(0,f.bodies.last().closes.get()) // unknown raw forbids source drain/close
    }}
}
