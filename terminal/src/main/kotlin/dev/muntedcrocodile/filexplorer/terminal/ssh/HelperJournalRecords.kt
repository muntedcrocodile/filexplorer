// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.ssh

import dev.muntedcrocodile.filexplorer.remote.NamespaceJournalPhase
import dev.muntedcrocodile.filexplorer.remote.NamespaceJournalRecord
import dev.muntedcrocodile.filexplorer.terminal.strictUtf8
import dev.muntedcrocodile.filexplorer.terminal.NativeProtocol
import java.io.*
import java.util.Collections
import java.util.UUID

/** Private metadata, never executable commands, input bytes/hashes or transcripts. */
internal data class HelperIdentity(val domain: String, val open: String) {
    init { require(UUID.fromString(domain).toString()==domain && UUID.fromString(open).toString()==open) }
    val key: String get() = "$domain:$open"
}
internal enum class HelperStartStage { ADMITTED, CONNECT_MAY_HAVE_EFFECT, AUTH_MAY_HAVE_EFFECT,
    SUBSYSTEM_MAY_HAVE_EFFECT, NAMESPACE_MAY_HAVE_EFFECT, HELLO_MAY_HAVE_EFFECT,
    START_MAY_HAVE_EFFECT, READY, CONTROL_LOST, OUTER_LOST, LOCAL_RETIRED, NO_SEND_REFUSED, UNKNOWN }
internal enum class HelperInputState { MAY_SEND, SUBMITTED, MISSING_RESULT, FULL, UNKNOWN }
internal enum class HelperInputAck { NONE, MAY_SEND, CONSUMED }
internal data class HelperInputMetadata(val id: Long, val origin: Int, val length: Int,
    val state: HelperInputState, val ack: HelperInputAck = HelperInputAck.NONE)
internal enum class HelperDirectoryStage { WAITING_INPUT, SENDING, SENT, QUEUED, FINAL, UNKNOWN, LOCAL_NO_SEND }
internal sealed interface HelperJournalRecord {
    val key: String
    data class Open(val identity: HelperIdentity, val endpointId: String, val policyHex: String,
        val policyGeneration: Long, val stage: HelperStartStage,
        val startMayHaveEffect: Boolean=false, val inputMayOccur: Boolean=false,
        val outerIncarnation: String="", val nativeId: String="") : HelperJournalRecord {
        override val key get()="open:${identity.key}"
    }
    data class InputWindow(val identity: HelperIdentity, val highWater: Long, val retiredThrough: Long,
        val firstUnknown: Long?, val pending: List<HelperInputMetadata>) : HelperJournalRecord {
        override val key get()="input:${identity.key}"
    }
    data class Directory(val identity: HelperIdentity, val id: Long, val navigation: String,
        val request: String, val priorInput: Long, val stage: HelperDirectoryStage,
        val finalBody: String="", val consumed: Boolean=false, val retired: Boolean=false) : HelperJournalRecord {
        override val key get()="cd:${identity.key}:$id"
    }
    data class Namespace(val value: NamespaceJournalRecord, val knownReceipt: String=value.receiptHex,
        val consumed: Boolean=value.phase==NamespaceJournalPhase.CONSUMED,
        val retired: Boolean=value.phase==NamespaceJournalPhase.RETIRED) : HelperJournalRecord {
        override val key get()="namespace:${value.id}"
    }
    data class Reference(val identity: HelperIdentity, val reference: String, val count: Int) : HelperJournalRecord {
        override val key get()="ref:${identity.key}:$reference"
    }
    data class Observation(val identity: HelperIdentity, val sequence: Long, val epoch: Long,
        val nativeReport: String) : HelperJournalRecord {
        override val key get()="observed:${identity.key}"
    }
}
internal sealed interface HelperPersistResult {
    data class Committed(val revision: Long) : HelperPersistResult
    data class RefusedNoWrite(val reason: String) : HelperPersistResult
    data class Uncertain(val lastKnownRevision: Long) : HelperPersistResult
}
internal data class HelperRecoverySnapshot(val revision: Long, val records: List<HelperJournalRecord>, val poisoned: Boolean)
internal sealed interface HelperJournalCloseResult {
    data object ReleasedLocalLock : HelperJournalCloseResult
    data object Held : HelperJournalCloseResult
}

