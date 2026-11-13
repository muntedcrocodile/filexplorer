package dev.muntedcrocodile.filexplorer.terminal

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.security.MessageDigest

class OwnerJournalImageCodecTest {
    private val record=OwnerJournal.Record("session:1","CD_REQUEST","session","/家🙂\npath","APPLIED","actual-native-outcome",true)
    @Test fun exactExistingV1BytesAndHistoricalMetadataRoundTrip() {
        // Independent frozen big-endian v1 field lengths, boolean and SHA-256.
        val expected="46584f5700000001000000010000000973657373696f6e3a310000000a43445f524551554553540000000773657373696f6e0000000d2fe5aeb6f09f99820a70617468000000074150504c4945440000001561637475616c2d6e61746976652d6f7574636f6d6501e9715a6d787f57b9ae571b11d4e38ad3b3986d69b5e46098c8f92c28712099f8".chunked(2).map{it.toInt(16).toByte()}.toByteArray()
        assertArrayEquals(expected,OwnerJournalImageCodec.encode(linkedMapOf(record.key to record)))
        assertEquals(listOf(record),OwnerJournalImageCodec.decode(expected).values.toList())
    }
    @Test fun iteratorBoundsIgnoreFalseSizeAndRejectBeforeUnboundedAggregate() {
        val adversarial=object:AbstractMap<String,OwnerJournal.Record>() {
            override val size:Int get()=0
            override val entries:Set<Map.Entry<String,OwnerJournal.Record>> get()=object:AbstractSet<Map.Entry<String,OwnerJournal.Record>>() {
                override val size:Int get()=0
                override fun iterator():Iterator<Map.Entry<String,OwnerJournal.Record>> = sequence {
                    repeat(129){i->val r=record.copy(key="s:$i");yield(java.util.AbstractMap.SimpleImmutableEntry(r.key,r))}
                }.iterator()
            }
        }
        try{OwnerJournalImageCodec.encode(adversarial);fail("Unbounded iterator") }catch(_:IOException){}
        try{OwnerJournalImageCodec.encode(mapOf("foreign" to record));fail("Mismatched key") }catch(_:IOException){}
    }
    @Test fun checksumValidNonCanonicalConsumedByteAndTrailingDataRefuse() {
        val good=OwnerJournalImageCodec.encode(mapOf(record.key to record))
        fun checksum(body:ByteArray)=body+MessageDigest.getInstance("SHA-256").digest(body)
        val malformed=checksum(good.copyOfRange(0,good.size-32).also{it[it.lastIndex]=2})
        for(image in listOf(malformed,checksum(good.copyOfRange(0,good.size-32)+byteArrayOf(0)),good.copyOf(good.size-1))) {
            try{OwnerJournalImageCodec.decode(image);fail("Malformed image accepted")}catch(_:IOException){}
        }
    }
}
