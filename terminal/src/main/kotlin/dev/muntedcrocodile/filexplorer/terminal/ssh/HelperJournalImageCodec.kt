// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.ssh

import dev.muntedcrocodile.filexplorer.remote.NamespaceJournalPhase
import java.io.*
import java.security.MessageDigest
import java.util.Collections

/** Existing v1 byte format only. Decoded values are historical metadata, not an
 * admission, live owner/channel or permission to release remote work. */
internal object HelperJournalImageCodec {
    const val MAX_BYTES=4*1024*1024
    const val MAX_RECORDS=512
    private const val MAGIC=0x4658484a
    data class Image(val revision:Long,val records:Map<String,HelperJournalRecord>)
    fun encode(value:Map<String,HelperJournalRecord>,revision:Long):ByteArray {
        require(value.size<=MAX_RECORDS&&revision>=0)
        validateRelations(value)
        val rows=ArrayList<ByteArray>(value.size);var size=20L+32
        for(record in value.values){val bytes=HelperJournalRecords.encode(record);size+=4+bytes.size;require(size<=MAX_BYTES);rows+=bytes}
        val buffer=ByteArrayOutputStream((size-32).toInt())
        DataOutputStream(buffer).use{out->out.writeInt(MAGIC);out.writeInt(1);out.writeLong(revision);out.writeInt(rows.size);rows.forEach{out.writeInt(it.size);out.write(it)}}
        val body=buffer.toByteArray();return body+MessageDigest.getInstance("SHA-256").digest(body)
    }
    fun decode(data:ByteArray):Image {
        require(data.size in 52..MAX_BYTES)
        val body=data.copyOfRange(0,data.size-32)
        require(MessageDigest.isEqual(MessageDigest.getInstance("SHA-256").digest(body),data.copyOfRange(data.size-32,data.size)))
        return DataInputStream(ByteArrayInputStream(body)).use{input->
            require(input.readInt()==MAGIC&&input.readInt()==1)
            val revision=input.readLong();require(revision>=0)
            val count=input.readInt();require(count in 0..MAX_RECORDS)
            val records=linkedMapOf<String,HelperJournalRecord>()
            repeat(count){
                val size=input.readInt();require(size in 1..65536&&size<=input.available())
                val record=HelperJournalRecords.decode(ByteArray(size).also{input.readFully(it)})
                require(records.put(record.key,record)==null)
            }
            require(input.available()==0);validateRelations(records)
            Image(revision,Collections.unmodifiableMap(records))
        }
    }
    fun validateRelations(value:Map<String,HelperJournalRecord>){
        require(value.values.count{it is HelperJournalRecord.Open}<=64)
        require(value.values.count{it is HelperJournalRecord.Directory}<=64)
        require(value.values.count{it is HelperJournalRecord.Namespace}<=256)
        for(record in value.values)when(record){
            is HelperJournalRecord.InputWindow->{val open=value["open:${record.identity.key}"] as? HelperJournalRecord.Open;require(open?.inputMayOccur==true&&open.startMayHaveEffect)}
            is HelperJournalRecord.Directory->require(value["open:${record.identity.key}"] is HelperJournalRecord.Open)
            is HelperJournalRecord.Reference->require(value["open:${record.identity.key}"] is HelperJournalRecord.Open)
            is HelperJournalRecord.Observation->require(value["open:${record.identity.key}"] is HelperJournalRecord.Open)
            else->Unit
        }
    }
    fun holds(record:HelperJournalRecord):Boolean=when(record){
        is HelperJournalRecord.Open->record.startMayHaveEffect||record.stage !in setOf(HelperStartStage.NO_SEND_REFUSED,HelperStartStage.LOCAL_RETIRED)
        is HelperJournalRecord.Directory->!record.retired
        is HelperJournalRecord.InputWindow->record.pending.isNotEmpty()||record.firstUnknown!=null
        is HelperJournalRecord.Namespace->!record.retired&&record.value.phase!=NamespaceJournalPhase.SCOPE_RELEASED
        is HelperJournalRecord.Reference->record.count!=0
        is HelperJournalRecord.Observation->false
    }
}
