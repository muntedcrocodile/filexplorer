package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import java.io.OutputStream
import java.util.Collections
import java.util.IdentityHashMap
import java.util.zip.GZIPOutputStream
import net.lingala.zip4j.io.outputstream.ZipOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.*
import org.apache.commons.compress.archivers.tar.*
import org.tukaani.xz.*

/** Per-input choice. Null identity never infers observed interpretation/cost consent. */
sealed class CreationReadSource {
    abstract val rawName:String
    data class Strict(override val rawName:String,val request:StrictReadRequest):CreationReadSource()
    data class Observed(override val rawName:String,val request:ObservedReadRequest):CreationReadSource()
}
class ArchiveCreationCustodyFact internal constructor(val artifact:ArchivePrivateFact,origins:List<ArchiveSourceOrigin>){
    val origins:List<ArchiveSourceOrigin> = Collections.unmodifiableList(ArrayList(origins))
    override fun toString()="ArchiveCreationCustodyFact(${artifact.phase})"
}
class ArchiveCreationCustodySnapshot internal constructor(entries:List<ArchiveCreationCustodyFact>,val truncated:Boolean){
    val entries:List<ArchiveCreationCustodyFact> = Collections.unmodifiableList(ArrayList(entries))
}

/** Actual immutable private output generation. All user source IO goes through
 * original owned FileWorkspace readers; output goes only to the original native
 * producer. The actual manager survives cancellation/discarded output delivery. */
