// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.ssh

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.remote.*
import java.io.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.*
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.Collections

/** Actual private durable metadata. The Android factory supplies the trusted noBackup
 * parent; no public UI File/Location constructor. All methods doing IO run on an IO owner.
 * Store lock contains only validation/fs IO, never issuer/caller/network callbacks. */
internal class FileHelperJournal internal constructor(private val parent: Path, private val opening: HelperJournalOpening,
    private val fixture: Boolean, private val fault: (CommitPoint)->Unit) : HelperJournalStore {
    internal enum class CommitPoint { TEMP_FORCED, RENAMED, DIRECTORY_FORCED }
    private val directory=parent.resolve("terminal-ssh-owner")
    private val anchor=parent.resolve("terminal-ssh-owner.anchor")
    private val anchorNext=parent.resolve("terminal-ssh-owner.anchor.next")
    private val lockPath=parent.resolve("terminal-ssh-owner.lock")
    private val state=directory.resolve("state-v1.bin")
    private val next=directory.resolve("state-v1.next")
    private val mutex=Any()
    private val lockChannel: HelperJournalOpening.Resource
    private val lockLease: HelperJournalOpening.Resource
    private var records:Map<String,HelperJournalRecord> = emptyMap()
    private var revision=0L
    @Volatile private var poisoned=false
    @Volatile private var closed=false
    init {
        opening.attach(this) // actual partial store captured BEFORE any filesystem acquisition
        privateDirectory(parent)
        lockChannel=opening.acquireChannel(lockPath,setOf(StandardOpenOption.CREATE,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS),permissions(false),true)
        privateFile(lockPath)
        lockLease=opening.acquireLock(lockChannel)
        try {
            if(Files.exists(anchorNext,LinkOption.NOFOLLOW_LINKS))throw IOException("Unfinished helper initialization")
            val a=Files.exists(anchor,LinkOption.NOFOLLOW_LINKS)
            val d=Files.exists(directory,LinkOption.NOFOLLOW_LINKS)
            if(!a&&!d) {
                writeAnchor("INITIALIZING\n")
                Files.createDirectory(directory,permissions(true));force(parent)
                writeState(emptyMap(),0)
                writeAnchor("READY1\n")
            } else {
                if(!a||!d)throw IOException("Missing initialized helper state; never reset")
                privateFile(anchor);privateDirectory(directory)
                if(Files.getOwner(directory,LinkOption.NOFOLLOW_LINKS)!=Files.getOwner(parent,LinkOption.NOFOLLOW_LINKS))throw IOException("Private root owner mismatch")
                if(Files.size(anchor)!=7L||readBounded(anchor,7).toString(Charsets.US_ASCII)!="READY1\n")throw IOException("Incomplete helper initialization")
                if(Files.exists(next,LinkOption.NOFOLLOW_LINKS))throw IOException("Unfinished helper commit")
                load()
            }
        }catch(e:Exception){throw IOException("Helper state blocked; no reset",e)}
    }
    override fun snapshot():HelperRecoverySnapshot=synchronized(mutex){
        HelperRecoverySnapshot(revision,Collections.unmodifiableList(records.values.toList()),poisoned)
    }
    /** Pure fail-closed gate on THIS actual shared store. No FS/mutex acquisition on
     * current-authority paths; one cohort's poison immediately blocks all cohorts.
     * This is neither a persistence receipt nor authority to reconstruct an owner. */
    override fun allowsNewControl():Boolean = !poisoned&&!closed
    override fun transact(expectedRevision:Long,record:HelperJournalRecord):HelperPersistResult {
        // Own a possibly adversarial caller collection BEFORE the store mutex/aggregate.
        val owned=try{HelperJournalRecords.freeze(record)}catch(_:Exception){return HelperPersistResult.RefusedNoWrite("Invalid bounded helper metadata")}
        return synchronized(mutex){
        if(closed||poisoned)return HelperPersistResult.Uncertain(revision)
        if(expectedRevision!=revision)return HelperPersistResult.RefusedNoWrite("Helper local revision changed")
        val candidate:Map<String,HelperJournalRecord>
        try {
            val frozen=HelperJournalRecords.advance(records[owned.key],owned)
            if(record.key !in records && records.size>=MAX_RECORDS)return HelperPersistResult.RefusedNoWrite("Helper record capacity")
            candidate=LinkedHashMap(records).also{it[record.key]=frozen}
            validateRelations(candidate)
            // Size/bounds before opening temp or making any persistent change.
            encode(candidate,revision+1)
        }catch(_:Exception){return HelperPersistResult.RefusedNoWrite("Invalid helper metadata/transition/capacity")}
        try {
            if(revision==Long.MAX_VALUE)return HelperPersistResult.RefusedNoWrite("Helper revision exhausted")
            writeState(candidate,revision+1);records=candidate;revision++
            HelperPersistResult.Committed(revision)
        }catch(_:Exception){poisoned=true;HelperPersistResult.Uncertain(revision)}
        }
    }
    /** Namespace updates preserve received/consumed knowledge across later UNKNOWN phases. */
    override fun persist(record:NamespaceJournalRecord):Outcome<Unit> = synchronized(mutex){
        val key="namespace:${record.id}"
        val old=records[key] as? HelperJournalRecord.Namespace
        when(transact(revision,HelperJournalRecords.namespace(old,record))){
            is HelperPersistResult.Committed->Outcome.Success(Unit)
            is HelperPersistResult.RefusedNoWrite->Outcome.Failed(Failure(FailureCode.IO,"Helper journal metadata refused"))
            is HelperPersistResult.Uncertain->Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Helper journal uncertain; original custody held"))
        }
    }
    override fun closeLocalLock():HelperJournalCloseResult=synchronized(mutex){
        if(closed)return HelperJournalCloseResult.ReleasedLocalLock
        if(poisoned||records.values.any{holds(it)})return HelperJournalCloseResult.Held
        if(opening.closeStoreExclusion()) {closed=true;HelperJournalCloseResult.ReleasedLocalLock} else {poisoned=true;HelperJournalCloseResult.Held}
    }
    private fun holds(r:HelperJournalRecord):Boolean=when(r){
        // Native/remote work is not retired merely because local transport closed.
        // H3S must add an actual custody-transfer/remote disposition before releasing this.
        is HelperJournalRecord.Open->r.startMayHaveEffect || r.stage !in setOf(HelperStartStage.NO_SEND_REFUSED,HelperStartStage.LOCAL_RETIRED)
        is HelperJournalRecord.Directory->!r.retired
        is HelperJournalRecord.InputWindow->r.pending.isNotEmpty()||r.firstUnknown!=null
        is HelperJournalRecord.Namespace->!r.retired&&r.value.phase!=NamespaceJournalPhase.SCOPE_RELEASED
        is HelperJournalRecord.Reference->r.count!=0
        is HelperJournalRecord.Observation->false
    }
    /** Only stores opened by the INTERNAL owned-host-fixture factory can simulate process
     * loss of this local lock. No transport exists in that fixture, no remote close authority. */
    internal fun closeFixtureLock()=synchronized(mutex){check(fixture);if(!closed){if(!opening.closeStoreExclusion()){poisoned=true;throw IOException("Fixture journal resources remain held")};closed=true}}
    internal fun openingCustody()=opening.snapshot()
    private fun writeAnchor(value:String){
        opening.withChannel(anchorNext,setOf(StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS),permissions(false)){
            writeAll(it,value.toByteArray(Charsets.US_ASCII));it.force(true)
        }
        Files.move(anchorNext,anchor,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);force(parent)
    }
    private fun writeState(value:Map<String,HelperJournalRecord>,rev:Long){
        val bytes=encode(value,rev)
        opening.withChannel(next,setOf(StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS),permissions(false)){
            writeAll(it,bytes);it.force(true)
        }
        if(fixture)fault(CommitPoint.TEMP_FORCED)
        Files.move(next,state,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
        if(fixture)fault(CommitPoint.RENAMED)
        force(directory)
        if(fixture)fault(CommitPoint.DIRECTORY_FORCED)
    }
    private fun encode(value:Map<String,HelperJournalRecord>,rev:Long):ByteArray {
        require(value.size<=MAX_RECORDS&&rev>=0)
        val rows=ArrayList<ByteArray>(value.size);var size=20L+32
        for(r in value.values){val b=HelperJournalRecords.encode(r);size+=4+b.size;require(size<=MAX_BYTES);rows.add(b)}
        val body=ByteArrayOutputStream((size-32).toInt())
        DataOutputStream(body).use{o->o.writeInt(MAGIC);o.writeInt(1);o.writeLong(rev);o.writeInt(rows.size);rows.forEach{b->o.writeInt(b.size);o.write(b)}}
        val data=body.toByteArray();return data+MessageDigest.getInstance("SHA-256").digest(data)
    }
    private fun load(){
        privateFile(state);val data=readBounded(state,MAX_BYTES)
        if(data.size<52)throw IOException("Helper state truncated")
        val body=data.copyOfRange(0,data.size-32)
        if(!MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(body),data.copyOfRange(data.size-32,data.size)))throw IOException("Helper checksum")
        val found=linkedMapOf<String,HelperJournalRecord>()
        DataInputStream(ByteArrayInputStream(body)).use{i->
            if(i.readInt()!=MAGIC||i.readInt()!=1)throw IOException("Helper schema")
            val rev=i.readLong();if(rev<0)throw IOException("Helper revision")
            val count=i.readInt();if(count !in 0..MAX_RECORDS)throw IOException("Helper count")
            repeat(count){val n=i.readInt();if(n !in 1..65536||n>i.available())throw IOException("Helper row bound")
                val r=HelperJournalRecords.decode(ByteArray(n).also{i.readFully(it)});if(found.put(r.key,r)!=null)throw IOException("Helper duplicate key")}
            if(i.available()!=0)throw IOException("Helper trailing bytes")
            validateRelations(found);revision=rev;records=found
        }
    }
    private fun validateRelations(value:Map<String,HelperJournalRecord>){
        require(value.values.count{it is HelperJournalRecord.Open}<=64)
        require(value.values.count{it is HelperJournalRecord.Directory}<=64)
        require(value.values.count{it is HelperJournalRecord.Namespace}<=256)
        value.values.forEach{r->when(r){
            is HelperJournalRecord.InputWindow->{val open=value["open:${r.identity.key}"] as? HelperJournalRecord.Open;require(open?.inputMayOccur==true&&open.startMayHaveEffect)}
            is HelperJournalRecord.Directory->require(value["open:${r.identity.key}"] is HelperJournalRecord.Open)
            is HelperJournalRecord.Reference->require(value["open:${r.identity.key}"] is HelperJournalRecord.Open)
            is HelperJournalRecord.Observation->require(value["open:${r.identity.key}"] is HelperJournalRecord.Open)
            else->Unit
        }}
    }
    companion object {
        const val MAX_BYTES=4*1024*1024;const val MAX_RECORDS=512;private const val MAGIC=0x4658484a
        private fun permissions(directory:Boolean)=PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(if(directory)"rwx------" else "rw-------"))
        private fun privateDirectory(path:Path){
            if(Files.isSymbolicLink(path)||!Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS)||Files.getPosixFilePermissions(path)!=PosixFilePermissions.fromString("rwx------"))throw IOException("Owned private directory required")
        }
        private fun privateFile(path:Path){
            if(Files.isSymbolicLink(path)||!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)||Files.getPosixFilePermissions(path)!=PosixFilePermissions.fromString("rw-------")||Files.getOwner(path,LinkOption.NOFOLLOW_LINKS)!=Files.getOwner(path.parent,LinkOption.NOFOLLOW_LINKS))throw IOException("Owned private file required")
        }
    }
    private fun readBounded(path:Path,max:Int):ByteArray=opening.withChannel(path,setOf(StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS),null){c->
            val n=c.size();if(n !in 0..max.toLong())throw IOException("Helper file bound")
            val b=ByteBuffer.allocate(n.toInt());while(b.hasRemaining())if(c.read(b)<=0)throw IOException("Helper truncated/zero-progress read");b.array()
        }
    private fun writeAll(c:FileChannel,bytes:ByteArray){val b=ByteBuffer.wrap(bytes);while(b.hasRemaining())if(c.write(b)<=0)throw IOException("Helper zero-progress write")}
    private fun force(path:Path){opening.withChannel(path,setOf(StandardOpenOption.READ),null){it.force(true)}}
}

