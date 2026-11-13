package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

/** Controlled host source fixture ONLY. Real isolated FileChannels and lifecycle,
 * scripted document namespace/evidence. Not provider/Android/native identity proof. */
internal class NativeArchiveSourceBackend:StorageBackend by LocalStorageBackend(),OwnedIoInspection {
    override val id="fixture-archive-source"
    private val root=Files.createTempDirectory("archive-external-host-source-")
    private val paths=java.util.concurrent.ConcurrentHashMap<Location,Path>()
    private val io=OwnedIoRegistry(id)
    private val acquired=java.util.concurrent.atomic.AtomicInteger()
    val readAcquisitions:Int get()=acquired.get()
    fun source(bytes:ByteArray):SourceObject {
        val name=UUID.randomUUID().toString();val path=root.resolve(name);Files.write(path,bytes)
        val location=Location.Document("content://owned.fixture/$name","content://owned.fixture")
        paths[location]=path;return SourceObject(location,entry(location).evidence)
    }
    private fun entry(location:Location):DirectoryEntry {
        val path=checkNotNull(paths[location]);val actual=Files.readAttributes(path,BasicFileAttributes::class.java,LinkOption.NOFOLLOW_LINKS)
        val evidence=ObjectEvidence(actual.fileKey().toString(),"${actual.lastModifiedTime()}:${actual.size()}",Metadata.Reported(actual.size()),Metadata.Reported(actual.lastModifiedTime().toInstant()))
        return DirectoryEntry(location,path.fileName.toString(),EntryMetadata(type=Metadata.Reported(EntryType.REGULAR_FILE),sizeBytes=evidence.sizeBytes,modified=evidence.modified),evidence)
    }
    override fun accepts(location:Location)=paths.containsKey(location)
    override suspend fun inspect(location:Location):Outcome<DirectoryEntry> = if(paths.containsKey(location))Outcome.Success(entry(location))else Outcome.Failed(Failure(FailureCode.NOT_FOUND,"Fixture source not registered"))
    override fun supportsOwnedStrictRead()=true
    override fun inspectOwnedIo(limit:Int)=io.inspectOwnedIo(limit)
    override suspend fun openReadOwnedStrict(request:StrictReadRequest,retain:(OwnedStrictRead)->Unit):Outcome<Unit> {
        val path=paths[request.source.location]?:return Outcome.Failed(Failure(FailureCode.NOT_FOUND,"Fixture source not registered"))
        val slot=when(val reserved=io.reserve(OwnedIoOperation.READ)){is Outcome.Success->reserved.value;is Outcome.Failed->return reserved}
        return object:OwnedStrictReadOwner(request,id,io,slot){
            private var channel:FileChannel?=null
            override suspend fun acquireStrict():DirectoryEntry {
                acquired.incrementAndGet()
                channel=ownResource({FileChannel.open(path,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)},{it.close()})
                return entry(request.source.location)
            }
            override suspend fun readStrictActual(buffer:ByteArray,length:Int)=checkNotNull(channel).read(ByteBuffer.wrap(buffer,0,length))
            override suspend fun inspectStrictAfter()=entry(request.source.location)
            override fun signalStrictAbort(){} // actual calls joined before the owned once-close
        }.open(retain)
    }
    fun cleanup(){check((io.inspectOwnedIo(100) as Outcome.Success).value.entries.isEmpty());root.toFile().deleteRecursively()}
}
