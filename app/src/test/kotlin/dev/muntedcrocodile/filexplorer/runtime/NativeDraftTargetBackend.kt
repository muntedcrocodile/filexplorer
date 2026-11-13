// Host fixture adapted from existing editor test source; no production authority.
package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes

/** Real private host-file observed replacement for composition tests. Ordinary NIO at a
 * controlled test path; no production Android FD/provider/remote race guarantee is claimed. */
internal class NativeDraftTargetBackend(val disk: DiskBackend, private val target: Path): StorageBackend by disk {
    var writes = 0
    var beforeWrite: (suspend () -> Unit)? = null
    var afterFinish: (() -> Unit)? = null
    var retainTargetEvidence = false
    var dropResultRevision = false
    var reportAccess = true
    override fun observedPathCapabilities() = setOf(ObservedPathVerb.READ,ObservedPathVerb.REPLACE_FILE)
    override suspend fun inspect(location: Location): Outcome<DirectoryEntry> {
        val actual = disk.inspect(location).get()
        if (disk.path(location) != target) return Outcome.Success(actual)
        val access = Files.readAttributes(target,BasicFileAttributes::class.java,LinkOption.NOFOLLOW_LINKS).lastAccessTime().toInstant()
        return Outcome.Success(actual.copy(evidence=if(retainTargetEvidence)actual.evidence else actual.evidence.copy(objectToken=null,revisionToken=null),metadata=actual.metadata.copy(accessed=if(reportAccess)Metadata.Reported(access)else Metadata.Unknown(UnknownReason.UNSUPPORTED))))
    }
    override suspend fun openReadObserved(source: ObservedPathSource,offset:Long):Outcome<ContentReader> {
        require(offset==0L)
        observedPathMismatch(inspect(source.location).get(),source)?.let{return Outcome.Failed(it)}
        val channel=FileChannel.open(disk.path(source.location),StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)
        return Outcome.Success(object:ContentReader {
            override suspend fun read(buffer:ByteArray,offset:Int,length:Int)=channel.read(ByteBuffer.wrap(buffer,offset,length))
            override fun close(){channel.close()}
        })
    }
    override suspend fun openReplaceObserved(source:ObservedPathSource):Outcome<ObservedPathWriter> {
        observedPathMismatch(inspect(source.location).get(),source)?.let{return Outcome.Failed(it)}
        require(disk.path(source.location)==target)
        val channel=FileChannel.open(target,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);channel.truncate(0)
        return Outcome.Success(object:ObservedPathWriter {
            override suspend fun write(buffer:ByteArray,offset:Int,length:Int){beforeWrite?.invoke();val data=ByteBuffer.wrap(buffer,offset,length);while(data.hasRemaining())check(channel.write(data)>0);writes+=length}
            override suspend fun finish():ObservedPathMutationReceipt {
                channel.force(true);channel.close();afterFinish?.invoke();val observed=inspect(source.location).get()
                val actual=if(dropResultRevision)observed.copy(evidence=observed.evidence.copy(revisionToken=null))else observed
                return ObservedPathMutationReceipt(ObservedPathResult(ObservedPathSource(actual.location,PathObservation.from(actual)),null,
                    listOf(ObservedPathCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_EFFECT,ObservedPathCheck.DIRECT_NON_ATOMIC_WRITE)))
            }
            override fun close(){channel.close()}
        })
    }
}

private fun <T> Outcome<T>.get():T=when(this){is Outcome.Success->value;is Outcome.Failed->throw java.io.IOException(failure.code.name)}
