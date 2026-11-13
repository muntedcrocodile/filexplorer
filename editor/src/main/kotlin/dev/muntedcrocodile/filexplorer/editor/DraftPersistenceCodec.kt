package dev.muntedcrocodile.filexplorer.editor

/** Pure bounded persistence values using the exact existing draft/ledger codecs.
 * No live input, save, managed-catalog or disposal authority is restored by decoding. */
object DraftPersistenceCodec {
    const val MAX_BYTES:Long=DraftCodec.MAX_BYTES
    const val MAX_INPUT_AUTHORITY_BYTES:Int=DraftCodec.MAX_INPUT_AUTHORITY_BYTES
    private fun history(source:List<EditDelta>):List<EditDelta> {
        val copy=ArrayList<EditDelta>();val iterator=source.iterator()
        while(iterator.hasNext()){require(copy.size<100_000);copy.add(iterator.next())}
        return copy
    }
    fun encode(record:DraftRecord):ByteArray=DraftCodec.encode(record.copy(undo=history(record.undo),redo=history(record.redo)))
    fun decode(bytes:ByteArray):DraftRecord {
        require(bytes.size in 36..MAX_BYTES.toInt());return DraftCodec.decode(bytes.copyOf())
    }
    fun encodeInputAuthority(record:EditorInputAuthority):ByteArray=DraftCodec.encodeInputAuthority(record)
    fun decodeInputAuthority(bytes:ByteArray):EditorInputAuthority {
        require(bytes.size in 36..MAX_INPUT_AUTHORITY_BYTES);return DraftCodec.decodeInputAuthority(bytes.copyOf())
    }
}