internal data class HelperJournalOpeningSnapshot(val identity:Long,val actualResources:Int,val unconfirmed:Int,
    val hasPrimaryFailure:Boolean,val published:Boolean,val logicalHeld:Boolean)
internal sealed interface HelperJournalOpenResult {
    data class Ready(val journal:FileHelperJournal):HelperJournalOpenResult
    data class Held(val opening:HelperJournalOpeningSnapshot):HelperJournalOpenResult
    data class RefusedNoAllocation(val reason:String):HelperJournalOpenResult
}
/** Allocated/retained by ApplicationHelperOwners BEFORE any filesystem acquisition.
 * Host fixtures use this SAME resource owner, never an ephemeral throwing factory. */
internal class HelperJournalOpeningOwner private constructor(private val fixture:Boolean,
    private val channels:(Path,Set<OpenOption>,java.nio.file.attribute.FileAttribute<*>?)->FileChannel,
    private val fault:(FileHelperJournal.CommitPoint)->Unit,
    private val modeClaims:HelperJournalModeClaims) {
    private val lock=Any();private val openings=linkedMapOf<Path,HelperJournalOpening>();private var serial=0L
    fun open(parent:Path):HelperJournalOpenResult {
        val key=parent.toAbsolutePath().normalize()
        val opening=synchronized(lock){
            openings[key]?.let{return HelperJournalOpenResult.Held(it.snapshot())}
            if(openings.size>=8)return HelperJournalOpenResult.RefusedNoAllocation("Helper opening custody capacity")
            HelperJournalOpening(++serial,channels,modeClaims).also{openings[key]=it}
        }
        if(!opening.reserveLegacyMode()){
            synchronized(lock){check(openings.remove(key)===opening)}
            return HelperJournalOpenResult.RefusedNoAllocation("Original helper journal mode remains held")
        }
        return try {
            val journal=FileHelperJournal(key,opening,fixture,fault)
            opening.publish();HelperJournalOpenResult.Ready(journal)
        }catch(primary:Exception){opening.fail(primary);opening.closeStoreExclusion();HelperJournalOpenResult.Held(opening.snapshot())}
    }
    fun inspection():List<HelperJournalOpeningSnapshot>{val list=synchronized(lock){openings.values.toList()};return list.map{it.snapshot()}}
    internal fun fixturePrimaryFailures():List<Throwable>{check(fixture);val list=synchronized(lock){openings.values.toList()};return list.mapNotNull{it.primaryFailure()}}
    companion object {
        fun application()=HelperJournalOpeningOwner(false,::nativeChannel,{},HelperJournalModeClaims.process)
        fun fixture(channels:(Path,Set<OpenOption>,java.nio.file.attribute.FileAttribute<*>?)->FileChannel=::nativeChannel,
            fault:(FileHelperJournal.CommitPoint)->Unit={},modeClaims:HelperJournalModeClaims=HelperJournalModeClaims()):HelperJournalOpeningOwner=HelperJournalOpeningOwner(true,channels,fault,modeClaims)
        private fun nativeChannel(path:Path,options:Set<OpenOption>,attribute:java.nio.file.attribute.FileAttribute<*>?):FileChannel=
            if(attribute==null)FileChannel.open(path,options) else FileChannel.open(path,options,attribute)
    }
}
/** Registry keeps actual FileChannel/FileLock references after every failed close/release.
 * No isOpen/isValid/no-op retry upgrades confirmation. A post-effect failure may already
 * have released kernel exclusion: logical ownership remains HELD, not a kernel-lock claim. */