internal class NativeArchiveCreator(private val workspace:FileWorkspace,private val pool:ArchivePrivateContents,private val limits:ArchiveLimits){
    private val lock=Any();private val outputs=IdentityHashMap<NativePrivateArchiveOutput,Unit>();private var stopped=false
    fun inspect(limit:Int):Outcome<ArchiveCreationCustodySnapshot>{
        if(limit !in 1..1000)return Outcome.Failed(Failure(FailureCode.INVALID_INPUT,"Invalid archive output inspection limit"))
        val actuals=synchronized(lock){outputs.keys.toList()}
        return Outcome.Success(ArchiveCreationCustodySnapshot(actuals.take(limit).map{ArchiveCreationCustodyFact(it.fact(),it.sourceOrigins)},actuals.size>limit))
    }
    /** No submitted-job settlement/disposition authority is inferred at shutdown. */
    suspend fun quiesce():Outcome<Unit>{
        if(currentCoroutineContext().fold(false){found,e->found||e is NegativeRetirementContext})
            return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Owned operation cannot retire archive creation"))
        val actuals=synchronized(lock){stopped=true;outputs.keys.toList()};actuals.forEach{it.abort()}
        var failure:Failure?=null
        for(actual in actuals){
            if(actual.disposed()){synchronized(lock){outputs.remove(actual)};continue}
            when(val result=actual.quiesce()){is Outcome.Failed->if(failure==null)failure=result.failure;is Outcome.Success->Unit}
        }
        return failure?.let{Outcome.Failed(it)}?:if(synchronized(lock){outputs.isNotEmpty()})Outcome.Failed(Failure(FailureCode.CONFLICT,"Actual archive outputs retain independent ownership"))else Outcome.Success(Unit)
    }
    private fun freeze(inputs:List<CreationReadSource>,format:ArchiveFormat,consent:ArchiveConsent):List<CreationReadSource>{
        val owned=ArrayList<CreationReadSource>();val iterator=inputs.iterator();val names=java.util.TreeSet<String>();var units=0L
        while(iterator.hasNext()){
            if(owned.size>=limits.entries)reject(ArchiveCode.LIMIT)
            val input=iterator.next();val parts=safeName(input.rawName,limits)
            if(input.rawName.endsWith('/'))reject(ArchiveCode.UNSAFE)
            val next=when(input){
                is CreationReadSource.Strict->{val request=input.request.owned();if(request.maxObservedBytes<=0||request.offsetBytes!=0L||request.source.location is Location.Archive)reject(ArchiveCode.UNSUPPORTED);input.copy(request=request)}
                is CreationReadSource.Observed->{val request=input.request.owned();if(consent!=ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING||request.maxObservedBytes<=0||request.offsetBytes!=0L||request.source.location is Location.Archive||!request.source.interpretation.accepts(request.source.location))reject(ArchiveCode.INVALID);input.copy(request=request)}
            }
            // Bounded aggregate retained request descriptions, not caller list size.
            fun text(value:String){units+=value.length;if(units>4L*1024*1024)reject(ArchiveCode.LIMIT)}
            fun location(value:Location){when(value){
                is Location.Local->text(value.navigationPath.value)
                is Location.Document->{text(value.documentUri);text(value.grantUri)}
                is Location.Remote->{text(value.endpoint.id.value);text(value.endpoint.host);value.endpoint.share?.let(::text);text(value.path.value)}
                is Location.Archive->reject(ArchiveCode.UNSUPPORTED)
            }}
            fun fact(value:Metadata<*>){if(value is Metadata.Synthetic)text(value.explanation);when(val raw=value.valueOrNull()){
                is String->text(raw);is Principal->raw.name?.let(::text);is AbsolutePath->text(raw.value)
                is java.math.BigInteger->{units+=raw.bitLength()/4+1;if(units>4L*1024*1024)reject(ArchiveCode.LIMIT)}
            }}
            val evidence=when(next){
                is CreationReadSource.Strict->{location(next.request.source.location);next.request.source.expected}
                is CreationReadSource.Observed->{location(next.request.source.location);val original=next.request.source.expected;text(original.rawName)
                    val m=original.metadata;listOf(m.type,m.mode,m.linkCount,m.owner,m.group,m.sizeBytes,m.modified,m.accessed,m.changed,m.created,m.symlinkTarget,m.resolvedLocalPath,m.inode,m.device,m.allocatedBlocks).forEach(::fact);original.evidence}
            }
            evidence.objectToken?.let(::text);evidence.revisionToken?.let(::text);fact(evidence.sizeBytes);fact(evidence.modified);text(next.rawName)
            val size=expectedSize(next)
            if(size!=null&&(size<0||size>limits.memberBytes))reject(ArchiveCode.LIMIT)
            if(format!=ArchiveFormat.ZIP&&size==null)reject(ArchiveCode.UNSUPPORTED) // TAR requires an exact prior size; no hidden spool/query refresh.
            val key=java.text.Normalizer.normalize(parts.joinToString("/"),java.text.Normalizer.Form.NFC).lowercase(java.util.Locale.ROOT)
            if(key in names||names.ceiling("$key/")?.startsWith("$key/")==true)reject(ArchiveCode.UNSAFE)
            var slash=key.indexOf('/');while(slash>=0){if(key.substring(0,slash) in names)reject(ArchiveCode.UNSAFE);slash=key.indexOf('/',slash+1)}
            names+=key;owned+=next
        }
        if(owned.isEmpty())reject(ArchiveCode.INVALID)
        return owned.toList()
    }
    private fun expectedSize(input:CreationReadSource):Long?=when(input){
        is CreationReadSource.Strict->input.request.source.expected.sizeBytes.valueOrNull()
        is CreationReadSource.Observed->input.request.source.expected.metadata.sizeBytes.valueOrNull()?:input.request.source.expected.evidence.sizeBytes.valueOrNull()
    }
    suspend fun create(inputs:List<CreationReadSource>,format:ArchiveFormat,outputName:String,consent:ArchiveConsent,password:CharArray?,
        retain:(PrivateArchiveOutput)->Unit):PrivateArchiveOutput{
        if(format==ArchiveFormat.SEVEN_Z||password!=null&&format!=ArchiveFormat.ZIP||password?.isEmpty()==true)reject(ArchiveCode.UNSUPPORTED)
        val pass=ownedPassword(password)
        val frozen=try{freeze(inputs,format,consent)}catch(primary:Throwable){pass?.fill('\u0000');throw primary}
        val originLock=Any();val origins=frozen.map{when(it){is CreationReadSource.Strict->ArchiveSourceOrigin.Strict(it.request,null);is CreationReadSource.Observed->ArchiveSourceOrigin.Observed(it.request,null)}}.toMutableList()
        val budget=Budget(limits,currentCoroutineContext()[Job]);var original:NativePrivateArchiveOutput?=null
        try{
            synchronized(lock){if(stopped)reject(ArchiveCode.CLOSED)}
            pool.produce(outputName,limits.compressedBytes,limits.workBytes,budget,{artifact->
                val actual=NativePrivateArchiveOutput(workspace,artifact,{synchronized(originLock){origins.toList()}})
                synchronized(lock){
                    if(stopped)reject(ArchiveCode.CLOSED);outputs.keys.removeAll{it.disposed()}
                    if(outputs.size>=4)reject(ArchiveCode.LIMIT)
                    outputs[actual]=Unit;original=actual
                }
                retain(actual) // BEFORE constructor/task/CREATE/delivery.
            }){
                var compressed=0L;var expanded=0L
                // Synchronous codec calls run on the actual registered producer task.
                // A codec receives only the sink alias, never this private frame setter.
                // Cleanup owns a CLOSE-only frame: late final chunks/flush writes refuse.
                val frame=ThreadLocal<Boolean>()
                fun <T> codec(normal:Boolean=true,action:()->T):T{
                    val previous=frame.get();check(previous==null);frame.set(normal)
                    try{return action()}finally{if(previous==null)frame.remove()else frame.set(previous)}
                }
                val sink=object:OutputStream(){
                    override fun write(value:Int)=write(byteArrayOf(value.toByte()),0,1)
                    override fun write(bytes:ByteArray,offset:Int,length:Int){
                        if(frame.get()!=true)codecViolation()
                        if(length<0||length.toLong()>limits.compressedBytes-compressed)reject(ArchiveCode.LIMIT)
                        budget.check(length.toLong());this@produce.write(bytes,offset,length);compressed+=length
                    }
                    override fun close(){} // Borrowed sink alias; the original producer owns its Native FD.
                }
                suspend fun copy(index:Int,out:OutputStream){
                    val input=frozen[index];val capture=inputOpening();var bytes=0L;var calls=0L
                    val cap=when(input){is CreationReadSource.Strict->input.request.maxObservedBytes;is CreationReadSource.Observed->input.request.maxObservedBytes}
                    val size=expectedSize(input)
                    suspend fun transfer(read:suspend(ByteArray,Int,Int)->Int){
                        val buffer=ByteArray(32768)
                        while(true){
                            budget.check();if(bytes>=cap)reject(ArchiveCode.LIMIT)
                            val wanted=minOf(buffer.size.toLong(),cap-bytes,limits.memberBytes-bytes+1).toInt()
                            val request=budget.reserveRead(wanted);if(request<=0)reject(ArchiveCode.LIMIT)
                            calls++;val n=read(buffer,0,request)
                            if(n != -1&&n !in 1..request)reject(ArchiveCode.SOURCE_FAILED)
                            if(n == -1)break
                            if(n.toLong()>limits.memberBytes-bytes||n.toLong()>limits.expandedBytes-expanded||size!=null&&n.toLong()>size-bytes)reject(ArchiveCode.LIMIT)
                            budget.check(n.toLong());codec{out.write(buffer,0,n)};bytes+=n;expanded+=n
                        }
                        if(size!=null&&bytes!=size)reject(ArchiveCode.SOURCE_FAILED)
                    }
                    var primary:Throwable?=null
                    try{when(input){
                        is CreationReadSource.Strict->{var actual:OwnedStrictRead?=null
                            workspace.openReadStrict(input.request){reader->actual=reader;capture.strict(reader);if(reader.snapshot().request!=input.request)reject(ArchiveCode.SOURCE_FAILED)}.required()
                            val reader=actual?:reject(ArchiveCode.ATTENTION);transfer(reader::read);val receipt=reader.finish().required()
                            if(receipt.id!=reader.id||receipt.request!=input.request||receipt.observedBytes!=bytes||receipt.readCalls!=calls||!receipt.eofObserved||!receipt.checks.containsAll(StrictReadCheck.entries))reject(ArchiveCode.SOURCE_FAILED)
                            synchronized(originLock){origins[index]=ArchiveSourceOrigin.Strict(input.request,receipt)}
                        }
                        is CreationReadSource.Observed->{var actual:OwnedObservedRead?=null
                            workspace.openReadObserved(input.request){reader->actual=reader;capture.observed(reader);if(reader.snapshot().request!=input.request)reject(ArchiveCode.SOURCE_FAILED)}.required()
                            val reader=actual?:reject(ArchiveCode.ATTENTION);transfer(reader::read);val receipt=reader.finish().required()
                            if(receipt.id!=reader.id||receipt.request!=input.request||receipt.observedBytes!=bytes||receipt.readCalls!=calls||!receipt.eofObserved||
                                !receipt.checks.containsAll(listOf(ObservedReadCheck.ORIGINAL_AVAILABLE_FACTS_BEFORE_READ,ObservedReadCheck.ACTUAL_ELIGIBILITY_ON_OWNED_READER,ObservedReadCheck.ORIGINAL_AVAILABLE_FACTS_AFTER_READ)))reject(ArchiveCode.SOURCE_FAILED)
                            if(receipt.before==null||receipt.after==null||observedPathMismatch(receipt.before!!,input.request.source)!=null||observedPathMismatch(receipt.after!!,input.request.source,receipt.readCalls>0)!=null)reject(ArchiveCode.SOURCE_FAILED)
                            synchronized(originLock){origins[index]=ArchiveSourceOrigin.Observed(input.request,receipt)}
                        }
                    }}catch(error:Throwable){primary=error;throw error}
                    finally{withContext(NonCancellable+Dispatchers.IO){try{capture.settle().required()}catch(error:Throwable){if(primary==null)throw error;primary.addSuppressed(ArchiveException(ArchiveCode.ATTENTION))}}}
                }
                if(format==ArchiveFormat.ZIP){
                    val ticket=codecOpening();val zip=codec{ZipOutputStream(nonClosing(sink),pass)}
                    ticket.capture(zip,{codec{zip.close()}},{codec(false){zip.close()}})
                    for((index,input)in frozen.withIndex()){
                        budget.check();if(pass!=null)budget.reserveZipKdf() // BEFORE entry AES initialization.
                        val parameters=ZipParameters().apply{fileNameInZip=input.rawName;compressionMethod=CompressionMethod.DEFLATE
                            entrySize=expectedSize(input)?:-1L;isEncryptFiles=pass!=null
                            if(pass!=null){encryptionMethod=EncryptionMethod.AES;aesKeyStrength=AesKeyStrength.KEY_STRENGTH_256}}
                        codec{zip.putNextEntry(parameters)};copy(index,zip);codec{zip.closeEntry()}
                    }
                    ticket.closeCaptured().required()
                }else{
                    val compressor=if(format in setOf(ArchiveFormat.TAR_GZ,ArchiveFormat.TAR_XZ))codecOpening()else null
                    val encoded=codec{when(format){ArchiveFormat.TAR_GZ->GZIPOutputStream(nonClosing(sink));ArchiveFormat.TAR_XZ->XZOutputStream(nonClosing(sink),LZMA2Options(1));else->sink}}
                    if(compressor!=null)compressor.capture(encoded,{codec{encoded.close()}},{codec(false){encoded.close()}})
                    val ticket=codecOpening();val tar=codec{TarArchiveOutputStream(nonClosing(encoded),"UTF-8")}
                    ticket.capture(tar,{codec{tar.close()}},{codec(false){tar.close()}})
                    codec{tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU)}
                    for((index,input)in frozen.withIndex()){
                        budget.check();codec{tar.putArchiveEntry(TarArchiveEntry(input.rawName).apply{size=checkNotNull(expectedSize(input));mode=420})}
                        copy(index,tar);codec{tar.closeArchiveEntry()}
                    }
                    ticket.closeCaptured().required();compressor?.closeCaptured()?.required()
                }
            }
            currentCoroutineContext().ensureActive();return checkNotNull(original)
        }catch(primary:Throwable){
            withContext(NonCancellable+Dispatchers.IO){original?.let{actual->try{
                if(actual.closeAndJoin() is Outcome.Success)synchronized(lock){outputs.remove(actual)}else primary.addSuppressed(ArchiveException(ArchiveCode.ATTENTION))
            }catch(_:Throwable){primary.addSuppressed(ArchiveException(ArchiveCode.ATTENTION))}}}
            archiveFailure(primary)
        }finally{pass?.fill('\u0000')}
    }
    private fun nonClosing(actual:OutputStream)=object:OutputStream(){
        override fun write(value:Int)=actual.write(value)
        override fun write(bytes:ByteArray,offset:Int,length:Int)=actual.write(bytes,offset,length)
        override fun flush()=actual.flush()
        override fun close(){} // Alias release only; captured real closer remains in its own once-only ticket.
    }
    private fun <T> Outcome<T>.required():T=when(this){is Outcome.Success->value;is Outcome.Failed->throw ContentCloseException(failure)}
}
