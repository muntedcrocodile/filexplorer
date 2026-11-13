package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.OperationRequest

/** Bounded immutable request facts only. Decoding cannot construct a live catalog admission,
 * private read permit, backend issuer, worker, or recovery/disposal authority. Uses the SAME
 * full request codec as native journal schema 12; no display-address parsing or field loss. */
object OperationRequestPersistenceCodec {
    const val MAX_BYTES=4*1024*1024
    fun encode(request:OperationRequest):ByteArray=JournalCodec.encodeRequest(request)
    fun decode(bytes:ByteArray):OperationRequest=JournalCodec.decodeRequest(bytes)
}
