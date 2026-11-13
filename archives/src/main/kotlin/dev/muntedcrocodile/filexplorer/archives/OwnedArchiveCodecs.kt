package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.tukaani.xz.XZInputStream
import java.nio.channels.Channels
import java.nio.channels.SeekableByteChannel
import java.util.IdentityHashMap
import java.util.zip.GZIPInputStream

/** Native private artifact only. The actual producer, not seal facts or a copied Local
 * Location, grants a borrow. No file/path opener, generic read or legacy fallback exists.
 * Callers reserve each immutable operation bound from their original aggregate budget. */
internal class OwnedArchiveCodecs(private val producer:PrivateContentProducer,
    private val seal:PrivateContentSeal,private val limits:ArchiveLimits) {
    private class Borrow {var actual:OwnedPrivateSeekable?=null;var unknown=false}
    private val lock=Any();private val borrows=IdentityHashMap<Borrow,Unit>();private var stopped=false
    fun pendingCount():Int=synchronized(lock){borrows.size}
    fun abort(){val actuals=synchronized(lock){stopped=true;borrows.keys.mapNotNull{it.actual}};actuals.forEach{it.abort()}}
    private fun <T> Outcome<T>.required():T=when(this){is Outcome.Success->value;is Outcome.Failed->throw ContentCloseException(failure)}
    private suspend fun <T> borrowed(bounds:PrivateSeekBounds,operation:Budget,
        action:(OwnedPrivateSeekable,SeekableByteChannel)->T):T {
        // All checks precede the reservation/dispatch. No new deadline or byte allowance.
        require(bounds.maxReadBytes<=limits.workBytes&&bounds.deadlineNanos-operation.deadlineNanos<=0)
        val record=synchronized(lock){check(!stopped);if(borrows.size>=32)reject(ArchiveCode.LIMIT);Borrow().also{borrows[it]=Unit}}
        var primary:Throwable?=null;var answer:T?=null
        try{
            producer.openBorrowedSeekable(bounds){actual->synchronized(lock){record.actual=actual};if(synchronized(lock){stopped})actual.abort()}.required()
            val actual=synchronized(lock){checkNotNull(record.actual)}
            answer=actual.io{channel->
                operation.check();actual.checkpoint()
                if(channel.size()!=seal.sizeBytes)reject(ArchiveCode.SOURCE_FAILED)
                action(actual,channel)
            }
            val receipt=actual.finish().required() // OUTSIDE actual io/codec callback.
            if(receipt.source!=seal.source||receipt.before.evidence!=seal.source.expected||receipt.after.evidence!=seal.source.expected)
                reject(ArchiveCode.SOURCE_FAILED)
        }catch(failure:Throwable){primary=failure}
        finally{
            // Lower actual owner accounts the producer task, constructor tickets and
            // captured codec closers. Null after opening began is never "unused".
            withContext(NonCancellable+Dispatchers.IO){
                val actual=synchronized(lock){record.actual}
                val settled=if(actual==null)false else try{producer.settleBorrowedSeekable(actual) is Outcome.Success}catch(_:Throwable){false}
                if(settled)synchronized(lock){borrows.remove(record)}
                else{
                    synchronized(lock){record.unknown=true}
                    val secondary=ArchiveException(ArchiveCode.ATTENTION)
                    if(primary==null)primary=secondary else primary!!.addSuppressed(secondary)
                }
            }
        }
        primary?.let{throw it}
        @Suppress("UNCHECKED_CAST") return answer as T
    }
    private inline fun <T> closing(close:()->Unit,action:()->T):T {
        var primary:Throwable?=null
        try{return action()}catch(failure:Throwable){primary=failure;throw failure}
        finally{try{close()}catch(failure:Throwable){if(primary==null)throw failure;primary.addSuppressed(ArchiveException(ArchiveCode.ATTENTION))}}
    }
    internal inner class Work internal constructor(private val actual:OwnedPrivateSeekable){
        /** Entry-stream construction is opaque too; capture before await/getter work,
         * and never let a parent codec's later no-op repair this child's failed close. */
        fun <T> input(factory:()->java.io.InputStream,action:(java.io.InputStream)->T):T{
            val ticket=actual.beginCodecAcquisition()
            val input=factory();ticket.capture(input){input.close()}
            return closing({ticket.closeCaptured()}){action(input)}
        }
    }
    suspend fun <T> zip(bounds:PrivateSeekBounds,operation:Budget,action:(ZipFile,Work)->T):T=borrowed(bounds,operation){actual,channel->
        ZipGuard.header(channel,limits){operation.check();actual.checkpoint()};channel.position(0)
        val ticket=actual.beginCodecAcquisition() // Actual unknown acquisition BEFORE builder.
        val codec=ZipFile.builder().setSeekableByteChannel(channel).setCharset(java.nio.charset.Charset.forName("CP437"))
            .setUseUnicodeExtraFields(false).get()
        ticket.capture(codec){codec.close()} // No getters/suspension between constructor and capture.
        closing({ticket.closeCaptured()}){action(codec,Work(actual))}
    }
    suspend fun <T> seven(bounds:PrivateSeekBounds,operation:Budget,password:CharArray?,action:(SevenZFile,Work)->T):T=borrowed(bounds,operation){actual,channel->
        SevenZGuard.header(channel,allowEncoded=true)
        val ticket=actual.beginCodecAcquisition()
        val codec=SevenZFile.builder().setReadBudget(operation.codecOperation{actual.checkpoint()})
            .setSeekableByteChannel(channel).setPassword(password).setMaxMemoryLimitKiB(limits.decoderMemoryKiB)
            .setTryToRecoverBrokenArchives(false).get()
        ticket.capture(codec){codec.close()}
        closing({ticket.closeCaptured()}){action(codec,Work(actual))}
    }
    suspend fun <T> tar(bounds:PrivateSeekBounds,operation:Budget,format:ArchiveFormat,action:(GuardedTar)->T):T=borrowed(bounds,operation){actual,channel->
        if(format !in setOf(ArchiveFormat.TAR,ArchiveFormat.TAR_GZ,ArchiveFormat.TAR_XZ))reject(ArchiveCode.INVALID)
        val ticket=actual.beginCodecAcquisition()
        val raw=operation.input(Channels.newInputStream(channel),limits.compressedBytes)
        // The ticket intentionally stays unfulfilled if ANY layered constructor fails.
        val decoded=when(format){ArchiveFormat.TAR_GZ->GZIPInputStream(raw);ArchiveFormat.TAR_XZ->XZInputStream(raw,limits.decoderMemoryKiB);else->raw}
        ticket.capture(decoded){decoded.close()}
        val expanded=operation.input(decoded,limits.expandedBytes)
        val ratio=object:java.io.FilterInputStream(expanded){
            override fun read():Int{val one=ByteArray(1);return if(read(one,0,1)<0)-1 else one[0].toInt() and 255}
            override fun read(bytes:ByteArray,offset:Int,length:Int):Int{
                actual.checkpoint();val n=expanded.read(bytes,offset,length)
                if(expanded.count>maxOf(1L,raw.count)*limits.ratio)reject(ArchiveCode.LIMIT)
                return n
            }
        }
        val tarTicket=actual.beginCodecAcquisition()
        val codec=GuardedTar(ratio,operation);tarTicket.capture(codec){codec.close()}
        closing({ticket.closeCaptured()}){closing({tarTicket.closeCaptured()}){action(codec)}}
    }
}