internal class HelperJournalOpening(private val id:Long,
    private val channels:(Path,Set<OpenOption>,java.nio.file.attribute.FileAttribute<*>?)->FileChannel,
    private val modeClaims:HelperJournalModeClaims) {
    internal class Resource(val main:Boolean,val isLock:Boolean=false) {
        var actual:Any?=null;var close:(()->Unit)?=null;var state=0 //0 reserved/open,1 closing,2 confirmed,3 unconfirmed
        var failure:Throwable?=null
    }
    private val gate=Any();private val resources=mutableListOf<Resource>()
    private var primary:Throwable?=null;private var published=false;private var released=false
    private var actualJournal:FileHelperJournal?=null
    private var modeHeld=false
    fun reserveLegacyMode():Boolean {
        if(!modeClaims.reserveLegacy(this))return false
        synchronized(gate){check(!modeHeld&&!released&&resources.isEmpty());modeHeld=true}
        return true
    }
    fun attach(actual:FileHelperJournal){synchronized(gate){check(actualJournal==null);actualJournal=actual}}
    private fun reserve(main:Boolean,isLock:Boolean=false):Resource=synchronized(gate){
        if(released||resources.size>=16)throw IOException("Helper resource custody capacity")
        Resource(main,isLock).also{resources.add(it)}
    }
    fun acquireChannel(path:Path,options:Set<OpenOption>,attribute:java.nio.file.attribute.FileAttribute<*>?,main:Boolean=false):Resource {
        val r=reserve(main)
        try {val actual=channels(path,options,attribute);synchronized(gate){r.actual=actual;r.close={actual.close()}};return r}
        catch(error:Throwable){synchronized(gate){r.state=3;r.failure=error};fail(error);throw error}
    }
    fun acquireLock(channel:Resource):Resource {
        val r=reserve(true,true)
        try {val actual=(channel.actual as FileChannel).tryLock()?:throw IOException("Helper journal already owned")
            synchronized(gate){r.actual=actual;r.close={actual.release()}};return r}
        catch(error:Throwable){
            // No returned FileLock is NOT evidence that an arbitrary failing provider had no effect.
            synchronized(gate){r.state=3;r.failure=error};fail(error);throw error
        }
    }
    fun fail(error:Throwable){synchronized(gate){if(primary==null)primary=error}}
    fun publish(){synchronized(gate){published=true}}
    internal fun primaryFailure():Throwable?=synchronized(gate){primary}
    fun snapshot()=synchronized(gate){HelperJournalOpeningSnapshot(id,resources.count{it.actual!=null&&it.state!=2},resources.count{it.state==3},primary!=null,published,!released)}
    private fun closeOnce(r:Resource):Boolean {
        val action=synchronized(gate){when(r.state){2->return true;1,3->return false;else->{r.state=1;r.close}}}
        if(action==null){synchronized(gate){r.state=3};return false}
        return try {action();synchronized(gate){r.state=2};true}
        catch(error:Throwable){synchronized(gate){r.state=3;r.failure=error};fail(error);false}
    }
    fun <T> withChannel(path:Path,options:Set<OpenOption>,attribute:java.nio.file.attribute.FileAttribute<*>?,action:(FileChannel)->T):T {
        val r=acquireChannel(path,options,attribute)
        var original:Throwable?=null
        try {return action(r.actual as FileChannel)}catch(error:Throwable){original=error;fail(error);throw error}
        finally {
            val done=closeOnce(r)
            if(done)synchronized(gate){resources.remove(r)}
            else if(original==null)throw IOException("Helper auxiliary channel close unconfirmed; actual resource retained")
        }
    }
    fun closeStoreExclusion():Boolean {
        val aux=synchronized(gate){resources.filter{!it.main}}
        for(r in aux)closeOnce(r)
        // NEVER intentionally release primary exclusion while another resource is uncertain.
        if(synchronized(gate){resources.any{!it.main&&it.state!=2}})return false
        val locks=synchronized(gate){resources.filter{it.isLock}}
        for(r in locks)if(!closeOnce(r))return false
        val channels=synchronized(gate){resources.filter{it.main&&!it.isLock}}
        for(r in channels)if(!closeOnce(r))return false
        val releaseMode=synchronized(gate){released=true;modeHeld.also{modeHeld=false}}
        if(releaseMode)modeClaims.releaseLegacy(this)
        return true
    }
}
