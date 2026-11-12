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
internal class FileHelperJournal private constructor(private val parent: Path, private val fixture: Boolean,
    private val fault: (CommitPoint)->Unit) : SshAdmissionJournal {
    internal enum class CommitPoint { TEMP_FORCED, RENAMED, DIRECTORY_FORCED }
    private val directory=parent.resolve("terminal-ssh-owner")
    private val anchor=parent.resolve("terminal-ssh-owner.anchor")
    private val anchorNext=parent.resolve("terminal-ssh-owner.anchor.next")
    private val lockPath=parent.resolve("terminal-ssh-owner.lock")
    private val state=directory.resolve("state-v1.bin")
    private val next=directory.resolve("state-v1.next")
    private val mutex=Any()
    private val channel:FileChannel
    private val lease:java.nio.channels.FileLock
    private var records:Map<String,HelperJournalRecord> = emptyMap()
    private var revision=0L
    private var poisoned=false
    private var closed=false
    init {
        privateDirectory(parent)
        channel=FileChannel.open(lockPath,setOf(StandardOpenOption.CREATE,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS),permissions(false))
        try {
            privateFile(lockPath)
            lease=channel.tryLock()?:throw IOException("Helper store already owned")
        } catch(e:Exception){channel.close();throw IOException("Helper store lock unavailable",e)}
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
        }catch(e:Exception){lease.release();channel.close();throw IOException("Helper state blocked; no reset",e)}
    }
    fun snapshot():HelperRecoverySnapshot=synchronized(mutex){
        HelperRecoverySnapshot(revision,Collections.unmodifiableList(records.values.toList()),poisoned)
    }
    fun transact(expectedRevision:Long,record:HelperJournalRecord):HelperPersistResult=synchronized(mutex){
        if(closed||poisoned)return HelperPersistResult.Uncertain(revision)
        if(expectedRevision!=revision)return HelperPersistResult.RefusedNoWrite("Helper local revision changed")
        val candidate:Map<String,HelperJournalRecord>
        try {
            val frozen=HelperJournalRecords.advance(records[record.key],record)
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
    fun closeLocalLock():HelperJournalCloseResult=synchronized(mutex){
        if(closed)return HelperJournalCloseResult.ReleasedLocalLock
        if(poisoned||records.values.any{holds(it)})return HelperJournalCloseResult.Held
        closeChannels();HelperJournalCloseResult.ReleasedLocalLock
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
    private fun closeChannels(){lease.release();channel.close();closed=true}
    /** Only stores opened by the INTERNAL owned-host-fixture factory can simulate process
     * loss of this local lock. No transport exists in that fixture, no remote close authority. */
    internal fun closeFixtureLock()=synchronized(mutex){check(fixture);if(!closed)closeChannels()}
    private fun writeAnchor(value:String){
        FileChannel.open(anchorNext,setOf(StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS),permissions(false)).use{
            writeAll(it,value.toByteArray(Charsets.US_ASCII));it.force(true)
        }
        Files.move(anchorNext,anchor,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);force(parent)
    }
    private fun writeState(value:Map<String,HelperJournalRecord>,rev:Long){
        val bytes=encode(value,rev)
        FileChannel.open(next,setOf(StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS),permissions(false)).use{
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
        internal fun openApplication(parent:Path):FileHelperJournal=FileHelperJournal(parent,false,{})
        internal fun openFixture(parent:Path,fault:(CommitPoint)->Unit={}):FileHelperJournal=FileHelperJournal(parent,true,fault)
        private fun permissions(directory:Boolean)=PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(if(directory)"rwx------" else "rw-------"))
        private fun privateDirectory(path:Path){
            if(Files.isSymbolicLink(path)||!Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS)||Files.getPosixFilePermissions(path)!=PosixFilePermissions.fromString("rwx------"))throw IOException("Owned private directory required")
        }
        private fun privateFile(path:Path){
            if(Files.isSymbolicLink(path)||!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS)||Files.getPosixFilePermissions(path)!=PosixFilePermissions.fromString("rw-------")||Files.getOwner(path,LinkOption.NOFOLLOW_LINKS)!=Files.getOwner(path.parent,LinkOption.NOFOLLOW_LINKS))throw IOException("Owned private file required")
        }
        private fun readBounded(path:Path,max:Int):ByteArray=FileChannel.open(path,setOf(StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)).use{c->
            val n=c.size();if(n !in 0..max.toLong())throw IOException("Helper file bound")
            val b=ByteBuffer.allocate(n.toInt());while(b.hasRemaining())if(c.read(b)<0)throw IOException("Helper truncated file");b.array()
        }
        private fun writeAll(c:FileChannel,bytes:ByteArray){val b=ByteBuffer.wrap(bytes);while(b.hasRemaining())c.write(b)}
        private fun force(path:Path){FileChannel.open(path,StandardOpenOption.READ).use{it.force(true)}}
    }
}