/** Validates BEFORE encoding, with immutable copies. Not an authority/receipt issuer. */
internal object HelperJournalRecords {
    const val LIMIT=999999999L
    private fun text(s:String,n:Int) { strictUtf8(s,n);require('\u0000' !in s) }
    private fun hex(s:String,n:Int,empty:Boolean=false) { require((empty&&s.isEmpty() || s.length==n) && s.all{it in "0123456789abcdef"}) }
    fun freeze(r:HelperJournalRecord):HelperJournalRecord {
        text(r.key,256)
        when(r) {
            is HelperJournalRecord.Open -> {
                text(r.endpointId,256);require(r.endpointId.isNotEmpty());hex(r.policyHex,32);require(r.policyGeneration>0)
                hex(r.outerIncarnation,64,true);hex(r.nativeId,16,true)
                require(r.startMayHaveEffect==r.inputMayOccur)
                if(r.stage in setOf(HelperStartStage.START_MAY_HAVE_EFFECT,HelperStartStage.READY))require(r.startMayHaveEffect)
                if(r.stage==HelperStartStage.READY)require(r.outerIncarnation.isNotEmpty()&&r.nativeId.isNotEmpty())
                if(r.stage==HelperStartStage.NO_SEND_REFUSED)require(!r.startMayHaveEffect)
            }
            is HelperJournalRecord.InputWindow -> {
                require(r.highWater in 0..LIMIT && r.retiredThrough in 0..r.highWater && (r.firstUnknown==null || r.firstUnknown in 1..r.highWater))
                val owned=ArrayList<HelperInputMetadata>(64)
                val iterator=r.pending.iterator()
                while(iterator.hasNext()){require(owned.size<64);owned.add(iterator.next())}
                require(owned.map{it.id}.toSet().size==owned.size)
                owned.forEach { require(it.id in 1..r.highWater && it.origin in 0..5 && it.length in 0..16384)
                    require(it.ack==HelperInputAck.NONE || it.state==HelperInputState.FULL)
                    if(it.id<=r.retiredThrough)require(it.state!=HelperInputState.FULL||it.ack!=HelperInputAck.CONSUMED)
                }
                require(owned.sumOf{it.length.toLong()}<=1024*1024)
                return r.copy(pending=Collections.unmodifiableList(owned))
            }
            is HelperJournalRecord.Directory -> {
                require(r.id in 1..LIMIT && r.priorInput in 0..LIMIT);text(r.navigation,256);require(r.navigation.isNotEmpty())
                text(r.request,14000);require(r.request.startsWith("CD_REQUEST|${r.id}|") && r.request.all{it.code in 32..126} && r.request.count{it=='|'}==2)
                val fields=r.request.substringAfterLast('|').split(',');require(fields.size==8)
                hex(fields[0],16);(1..4).forEach{NativeProtocol.number(fields[it])};(6..7).forEach{NativeProtocol.path(fields[it])}
                // logical and physical source + target are 3 paths; native body has 8
                // comma fields: session/context/generation/epoch/sequence/logical/physical/target.
                NativeProtocol.path(fields[5])
                text(r.finalBody,20000);require(r.finalBody.all{it.code in 32..126} && '|' !in r.finalBody)
                require(!r.consumed || r.finalBody.isNotEmpty() || r.stage==HelperDirectoryStage.LOCAL_NO_SEND)
                require(!r.retired || r.consumed)
                if(r.stage==HelperDirectoryStage.FINAL)require(r.finalBody.isNotEmpty())
                if(r.finalBody.isNotEmpty())require(r.stage in setOf(HelperDirectoryStage.FINAL,HelperDirectoryStage.LOCAL_NO_SEND))
            }
            is HelperJournalRecord.Namespace -> {
                text(r.value.id,64);text(r.value.endpointId,256);require(r.value.id.isNotEmpty()&&r.value.endpointId.isNotEmpty())
                hex(r.value.requestHex,192,true);hex(r.value.receiptHex,416,true);hex(r.knownReceipt,416,true)
                require(r.value.receiptHex.isEmpty()||r.knownReceipt==r.value.receiptHex)
                require(!r.retired||r.consumed)
                if(r.consumed||r.retired)require(r.knownReceipt.isNotEmpty())
            }
            is HelperJournalRecord.Reference -> { text(r.reference,128);require(r.reference.isNotEmpty()&&r.count in 0..64) }
            is HelperJournalRecord.Observation -> { require(r.sequence in 1..LIMIT && r.epoch in 1..LIMIT);text(r.nativeReport,20000)
                require(r.nativeReport.all{it.code in 32..126} && r.nativeReport.count{it=='|'}==3) }
        }
        return r
    }
    fun advance(old:HelperJournalRecord?,next:HelperJournalRecord):HelperJournalRecord {
        val n=freeze(next);if(old==null)return n
        require(old::class==n::class && old.key==n.key)
        when {
            old is HelperJournalRecord.Open && n is HelperJournalRecord.Open -> {
                require(old.endpointId==n.endpointId&&old.policyHex==n.policyHex&&old.policyGeneration==n.policyGeneration)
                require(!old.startMayHaveEffect||n.startMayHaveEffect);require(!old.inputMayOccur||n.inputMayOccur)
                require(old.outerIncarnation.isEmpty()||old.outerIncarnation==n.outerIncarnation)
                require(old.nativeId.isEmpty()||old.nativeId==n.nativeId)
                if(old.stage in setOf(HelperStartStage.OUTER_LOST,HelperStartStage.UNKNOWN))require(n.stage in setOf(old.stage,HelperStartStage.UNKNOWN,HelperStartStage.LOCAL_RETIRED))
                if(old.stage==HelperStartStage.CONTROL_LOST)require(n.stage in setOf(old.stage,HelperStartStage.OUTER_LOST,HelperStartStage.UNKNOWN,HelperStartStage.LOCAL_RETIRED))
                if(old.stage in setOf(HelperStartStage.LOCAL_RETIRED,HelperStartStage.NO_SEND_REFUSED))require(n==old)
                if(old.stage.ordinal<=HelperStartStage.READY.ordinal)require(n.stage.ordinal>=old.stage.ordinal)
            }
            old is HelperJournalRecord.InputWindow && n is HelperJournalRecord.InputWindow -> {
                require(n.highWater>=old.highWater && n.retiredThrough>=old.retiredThrough)
                require(old.firstUnknown==null || n.firstUnknown!=null && n.firstUnknown<=old.firstUnknown)
                val current=n.pending.associateBy{it.id}
                old.pending.forEach { previous ->
                    val now=current[previous.id]
                    if(now==null)require(previous.state==HelperInputState.FULL&&previous.ack==HelperInputAck.CONSUMED&&previous.id<=n.retiredThrough)
                    else { require(now.origin==previous.origin&&now.length==previous.length)
                        if(previous.state in setOf(HelperInputState.FULL,HelperInputState.UNKNOWN))require(now.state==previous.state)
                        require(now.ack.ordinal>=previous.ack.ordinal)
                    }
                }
                n.pending.filter{it.id !in old.pending.map{p->p.id}}.forEach { require(it.id>old.highWater) }
            }
            old is HelperJournalRecord.Directory && n is HelperJournalRecord.Directory -> {
                require(old.navigation==n.navigation&&old.request==n.request&&old.priorInput==n.priorInput)
                require(old.finalBody.isEmpty()||old.finalBody==n.finalBody)
                require(!old.consumed||n.consumed);require(!old.retired||n.retired)
                if(old.finalBody.isNotEmpty())require(n.stage==HelperDirectoryStage.FINAL)
                if(old.stage==HelperDirectoryStage.LOCAL_NO_SEND)require(n.stage==old.stage)
            }
            old is HelperJournalRecord.Namespace && n is HelperJournalRecord.Namespace -> {
                require(old.value.endpointId==n.value.endpointId)
                require(old.value.requestHex.isEmpty()||old.value.requestHex==n.value.requestHex)
                require(old.knownReceipt.isEmpty()||old.knownReceipt==n.knownReceipt)
                require(!old.consumed||n.consumed);require(!old.retired||n.retired)
            }
            old is HelperJournalRecord.Observation && n is HelperJournalRecord.Observation ->
                require(n.sequence>old.sequence && n.epoch>=old.epoch || n==old)
        }
        return n
    }
    fun namespace(old:HelperJournalRecord.Namespace?,record:NamespaceJournalRecord)=HelperJournalRecord.Namespace(
        record,record.receiptHex.ifEmpty{old?.knownReceipt?:""},old?.consumed==true||record.phase==NamespaceJournalPhase.CONSUMED,
        old?.retired==true||record.phase==NamespaceJournalPhase.RETIRED)

