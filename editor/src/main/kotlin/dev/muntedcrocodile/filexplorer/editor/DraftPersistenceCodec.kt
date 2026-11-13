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
    /** Pure projection/transition validation only, never a live managed/native grant. */
    fun inputAuthorityFacts(authority:EditorInputAuthority,recovered:Boolean):PrivateInputFacts = authority.facts(recovered)
    fun validateAuthorityTransition(previous:EditorInputAuthority?,next:EditorInputAuthority,
        actualInput:PrivateEditorInput,recovered:Boolean=false) {
        require(next.input==actualInput)
        if(previous==null){
            require((!recovered&&next.capture==InputAuthorityCapture.FRESH_OWNED&&next.phase==PrivateInputPhase.PREPARED)||
                (next.capture==InputAuthorityCapture.RECORDED_DRAFT&&next.phase==PrivateInputPhase.COMPLETED)) {
                "Sparse recovered metadata cannot manufacture positive input authority"
            }
        }else{
            require(previous.sameContext(next)&&(previous.job==null||previous.job==next.job))
            val allowed=when(previous.phase){
                PrivateInputPhase.PREPARED->setOf(PrivateInputPhase.PREPARED,PrivateInputPhase.SUBMITTING,PrivateInputPhase.DISPOSING)
                PrivateInputPhase.SUBMITTING->setOf(PrivateInputPhase.TRACKING,PrivateInputPhase.UNKNOWN)
                PrivateInputPhase.TRACKING->setOf(PrivateInputPhase.TRACKING,PrivateInputPhase.UNKNOWN,PrivateInputPhase.COMPLETED)
                PrivateInputPhase.UNKNOWN->setOf(PrivateInputPhase.UNKNOWN,PrivateInputPhase.TRACKING)
                PrivateInputPhase.COMPLETED->setOf(PrivateInputPhase.COMPLETED,PrivateInputPhase.DISPOSING)
                PrivateInputPhase.DISPOSING->setOf(PrivateInputPhase.DISPOSED)
                PrivateInputPhase.DISPOSED->emptySet()
            }
            val reviewedStrongNeverAdmitted=previous.isStrong&&next.isStrong&&previous.job==null&&next.job==null&&
                previous.phase in setOf(PrivateInputPhase.SUBMITTING,PrivateInputPhase.UNKNOWN)&&next.phase==PrivateInputPhase.DISPOSING
            require(next.phase in allowed||reviewedStrongNeverAdmitted)
        }
    }
    fun encodeInputAuthority(record:EditorInputAuthority):ByteArray=DraftCodec.encodeInputAuthority(record)
    fun decodeInputAuthority(bytes:ByteArray):EditorInputAuthority {
        require(bytes.size in 36..MAX_INPUT_AUTHORITY_BYTES);return DraftCodec.decodeInputAuthority(bytes.copyOf())
    }
}
