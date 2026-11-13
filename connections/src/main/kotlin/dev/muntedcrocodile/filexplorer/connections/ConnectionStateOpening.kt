// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.connections

import java.io.IOException
import dev.muntedcrocodile.filexplorer.storage.*
import dev.muntedcrocodile.filexplorer.core.Outcome
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.*
import java.nio.file.attribute.PosixFilePermissions
import java.util.IdentityHashMap

/** INTERNAL custody only. Not connected to current public factories until their reviewed
 * lifecycle migration. Facts expose no Path/FD/Throwable/reset or service authority. */
internal enum class ConnectionOpeningPhase { OPENING, OPEN, CLOSING, CLOSED, HELD }
internal enum class ConnectionOpeningExclusion { NOT_ACQUIRED, HELD, UNKNOWN, RELEASED }
internal data class ConnectionOpeningSnapshot(val id:Long,val phase:ConnectionOpeningPhase,
    val resources:Int,val uncertainResources:Int,val runningQueries:Int,val primaryCloseAttempted:Boolean,
    val partialService:Boolean,val partialState:Boolean,val failure:Boolean,val exclusion:ConnectionOpeningExclusion)
internal enum class ConnectionOpeningClose { RELEASED, HELD }

/** Provider captures the ACTUAL returned descriptor before any following operation can
 * throw. Production is NIO; the injection seam is internal, for exact owned-FS faults. */
internal interface ConnectionOpeningIo {
    fun channel(path:Path,options:Set<OpenOption>,capture:(FileChannel)->Unit){
        capture(FileChannel.open(path,options,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))))
    }
    fun close(actual:FileChannel)=actual.close()
}
private object NioConnectionOpeningIo:ConnectionOpeningIo

/** Canonical private-root membership BEFORE opening owner.lock. This supplements actual
 * OS exclusion, not a replacement. No IO/callbacks under this membership monitor. */
internal class ConnectionStateClaims {
    private val gate=Any();private val members=mutableMapOf<Path,ConnectionStateOpening>()
    internal class Reservation
    private val reservations=IdentityHashMap<Reservation,ConnectionStateOpening?>()
    fun reserveOpening():Reservation=synchronized(gate){
        if(reservations.size>=64)throw ConnectionException(ConnectionCode.LIMIT)
        Reservation().also{reservations[it]=null}
    }
    fun bind(reservation:Reservation,actual:ConnectionStateOpening)=synchronized(gate){check(reservations.containsKey(reservation)&&reservations[reservation]==null);reservations[reservation]=actual}
    fun releaseOpening(reservation:Reservation,actual:ConnectionStateOpening?)=synchronized(gate){check(reservations.containsKey(reservation)&&reservations[reservation]===actual);reservations.remove(reservation);Unit}
    fun reserve(path:Path,actual:ConnectionStateOpening)=synchronized(gate){
        if(path in members)throw ConnectionException(ConnectionCode.LOCKED)
        if(members.size>=64)throw ConnectionException(ConnectionCode.LIMIT)
        members[path]=actual
    }
    fun release(path:Path,actual:ConnectionStateOpening)=synchronized(gate){
        check(members[path]===actual);members.remove(path);Unit
    }
    companion object {val process=ConnectionStateClaims()}
}

/** Allocate/retain before constructor/root supplier/FS/crypto, then attach actual partial
 * service/state as their FIRST init step. Failed resources stay strongly reachable here. */
internal class ConnectionStateOpeningOwner(private val io:ConnectionOpeningIo=NioConnectionOpeningIo,
    private val claims:ConnectionStateClaims=ConnectionStateClaims.process){
    private val gate=Any();private var next=0L
    private val actual=IdentityHashMap<ConnectionStateOpening,ConnectionStateOpening>()
    fun begin():ConnectionStateOpening=synchronized(gate){
        if(actual.size>=64||next==Long.MAX_VALUE)throw ConnectionException(ConnectionCode.LIMIT)
        val reservation=claims.reserveOpening() // GLOBAL bound before partial service/store/FS allocation
        var member:ConnectionStateOpening?=null
        try{
            ConnectionStateOpening(++next,io,claims,reservation,::retired).also{member=it;claims.bind(reservation,it);actual[it]=it}
        }catch(primary:Throwable){if(member==null)claims.releaseOpening(reservation,null);throw primary}
    }
    private fun retired(member:ConnectionStateOpening)=synchronized(gate){check(actual.remove(member)===member)}
    fun inspect():List<ConnectionOpeningSnapshot>{val held=synchronized(gate){actual.keys.toList()};return held.map{it.snapshot()}}
}