    private fun DataOutputStream.string(s:String) { val b=strictUtf8(s,20000);writeInt(b.size);write(b) }
    private fun DataInputStream.string():String { val n=readInt();if(n !in 0..20000||n>available())throw IOException("Journal field bound")
        val b=ByteArray(n);readFully(b);return Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(b)).toString() }
    fun encode(record:HelperJournalRecord):ByteArray {
        val r=freeze(record);val b=ByteArrayOutputStream()
        DataOutputStream(b).use { o ->
            fun identity(i:HelperIdentity){o.string(i.domain);o.string(i.open)}
            when(r){
                is HelperJournalRecord.Open->{o.writeByte(1);identity(r.identity);o.string(r.endpointId);o.string(r.policyHex);o.writeLong(r.policyGeneration);o.writeInt(r.stage.ordinal);o.writeBoolean(r.startMayHaveEffect);o.writeBoolean(r.inputMayOccur);o.string(r.outerIncarnation);o.string(r.nativeId)}
                is HelperJournalRecord.InputWindow->{o.writeByte(2);identity(r.identity);o.writeLong(r.highWater);o.writeLong(r.retiredThrough);o.writeLong(r.firstUnknown?:0);o.writeInt(r.pending.size);r.pending.forEach{v->o.writeLong(v.id);o.writeInt(v.origin);o.writeInt(v.length);o.writeInt(v.state.ordinal);o.writeInt(v.ack.ordinal)}}
                is HelperJournalRecord.Directory->{o.writeByte(3);identity(r.identity);o.writeLong(r.id);o.string(r.navigation);o.string(r.request);o.writeLong(r.priorInput);o.writeInt(r.stage.ordinal);o.string(r.finalBody);o.writeBoolean(r.consumed);o.writeBoolean(r.retired)}
                is HelperJournalRecord.Namespace->{o.writeByte(4);o.string(r.value.id);o.string(r.value.endpointId);o.writeInt(r.value.phase.ordinal);o.string(r.value.requestHex);o.string(r.value.receiptHex);o.string(r.knownReceipt);o.writeBoolean(r.consumed);o.writeBoolean(r.retired)}
                is HelperJournalRecord.Reference->{o.writeByte(5);identity(r.identity);o.string(r.reference);o.writeInt(r.count)}
                is HelperJournalRecord.Observation->{o.writeByte(6);identity(r.identity);o.writeLong(r.sequence);o.writeLong(r.epoch);o.string(r.nativeReport)}
            }
        }
        require(b.size()<=65536);return b.toByteArray()
    }
    fun decode(bytes:ByteArray):HelperJournalRecord {
        if(bytes.size !in 1..65536)throw IOException("Journal record bound")
        DataInputStream(ByteArrayInputStream(bytes)).use { i ->
            fun identity()=HelperIdentity(i.string(),i.string())
            fun <T> ordinal(values:List<T>):T { val n=i.readInt();if(n !in values.indices)throw IOException("Journal enum");return values[n] }
            val r=when(i.readUnsignedByte()){
                1->HelperJournalRecord.Open(identity(),i.string(),i.string(),i.readLong(),ordinal(HelperStartStage.entries),i.readBoolean(),i.readBoolean(),i.string(),i.string())
                2->{val id=identity();val high=i.readLong();val retired=i.readLong();val unknown=i.readLong();val count=i.readInt();if(count !in 0..64)throw IOException("Input count")
                    HelperJournalRecord.InputWindow(id,high,retired,unknown.takeIf{it!=0L},List(count){HelperInputMetadata(i.readLong(),i.readInt(),i.readInt(),ordinal(HelperInputState.entries),ordinal(HelperInputAck.entries))})}
                3->HelperJournalRecord.Directory(identity(),i.readLong(),i.string(),i.string(),i.readLong(),ordinal(HelperDirectoryStage.entries),i.string(),i.readBoolean(),i.readBoolean())
                4->HelperJournalRecord.Namespace(NamespaceJournalRecord(i.string(),i.string(),ordinal(NamespaceJournalPhase.entries),i.string(),i.string()),i.string(),i.readBoolean(),i.readBoolean())
                5->HelperJournalRecord.Reference(identity(),i.string(),i.readInt())
                6->HelperJournalRecord.Observation(identity(),i.readLong(),i.readLong(),i.string())
                else->throw IOException("Journal record type")
            }
            if(i.available()!=0)throw IOException("Trailing journal record")
            return freeze(r)
        }
    }
}
