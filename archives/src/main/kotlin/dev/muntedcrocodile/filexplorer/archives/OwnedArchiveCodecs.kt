package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    internal inner class Loan internal constructor(private val treeWork:NativeTreeSourceWork?){
        internal var actual:OwnedPrivateSeekable?=null;private val closure=Mutex()
        private var stopped=false;private var settled=false;private var unknown=false
        internal fun captured(value:OwnedPrivateSeekable){val stop=synchronized(lock){check(actual==null);actual=value;stopped};treeWork?.attachSeek(value);if(stop)value.abort()}
        fun abort(){val value=synchronized(lock){stopped=true;actual};value?.abort()}
        suspend fun closeAndJoin():Outcome<Unit> = closure.withLock {
            if(synchronized(lock){settled})return@withLock Outcome.Success(Unit)
            if(synchronized(lock){unknown})return@withLock Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original codec settlement remains uncertain"))
            val value=synchronized(lock){actual}?:return@withLock Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original codec opening remains unconfirmed"))
            val result=try{if(treeWork!=null)treeWork.settleSeek(value)else producer.settleBorrowedSeekable(value)}catch(_:Throwable){Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Actual codec settlement failed"))}
            if(result is Outcome.Success&&!synchronized(lock){unknown})synchronized(lock){settled=true;borrows.remove(this)}
            else synchronized(lock){unknown=true}
            result
        }
    }
    private val lock=Any();private val borrows=IdentityHashMap<Loan,Unit>();private var stopped=false
    fun pendingCount():Int=synchronized(lock){borrows.size}
    fun abort(){val actuals=synchronized(lock){stopped=true;borrows.keys.toList()};actuals.forEach{it.abort()}}
    private fun <T> Outcome<T>.required():T=when(this){is Outcome.Success->value;is Outcome.Failed->throw ContentCloseException(failure)}
    private suspend fun <T> borrowed(bounds:PrivateSeekBounds,operation:Budget,retain:(Loan)->Unit,treeWork:NativeTreeSourceWork?=null,
        action:(OwnedPrivateSeekable,SeekableByteChannel)->T):T {
        // All checks precede the reservation/dispatch. No new deadline or byte allowance.
        require(bounds.maxReadBytes<=limits.workBytes&&bounds.deadlineNanos-operation.deadlineNanos<=0)
        val record=synchronized(lock){check(!stopped);if(borrows.size>=32)reject(ArchiveCode.LIMIT);Loan(treeWork).also{borrows[it]=Unit}}
        var primary:Throwable?=null;var answer:T?=null
        try{
            retain(record) // Actual dependency BEFORE constructor/native opening/work.
            producer.openBorrowedSeekable(bounds,record::captured).required()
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
                if(record.closeAndJoin() is Outcome.Failed){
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
    internal inner class Work internal constructor(private val actual:OwnedPrivateSeekable,private val channel:SeekableByteChannel){
        fun checkpoint()=actual.checkpoint()
        /** Entry-stream construction is opaque too; capture before await/getter work,
         * and never let a parent codec's later no-op repair this child's failed close. */
        fun <T> input(factory:()->java.io.InputStream,action:(java.io.InputStream)->T):T{
            val ticket=actual.beginCodecAcquisition()
            val input=factory();ticket.capture(input){input.close()}
            return closing({ticket.closeCaptured()}){action(input)}
        }
        fun <T> encryptedZip(entry:org.apache.commons.compress.archivers.zip.ZipArchiveEntry,password:CharArray?,operation:Budget,
            action:(java.io.InputStream,Long?)->T):T{
            if(!entry.generalPurposeBit.usesEncryption()||password==null||password.isEmpty())reject(ArchiveCode.CORRUPT_OR_PASSWORD)
            val version=ZipGuard.local(channel,entry){operation.check();actual.checkpoint()}
            operation.reserveZipKdf();actual.checkpoint() // BEFORE any decryptor initialization.
            channel.position(entry.localHeaderOffset)
            val ticket=actual.beginCodecAcquisition()
            val charset=if(entry.generalPurposeBit.usesUTF8ForNames())Charsets.UTF_8 else java.nio.charset.Charset.forName("CP437")
            val reference=object:java.io.InputStream(){
                private val parent=Channels.newInputStream(channel);private var closed=false
                override fun read():Int{check(!closed);return parent.read()}
                override fun read(b:ByteArray,o:Int,n:Int):Int{check(!closed);return parent.read(b,o,n)}
                override fun close(){closed=true} // THIS child's reference only; parent index keeps its original alias.
            }
            val codec=net.lingala.zip4j.io.inputstream.ZipInputStream(reference,password,charset)
            ticket.capture(codec){codec.close()}
            return closing({ticket.closeCaptured()}){
                val expected=net.lingala.zip4j.model.FileHeader().apply{
                    crc=entry.crc;compressedSize=entry.compressedSize;uncompressedSize=entry.size;isDirectory=entry.isDirectory
                }
                val header=codec.getNextEntry(expected,false)?:reject(ArchiveCode.CORRUPT_OR_PASSWORD)
                actual.checkpoint();operation.check()
                if(header.fileName!=entry.name||!header.isEncrypted)reject(ArchiveCode.UNSAFE)
                if(version==2&&entry.crc!=0L)reject(ArchiveCode.CORRUPT_OR_PASSWORD)
                action(codec,if(version==2)null else entry.crc) // AE-2 validates its MAC, CRC is defined as0.
            }
        }
    }
    suspend fun <T> zip(bounds:PrivateSeekBounds,operation:Budget,retain:(Loan)->Unit={},treeWork:NativeTreeSourceWork?=null,action:(ZipFile,Work)->T):T=borrowed(bounds,operation,retain,treeWork){actual,channel->
        ZipGuard.header(channel,limits){operation.check();actual.checkpoint()};channel.position(0)
        val ticket=actual.beginCodecAcquisition() // Actual unknown acquisition BEFORE builder.
        val codec=ZipFile.builder().setSeekableByteChannel(channel).setCharset(java.nio.charset.Charset.forName("CP437"))
            .setUseUnicodeExtraFields(false).get()
        ticket.capture(codec){codec.close()} // No getters/suspension between constructor and capture.
        closing({ticket.closeCaptured()}){action(codec,Work(actual,channel))}
    }
    suspend fun <T> seven(bounds:PrivateSeekBounds,operation:Budget,password:CharArray?,retain:(Loan)->Unit={},treeWork:NativeTreeSourceWork?=null,action:(SevenZFile,Work)->T):T=borrowed(bounds,operation,retain,treeWork){actual,channel->
        SevenZGuard.header(channel,allowEncoded=true)
        val ticket=actual.beginCodecAcquisition()
        val codec=SevenZFile.builder().setReadBudget(operation.codecOperation{actual.checkpoint()})
            .setSeekableByteChannel(channel).setPassword(password).setMaxMemoryLimitKiB(limits.decoderMemoryKiB)
            .setTryToRecoverBrokenArchives(false).get()
        ticket.capture(codec){codec.close()}
        closing({ticket.closeCaptured()}){action(codec,Work(actual,channel))}
    }
    suspend fun <T> tar(bounds:PrivateSeekBounds,operation:Budget,format:ArchiveFormat,retain:(Loan)->Unit={},action:(GuardedTar)->T):T =
        tarWork(bounds,operation,format,retain){tar,_->action(tar)}
    suspend fun <T> tarWork(bounds:PrivateSeekBounds,operation:Budget,format:ArchiveFormat,retain:(Loan)->Unit={},treeWork:NativeTreeSourceWork?=null,action:(GuardedTar,Work)->T):T=borrowed(bounds,operation,retain,treeWork){actual,channel->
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
        closing({ticket.closeCaptured()}){closing({tarTicket.closeCaptured()}){action(codec,Work(actual,channel))}}
    }
}
