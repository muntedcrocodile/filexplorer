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
    private class Fixture(publication:CanonicalReadIndex.Hooks=CanonicalReadIndex.Hooks(),val bytes:ByteArray="actual café\r\n".toByteArray()):AutoCloseable {
        val root=Files.createTempDirectory("canonical-dav-private-")
        val payload=Files.write(root.resolve("payload"),bytes)
        val profile=WebDavProfile(RemoteEndpoint(EndpointId("canonical-dav-script"),RemoteProtocol.HTTPS_WEBDAV,"example.invalid",443),WebDavCredentials{error("Scripted test has no auth/network")})
        val location=Location.Remote(profile.endpoint,AbsolutePath("/chosen/file"))
        val requests=CopyOnWriteArrayList<Pair<String,Map<String,String>>>()
        val bodies=CopyOnWriteArrayList<Body>();val raws=CopyOnWriteArrayList<Raw>();val clients=CopyOnWriteArrayList<OkHttpClient>()
        var getCloseFault=false;var listingCount=0;var tag="\"original\"";var onResponse:()->Unit={};var created=false;var onUploadWrite:()->Unit={}
        fun xml(directory:Boolean,actualPath:String="/chosen/file",children:Boolean=true):String {
            fun member(href:String,collection:Boolean,etag:String=tag)="<d:response><d:href>$href</d:href><d:propstat><d:prop><d:resourcetype>${if(collection)"<d:collection/>" else ""}</d:resourcetype><d:getcontentlength>${if(collection)0 else bytes.size}</d:getcontentlength><d:getetag>$etag</d:getetag><d:resource-id><d:href>urn:uuid:${if(collection)"parent" else href.substringAfterLast('/')}</d:href></d:resource-id></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
            return "<d:multistatus xmlns:d=\"DAV:\">"+if(directory){
                member("/chosen/",true)+(if(children)(0 until listingCount).joinToString(""){member("/chosen/file$it",false)}+(if(created)member("/chosen/new",false)else "")else "")+"</d:multistatus>"
            }else member(actualPath,false)+"</d:multistatus>"
        }
        val backend=WebDavStorageBackend.canonicalForTests(listOf(profile),WebDavStorageBackend.CanonicalRequestFactory{p,loc,method,headers,_,requestBody->
            requests+=method to headers.toMap()
            val file=if(method=="GET"){if(loc.path.value=="/chosen/new")root.resolve("upload")else payload}else Files.writeString(root.resolve("response-${requests.size}"),xml(loc.path.value.endsWith('/'),loc.path.value,headers["Depth"]=="1"))
            val body=Body(file).also{bodies+=it};val raw=Raw(getCloseFault&&method=="GET").also{raws+=it}
            val base=OkHttpClient.Builder().addInterceptor{chain->
                onResponse()
                if(method=="PUT"){
                    val actualMarker=CanonicalProducer.onThread();assertNotNull(actualMarker)
                    java.io.FileOutputStream(root.resolve("upload").toFile()).use{output->
                        val counted=object:java.io.FilterOutputStream(output){
                            override fun write(data:ByteArray,offset:Int,length:Int){assertSame(actualMarker,CanonicalProducer.onThread());onUploadWrite();out.write(data,offset,length)}
                        }.sink().buffer()
                        chain.request().body!!.writeTo(counted);counted.flush();output.fd.sync()
                    }
                    created=true
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(if(method=="PROPFIND")207 else if(method=="PUT")201 else 200).message("Scripted private file").header("ETag",tag).body(body).build()
            }.build().also{clients+=it}
            DavOwnedTransport(p,base,{Request.Builder().url("https://example.invalid"+loc.path.value).method(method,requestBody).build()},{raw})
        },publication)
        val workspace=BackendFileWorkspace(BackendRegistry(listOf(backend)))
        override fun close(){backend.close();bodies.forEach{it.fd.close()};raws.forEach{it.teardown()};clients.forEach{it.connectionPool.evictAll();it.dispatcher.executorService.shutdown()};Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}
    }
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    @Test fun actualOwnedReadCapturesOriginalJobUseBeforeItsIndependentAcquisitionTask()=runBlocking{Fixture().use{f->
        val root=Files.createTempDirectory("dav-original-job-binding-");val gate=PrivateIoGate.open{}
        val member=gate.enrollRoot(root){};val fileLock=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){}
        val store=Any();val actualOwner=Any();val session=JobEffectSession.open(member,member.bindStore(fileLock,store),store,actualOwner){}
        var reader:OwnedObservedRead?=null
        try{
            val binding=session.registerBackend(f.backend);f.backend.bindJobEffects(binding).ok();session.start(actualOwner)
            val original=f.workspace.inspect(f.location).ok()
            lateinit var use:JobEffectUse;lateinit var scope:Job
            coroutineScope{
                scope=currentCoroutineContext()[Job]!!;use=session.begin(actualOwner,Any(),JobId("read-job"),ItemId("item"),scope)
                withContext(use){
                    val request=ObservedReadRequest(ObservedPathSource(f.location,PathObservation.from(original),ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION),java.time.Instant.EPOCH,f.bytes.size.toLong()+1)
                    f.workspace.openReadObserved(request){reader=it}.ok()
                }
            }
            // Deliberately incomplete execution ordering in this fixture: actual read
            // resource remains open after its scope. If capture happened too late and
            // lost the original use, this would falsely acknowledge empty custody.
            assertTrue(session.publish(actualOwner,use,scope){assertTrue(it.isEmpty())} is Outcome.Failed)
            reader!!.closeAndJoin().ok();session.publish(actualOwner,use,scope){}.ok()
            assertTrue(f.bodies.all{!it.fd.isOpen});assertTrue(f.backend.inspectOwnedIo().ok().entries.isEmpty())
            f.backend.closeCanonicalAndJoin().ok();session.close(actualOwner).ok()
        }finally{
            reader?.closeAndJoin();fileLock.close();gate.closeAndJoin().ok()
            Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}
        }
    }}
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
        assertTrue(reader.closeAndJoin() is Outcome.Failed);repeat(2){assertTrue(f.backend.closeCanonicalAndJoin() is Outcome.Failed)};assertEquals(1,f.raws.last().closes)
        assertTrue(f.bodies.last().fd.isOpen);assertEquals(0,f.bodies.last().closes.get()) // unknown raw forbids source drain/close
    }}
    @Test fun concreteOwnedReaderHasExactEofReceiptAndGlobalCloseJoinsActualSource()=runBlocking{Fixture().use{f->
        val original=f.workspace.inspect(f.location).ok()
        val source=ObservedPathSource(f.location,PathObservation.from(original),ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION)
        val request=ObservedReadRequest(source,java.time.Instant.EPOCH,f.bytes.size.toLong()+1)
        var actual:OwnedObservedRead?=null
        f.workspace.openReadObserved(request){actual=it;assertEquals(ObservedReadState.OPENING,it.snapshot().state);assertEquals(1,f.requests.size)}.ok()
        val reader=actual!!;val bytes=java.io.ByteArrayOutputStream();val buffer=ByteArray(5)
        while(true){val n=reader.read(buffer);if(n == -1)break;bytes.write(buffer,0,n)}
        val receipt=reader.finish().ok();assertTrue(receipt.eofObserved);assertEquals(f.bytes.size.toLong(),receipt.observedBytes)
        assertEquals(request,receipt.request);assertEquals(source.expected.metadata.type,receipt.before!!.metadata.type)
        assertEquals(source.expected.evidence,receipt.before!!.evidence);assertEquals(source.expected.evidence,receipt.after!!.evidence)
        assertArrayEquals(f.bytes,bytes.toByteArray());f.backend.closeCanonicalAndJoin().ok()
        assertEquals(ObservedReadState.CLOSED,reader.snapshot().state);reader.closeAndJoin().ok()
        assertTrue(f.bodies.all{!it.fd.isOpen&&it.closes.get()==1});assertTrue(f.raws.all{it.closes==1})
        assertTrue(f.backend.inspectOwnedIo(100).ok().entries.isEmpty())
    }}
    @Test fun globalCloseFromActualHttpProducerRefusesBeforeJoinThenExternalRetires()=runBlocking{Fixture().use{f->
        var refusal:Failure?=null;var calls=0
        f.onResponse={calls++;runBlocking(NonCancellable){refusal=(f.backend.closeCanonicalAndJoin() as Outcome.Failed).failure}}
        f.workspace.inspect(f.location)
        assertEquals(1,calls);assertEquals(FailureCode.AMBIGUOUS_OUTCOME,refusal!!.code)
        f.backend.closeCanonicalAndJoin().ok();f.backend.closeCanonicalAndJoin().ok()
        assertTrue(f.bodies.all{!it.fd.isOpen&&it.closes.get()==1});assertTrue(f.raws.all{it.closes==1})
    }}
    @Test fun bothReadPublicationFaultsRetainSameActualOwnerAfterRepeatedGlobalClose()=runBlocking {
        for(after in listOf(false,true)){
            var publications=0
            val fault:(OwnedObservedReadOwner)->Unit={publications++;throw IOException("Controlled custody publication fault")}
            Fixture(if(after)CanonicalReadIndex.Hooks(after=fault)else CanonicalReadIndex.Hooks(before=fault)).use{f->
                val source=ObservedPathSource(f.location,PathObservation("file",ObjectEvidence(null,null),EntryMetadata()),ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION)
                var actual:OwnedObservedRead?=null
                assertTrue(f.backend.openReadOwnedObserved(ObservedReadRequest(source,java.time.Instant.EPOCH,16)){actual=it;it.abort()} is Outcome.Failed)
                repeat(2){assertTrue(f.backend.closeCanonicalAndJoin() is Outcome.Failed)}
                val fact=f.backend.inspectOwnedIo(100).ok().entries.single()
                assertEquals(actual!!.id,fact.read!!.id);assertEquals(ObservedReadState.CLOSE_FAILED,fact.phase)
                assertEquals(1,publications);assertTrue(f.requests.isEmpty());assertTrue(f.raws.isEmpty())
            }
        }
    }
    @Test fun unstartedActualWriterJoinsButOriginalUnacknowledgedEffectRemainsConflict()=runBlocking{Fixture().use{f->
        val parent=f.location.copy(path=AbsolutePath("/chosen/"));val original=f.workspace.inspect(parent).ok()
        val request=ObservedPathCreateRequest(ObservedPathDirectory(parent,PathObservation.from(original)),"new","actual-dav-operation",
            ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION,16,128)
        var outputs=0
        val writer=f.backend.openCreateObserved(request){outputs++}.ok()
        assertEquals(FailureCode.CONFLICT,(f.backend.closeCanonicalAndJoin() as Outcome.Failed).failure.code)
        writer.closeAndJoin();assertEquals(0,outputs);assertFalse(f.requests.any{it.first=="PUT"})
        assertTrue(f.backend.inspectOwnedIo(100).ok().entries.isEmpty())
        val effect=f.backend.inspectCanonicalIo(100).ok().effects.single()
        assertEquals(request.operationId,effect.request.operationId);assertNull(effect.returnedAddress)
        assertTrue(f.bodies.all{!it.fd.isOpen&&it.closes.get()==1})
    }}

    @Test fun actualCanonicalWriterBodyAndKnownAddressSurviveUntilTypedCloseAndEffectGate()=runBlocking {
        Fixture(bytes=ByteArray(70001){(it*29).toByte()}).use{f->
            val parent=f.location.copy(path=AbsolutePath("/chosen/"));val original=f.workspace.inspect(parent).ok()
            val request=ObservedPathCreateRequest(ObservedPathDirectory(parent,PathObservation.from(original)),"new","actual-body-operation",
                ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION,128,f.bytes.size.toLong())
            var captured:ObservedPathOutput?=null;var writes=0;f.onUploadWrite={writes++}
            val writer=f.backend.openCreateObserved(request){actual->
                captured=actual
                assertEquals(actual.location,f.backend.inspectCanonicalIo(100).ok().effects.single().returnedAddress)
            }.ok()
            writer.write(f.bytes,0,f.bytes.size);val result=writer.finish()
            assertTrue(writes>0);assertArrayEquals(f.bytes,Files.readAllBytes(f.root.resolve("upload")))
            assertEquals(f.bytes.size.toLong(),result.result.streamedBodyBytesWritten)
            assertEquals(parent.copy(path=AbsolutePath("/chosen/new")),captured!!.location)
            assertEquals(captured!!.location,result.result.actual!!.location)
            assertEquals("*",f.requests.single{it.first=="PUT"}.second["If-None-Match"])
            val names=ArrayList<String>()
            f.workspace.list(parent){if(it is ListingEvent.Entries)names.addAll(it.entries.map{entry->entry.rawName})}.ok()
            assertEquals(listOf("new"),names)
            var reader:OwnedObservedRead?=null
            f.workspace.openReadObserved(ObservedReadRequest(result.result.actual!!,java.time.Instant.EPOCH,f.bytes.size.toLong()+1)){reader=it}.ok()
            val readBack=java.io.ByteArrayOutputStream();val buffer=ByteArray(32768)
            while(true){val n=reader!!.read(buffer);if(n == -1)break;readBack.write(buffer,0,n)}
            assertTrue(reader!!.finish().ok().eofObserved);reader!!.closeAndJoin().ok()
            assertArrayEquals(f.bytes,readBack.toByteArray())
            writer.closeAndJoin();writer.closeAndJoin();assertTrue(f.backend.inspectOwnedIo(100).ok().entries.isEmpty())
            assertEquals(FailureCode.CONFLICT,(f.backend.closeCanonicalAndJoin() as Outcome.Failed).failure.code)
            assertEquals(captured!!.location,f.backend.inspectCanonicalIo(100).ok().effects.single().returnedAddress)
            assertTrue(f.bodies.all{!it.fd.isOpen&&it.closes.get()==1})
        }
    }

}