internal class ConnectionStateOpening(internal val id:Long,private val io:ConnectionOpeningIo,
    private val claims:ConnectionStateClaims,private val reservation:ConnectionStateClaims.Reservation,private val retired:(ConnectionStateOpening)->Unit){
    private class Resource(val primary:Boolean){
        var actual:FileChannel?=null;var lease:FileLock?=null
        var privateOpening:PrivateIoFileOpening?=null;var privateFile:PrivateIoFile?=null
        var probeOpening:PrivateIoProbeOpening?=null
        var running=false;var attempted=false;var confirmed=false;var uncertain=false
    }
    private val gate=Any();private val closeExecutor=Any()
    private val resources=mutableListOf<Resource>()
    private var primary:Resource?=null;private var key:Path?=null
    private var closeCancellation:java.util.concurrent.CancellationException?=null
    private var service:Any?=null;private var state:Any?=null;private var firstFailure:Throwable?=null
    private var phase=ConnectionOpeningPhase.OPENING
    private var exclusion=ConnectionOpeningExclusion.NOT_ACQUIRED
    private var closing=false;private var uncertain=false;private var preparing=0

    fun attachService(actual:Any)=synchronized(gate){check(service==null&&phase==ConnectionOpeningPhase.OPENING);service=actual}
    fun attachState(actual:Any)=synchronized(gate){check(service!=null&&state==null&&phase==ConnectionOpeningPhase.OPENING);state=actual}
    fun failure(primary:Throwable){synchronized(gate){if(firstFailure==null)firstFailure=primary}}
    internal fun originalFailureForTest():Throwable?=synchronized(gate){firstFailure}
    internal fun closeCancellation():java.util.concurrent.CancellationException?=synchronized(gate){closeCancellation}
    fun snapshot()=synchronized(gate){ConnectionOpeningSnapshot(id,phase,resources.count{(it.actual!=null||it.privateOpening!=null||it.probeOpening!=null)&&!it.confirmed},
        resources.count{it.uncertain},resources.count{it.running},primary?.attempted==true,service!=null,state!=null,firstFailure!=null,exclusion)}

    /** Only trusted private directories. Existing parent resolves spelling aliases; leaf
     * symlinks are refused. This is not a hostile same-UID rename/hardlink sandbox. */
    fun claimDirectory(directory:Path):Path {
        synchronized(gate){check(service!=null&&state!=null&&key==null&&!closing&&phase==ConnectionOpeningPhase.OPENING);preparing++}
        try{
        val absolute=directory.toAbsolutePath().normalize()
        val parent=absolute.parent?:throw ConnectionException(ConnectionCode.INVALID)
        privateMode(parent)
        if(Files.isSymbolicLink(absolute))throw ConnectionException(ConnectionCode.INVALID)
        val canonical=parent.toRealPath().resolve(absolute.fileName)
        claims.reserve(canonical,this) // BEFORE any owner descriptor, including failed tryLock
        synchronized(gate){key=canonical}
        return canonical
        }finally{synchronized(gate){preparing--}}
    }
    private fun privateMode(path:Path){
        if(Files.isSymbolicLink(path)||!Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS)||
            Files.getPosixFilePermissions(path,LinkOption.NOFOLLOW_LINKS).any{it.name.startsWith("GROUP")||it.name.startsWith("OTHERS")})
            throw ConnectionException(ConnectionCode.INVALID)
    }
    private fun reserve(main:Boolean):Resource=synchronized(gate){
        check(service!=null&&state!=null&&key!=null&&!closing&&!uncertain)
        if(resources.size>=16)throw ConnectionException(ConnectionCode.LIMIT)
        if(main)check(primary==null)
        Resource(main).also{it.running=true;resources.add(it);if(main)primary=it}
    }
    private fun acquire(path:Path,options:Set<OpenOption>,main:Boolean):Resource {
        val resource=reserve(main)
        try{
            io.channel(path,options){actual->synchronized(gate){check(resource.actual==null);resource.actual=actual}}
            check(resource.actual!=null)
            return resource
        }catch(error:Throwable){
            // A provider may throw AFTER capture. Never drop that actual descriptor or
            // assume a failed acquisition had no effect because no value was returned.
            synchronized(gate){resource.running=false;resource.uncertain=true;uncertain=true;phase=ConnectionOpeningPhase.HELD}
            failure(error);throw error
        }
    }
    fun acquirePrimary(path:Path){
        val resource=acquire(path,setOf(StandardOpenOption.CREATE,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS),true)
        try{
            val lease=checkNotNull(resource.actual).tryLock()?:throw ConnectionException(ConnectionCode.LOCKED)
            synchronized(gate){resource.lease=lease;exclusion=ConnectionOpeningExclusion.HELD}
        }catch(error:Throwable){
            // Most importantly OverlappingFileLockException: closing this duplicate FD
            // could release ANOTHER same-process owner's POSIX lock. Keep it, do not retry.
            synchronized(gate){resource.uncertain=true;uncertain=true;phase=ConnectionOpeningPhase.HELD;exclusion=ConnectionOpeningExclusion.UNKNOWN}
            failure(error)
            if(error is OverlappingFileLockException)throw ConnectionException(ConnectionCode.LOCKED)
            throw error
        }finally{synchronized(gate){resource.running=false}}
    }
    /** Gate-backed mode keeps actual partial channels in this SAME opening owner. */
    fun acquirePrivatePrimary(member:PrivateIoMember){
        val resource=reserve(true)
        try{
            val file=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){actual->
                synchronized(gate){check(resource.privateOpening==null);resource.privateOpening=actual}
            }
            synchronized(gate){resource.privateFile=file;exclusion=ConnectionOpeningExclusion.HELD}
        }catch(primary:Throwable){
            synchronized(gate){resource.uncertain=true;uncertain=true;phase=ConnectionOpeningPhase.HELD;exclusion=ConnectionOpeningExclusion.UNKNOWN}
            failure(primary);throw primary
        }finally{synchronized(gate){resource.running=false}}
    }
    fun bindPrivateStore(member:PrivateIoMember,actualService:Any):PrivateIoStoreBinding {
        val file=synchronized(gate){check(service===actualService);checkNotNull(primary?.privateFile)}
        return member.bindStore(file,actualService)
    }
    private fun <T> privateOperation(action:(Resource)->T):T {
        val resource=reserve(false);var original:Throwable?=null
        try{return action(resource)}catch(primary:Throwable){original=primary;failure(primary);throw primary}
        finally{
            synchronized(gate){resource.running=false}
            if(closeOnce(resource))synchronized(gate){resources.remove(resource)}
            else if(original==null){closeCancellation()?.let{throw it};throw IOException("Connections private auxiliary closure unconfirmed")}
        }
    }
    fun privateProbe(member:PrivateIoMember,name:String):PrivateIoProbe = privateOperation{resource->
        member.probe(name){actual->synchronized(gate){check(resource.probeOpening==null);resource.probeOpening=actual}}
    }
    fun <T> privateFile(member:PrivateIoMember,name:String,purpose:PrivateIoFilePurpose,action:(PrivateIoFile)->T):T = privateOperation{resource->
        val file=member.claimFile(name,purpose){actual->synchronized(gate){check(resource.privateOpening==null);resource.privateOpening=actual}}
        synchronized(gate){resource.privateFile=file};action(file)
    }
    fun privateForce(member:PrivateIoMember)=privateOperation{resource->
        member.forceDirectory{actual->synchronized(gate){check(resource.privateOpening==null);resource.privateOpening=actual}}
    }
    fun privateReplace(member:PrivateIoMember,source:PrivateIoFile,name:String)=privateOperation{resource->
        member.replace(source,name){actual->synchronized(gate){check(resource.privateOpening==null);resource.privateOpening=actual}}
    }
    fun completed()=synchronized(gate){check(!closing&&!uncertain&&firstFailure==null&&exclusion==ConnectionOpeningExclusion.HELD);phase=ConnectionOpeningPhase.OPEN}
    fun <T> query(path:Path,options:Set<OpenOption>,action:(FileChannel)->T):T {
        val resource=acquire(path,options,false)
        synchronized(gate){resource.running=true}
        var original:Throwable?=null
        try{return action(checkNotNull(resource.actual))}
        catch(error:Throwable){original=error;failure(error);throw error}
        finally{
            synchronized(gate){resource.running=false}
            if(closeOnce(resource))synchronized(gate){resources.remove(resource)}
            else if(original==null){closeCancellation()?.let{throw it};throw IOException("Connections auxiliary descriptor close unconfirmed")}
            // Existing caller primary (including cancellation) is never replaced.
        }
    }
    fun readBounded(path:Path,max:Int):ByteArray {
        require(max in 0..32*1024*1024)
        return query(path,setOf(StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)){actual->
            val n=actual.size();if(n !in 0..max.toLong())throw ConnectionException(ConnectionCode.CORRUPT)
            val bytes=java.nio.ByteBuffer.allocate(n.toInt())
            while(bytes.hasRemaining())if(actual.read(bytes)<=0)throw IOException("Connections read truncated/zero progress")
            bytes.array()
        }
    }
    fun writeNew(path:Path,bytes:ByteArray){
        require(bytes.size<=32*1024*1024)
        query(path,setOf(StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)){actual->
            val buffer=java.nio.ByteBuffer.wrap(bytes)
            while(buffer.hasRemaining())if(actual.write(buffer)<=0)throw IOException("Connections write zero progress")
            actual.force(true)
        }
    }
    fun force(directory:Path)=query(directory,setOf(StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)){it.force(true)}
    private fun closeOnce(resource:Resource):Boolean {
        synchronized(gate){
            if(resource.confirmed)return true
            if(resource.attempted||resource.uncertain||resource.running)return false
            resource.attempted=true
        }
        return try{
            val result=when{
                resource.privateOpening!=null->checkNotNull(resource.privateOpening).close()
                resource.probeOpening!=null->checkNotNull(resource.probeOpening).close()
                resource.actual!=null->{io.close(checkNotNull(resource.actual));Outcome.Success(Unit)}
                else->throw IOException("Actual resource capture unavailable")
            }
            if(result is Outcome.Failed)throw IOException("Actual private resource closure held")
            synchronized(gate){resource.confirmed=true};true
        }catch(error:Throwable){
            synchronized(gate){resource.uncertain=true;uncertain=true;phase=ConnectionOpeningPhase.HELD
                if(error is java.util.concurrent.CancellationException)closeCancellation=error
                if(resource.primary)exclusion=ConnectionOpeningExclusion.UNKNOWN}
            failure(error);false
        }
    }
    /** ONE recorded native close. No earlier FileLock.release, isOpen/isValid inference,
     * raw retry or no-op upgrade. Snapshot monitor stays responsive while close blocks. */
    fun closeLocal():ConnectionOpeningClose=synchronized(closeExecutor){
        val captured=synchronized(gate) capture@{
            if(phase==ConnectionOpeningPhase.CLOSED)return@capture null
            closing=true
            if(uncertain||preparing!=0||resources.any{it.running})return ConnectionOpeningClose.HELD
            phase=ConnectionOpeningPhase.CLOSING;resources.toList()
        }?:return ConnectionOpeningClose.RELEASED
        for(resource in captured.filter{!it.primary})if(!closeOnce(resource))return ConnectionOpeningClose.HELD
        if(synchronized(gate){resources.any{!it.primary&&!it.confirmed}})return ConnectionOpeningClose.HELD
        for(resource in captured.filter{it.primary})if(!closeOnce(resource))return ConnectionOpeningClose.HELD
        val originalKey=synchronized(gate){key}
        try{
            originalKey?.let{claims.release(it,this)}
            claims.releaseOpening(reservation,this)
            retired(this)
            synchronized(gate){exclusion=if(primary==null)ConnectionOpeningExclusion.NOT_ACQUIRED else ConnectionOpeningExclusion.RELEASED;phase=ConnectionOpeningPhase.CLOSED}
            ConnectionOpeningClose.RELEASED
        }catch(error:Throwable){failure(error);synchronized(gate){uncertain=true;phase=ConnectionOpeningPhase.HELD;exclusion=ConnectionOpeningExclusion.UNKNOWN};ConnectionOpeningClose.HELD}
    }
}
