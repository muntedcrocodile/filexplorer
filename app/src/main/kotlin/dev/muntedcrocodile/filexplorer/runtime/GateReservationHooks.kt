package dev.muntedcrocodile.filexplorer.runtime

/** Internal fixed-at-construction test boundary. Production always selects NONE.
 * No hook supplies admission/retirement/evidence or runs under registry locks. */
internal class GateReservationHooks(val beforePublish:suspend()->Unit={}) {
 companion object {val NONE=GateReservationHooks()}
}
