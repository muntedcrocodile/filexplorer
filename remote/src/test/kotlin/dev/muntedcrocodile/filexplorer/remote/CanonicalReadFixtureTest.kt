package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.*
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** Separately assigned original-cd9 window ONLY. Genuine configuredCanonical
 * clients, not legacy/default branches, scripted IO, namespace witness or App proof.
 * No dataset setup or mutation ports. No server CLOSE/durability/heap bound claim. */
class CanonicalReadFixtureTest {
    companion object { private val heldFailures=CopyOnWriteArrayList<Fixture>() }
    private class Fixture(val backend:StorageBackend,val root:Location.Remote,val disk:Path,
        val kind:ObservedPathInterpretation){
        val files=BackendFileWorkspace(BackendRegistry(listOf(backend)))
        val readers=CopyOnWriteArrayList<OwnedObservedRead>()
        val notes=ArrayList<String>()
        val retirementFailures=ArrayList<Failure>()
    }
    private fun fixture(protocol:RemoteProtocol):Fixture{
        Assume.assumeTrue("Requires separately assigned canonical Stage4 window",
            System.getenv("FILEXPLORER_CANONICAL_READ_STAGE4")=="explicit-assigned")
        val raw=System.getenv("FILEXPLORER_FIXTURE_STATE")
        Assume.assumeTrue("Requires original initialized cd9 state",!raw.isNullOrBlank())
        val state=Path.of(raw!!)
        require(state==Path.of("/work/filexplorer-a/test-fixtures/protocols/.state"))
        require(Files.isRegularFile(state.resolve("initialized"),LinkOption.NOFOLLOW_LINKS))
        fun password()=Files.readString(state.resolve("secrets/password")).trim().toCharArray()
        return when(protocol){
            RemoteProtocol.SFTP->{
                val e=RemoteEndpoint(EndpointId("canonical-stage4-sftp"),protocol,"127.0.0.1",22223)
                val backend=SftpStorageBackend.configuredCanonical(listOf(SftpProfile(e,"fixture",
                    listOf(SftpHostKey.fromOpenSshPublicKey(Files.readString(state.resolve("trust/sftp-only-host.pub")))),
                    SftpCredentials{SftpCredential.Password(password())})))
                Fixture(backend,Location.Remote(e,AbsolutePath("/data")),state.resolve("data/sftp-only"),ObservedPathInterpretation.SFTP_PATH_RESOLUTION)
            }
            RemoteProtocol.SMB3->{
                val e=RemoteEndpoint(EndpointId("canonical-stage4-smb"),protocol,"127.0.0.1",24445,"files")
                Fixture(SmbStorageBackend.configuredCanonical(listOf(SmbProfile(e,SmbCredentials{SmbPassword("fixture",password(),"FIXTURE")}))),
                    Location.Remote(e,AbsolutePath("/")),state.resolve("data/smb"),ObservedPathInterpretation.SMB_NON_REPARSE_DISK_FILE)
            }
            RemoteProtocol.HTTPS_WEBDAV->{
                val e=RemoteEndpoint(EndpointId("canonical-stage4-dav"),protocol,"localhost",24443)
                Fixture(WebDavStorageBackend.configuredCanonical(listOf(WebDavProfile(e,WebDavCredentials{WebDavPassword("fixture",password())},
                    WebDavTrust.PrivateCa(Files.readAllBytes(state.resolve("trust/ca.crt")))))),
                    Location.Remote(e,AbsolutePath("/")),state.resolve("data/webdav"),ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION)
            }
        }
    }
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->throw AssertionError("Actual canonical port refused: ${failure.code}")}
    private fun io(f:Fixture)=(f.backend as OwnedIoInspection).inspectOwnedIo(1000).ok()
    private fun canonical(f:Fixture)=(f.backend as CanonicalRemoteIoInspection).inspectCanonicalIo(1000).ok()
    private fun location(f:Fixture,name:String)=f.root.copy(path=AbsolutePath(f.root.path.value.trimEnd('/')+"/"+
        if(f.kind==ObservedPathInterpretation.DAV_NON_COLLECTION_REPRESENTATION)name.split('/').joinToString("/"){DavPaths.encode(it)}else name))
    private fun hostBytes(path:Path):ByteArray{
        require(Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS));val size=Files.size(path);require(size in 0..65536)
        val buffer=ByteBuffer.allocate(size.toInt()+1)
        Files.newByteChannel(path,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS).use{channel->
            while(buffer.hasRemaining()){val n=channel.read(buffer);if(n == -1)break;require(n>0)}
        }
        require(buffer.position().toLong()==size);return buffer.array().copyOf(buffer.position())
    }
    private suspend fun read(f:Fixture,name:String){
        val expected=hostBytes(f.disk.resolve(name));val entry=f.files.inspect(location(f,name)).ok()
        val request=ObservedReadRequest(ObservedPathSource(entry.location,PathObservation.from(entry),f.kind),Instant.now(),expected.size.toLong()+1)
        var reader:OwnedObservedRead?=null;var primary:Throwable?=null
        try{
            f.files.openReadObserved(request){actual->
                f.readers+=actual;reader=actual // Actual object BEFORE getter/callback failure or delivery.
                val first=actual.snapshot();assertEquals(ObservedReadState.OPENING,first.state);assertEquals(request,first.request)
                assertTrue(io(f).entries.any{it.read?.id==actual.id&&it.read?.request==request})
            }.ok()
            val actual=checkNotNull(reader)
            assertTrue(canonical(f).entries.any{it.request.kind==CanonicalIoKind.READ})
            val out=ByteArrayOutputStream();val buffer=ByteArray(257)
            while(true){val n=actual.read(buffer);if(n == -1)break;assertTrue(n in 1..buffer.size);out.write(buffer,0,n)}
            assertArrayEquals(expected,out.toByteArray())
            val receipt=actual.finish().ok();assertEquals(actual.id,receipt.id);assertEquals(request,receipt.request)
            assertTrue(receipt.eofObserved);assertEquals(expected.size.toLong(),receipt.observedBytes);assertTrue(receipt.readCalls>0)
            assertTrue(receipt.checks.containsAll(ObservedReadCheck.entries));assertNotNull(receipt.before);assertNotNull(receipt.after)
            // All original facts, null tokens and Synthetic explanations are frozen;
            // neither a private buffer nor readback turns them into a snapshot.
            assertEquals(PathObservation.from(entry),receipt.request.source.expected)
            actual.closeAndJoin().ok();assertEquals(ObservedReadState.CLOSED,actual.snapshot().state)
            assertTrue(io(f).entries.isEmpty());assertFalse(io(f).truncated)
            val settled=canonical(f);assertTrue(settled.entries.isEmpty());assertTrue(settled.effects.isEmpty());assertFalse(settled.truncated)
            val hash=MessageDigest.getInstance("SHA-256").digest(expected).joinToString(""){"%02x".format(it)}
            f.notes+="READ name=$name bytes=${receipt.observedBytes} calls=${receipt.readCalls} eof=true sha256=$hash nonSnapshot=true actualClosed=true"
        }catch(error:Throwable){primary=error;throw error}
        finally{reader?.let{actual->withContext(NonCancellable){
            val closed=try{actual.abort();actual.closeAndJoin()}catch(_:Throwable){Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual reader retirement threw"))}
            if(closed is Outcome.Failed){
                f.retirementFailures+=closed.failure
                if(primary==null)throw AssertionError("Actual canonical reader remains held")
            }
        }}}
    }
    private suspend fun close(f:Fixture):Outcome<Unit> = when(val b=f.backend){
        is SftpStorageBackend->b.closeCanonicalAndJoin()
        is SmbStorageBackend->b.closeCanonicalAndJoin()
        is WebDavStorageBackend->b.closeCanonicalAndJoin()
        else->error("Actual concrete canonical backend required")
    }
    private suspend fun run(protocol:RemoteProtocol){
        val f=fixture(protocol);var primary:Throwable?=null
        try{
            assertTrue(ObservedPathVerb.READ_OWNED in f.backend.observedPathCapabilities())
            val root=f.files.inspect(f.root).ok();assertEquals(f.root,root.location)
            val rows=ArrayList<DirectoryEntry>();var totals=false;var incomplete=false
            f.files.list(f.root){event->when(event){
                is ListingEvent.Entries->{require(rows.size+event.entries.size<=10000);rows+=event.entries}
                is ListingEvent.Incomplete->incomplete=true
                is ListingEvent.Totals->totals=true
            }}.ok()
            assertFalse(incomplete);assertTrue(totals);assertTrue(rows.any{it.rawName=="hello.txt"});assertTrue(rows.any{it.rawName==".hidden"})
            assertFalse(rows.any{it.rawName in setOf(".","..")});assertTrue(rows.all{(it.location as Location.Remote).endpoint==f.root.endpoint})
            f.notes+="LIST entries=${rows.size} incomplete=false rawNames=true noTraversal=true"
            read(f,"hello.txt");read(f,"space dir/café 雪 🦎.txt")
            f.notes+="PASS protocol=$protocol canonical=true mutationPorts=false namespaceWitnessClaim=false"
        }catch(error:Throwable){primary=error;f.notes+="STOP protocol=$protocol failureClass=${error.javaClass.simpleName} noRefreshOrFallback=true";throw error}
        finally{
            val result=withContext(NonCancellable){
                f.readers.forEach{actual->
                    val closed=try{actual.abort();actual.closeAndJoin()}catch(_:Throwable){Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual reader retirement threw"))}
                    if(closed is Outcome.Failed)f.retirementFailures+=closed.failure
                }
                try{close(f)}catch(_:Throwable){Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual canonical backend retirement threw"))}
            }
            val held=result is Outcome.Failed||f.retirementFailures.isNotEmpty()
            if(held)heldFailures+=f
            f.notes+="LOCAL_RETIREMENT held=$held backendResult=${if(result is Outcome.Failed)result.failure.code else "ACTUAL_TYPED_SUCCESS"} readerRetirementFailures=${f.retirementFailures.size} retainedUntilWorkerExitOnly=$held noServerCloseOrDurabilityClaim=true"
            try{Files.write(Path.of("/tmp/filexplorer-canonical-read-stage4-${protocol.name.lowercase()}-result.txt"),f.notes)}
            catch(_:Throwable){if(primary==null)throw AssertionError("Controlled fixture report unavailable")
                else primary.addSuppressed(IllegalStateException("Controlled fixture report unavailable"))}
            if(held&&primary==null)throw AssertionError("Actual canonical custody remains held; no successful global close")
        }
    }
    @Test fun canonicalSftpReadOnly()=runBlocking{run(RemoteProtocol.SFTP)}
    @Test fun canonicalSmbReadOnly()=runBlocking{run(RemoteProtocol.SMB3)}
    @Test fun canonicalDavReadOnly()=runBlocking{run(RemoteProtocol.HTTPS_WEBDAV)}
}
