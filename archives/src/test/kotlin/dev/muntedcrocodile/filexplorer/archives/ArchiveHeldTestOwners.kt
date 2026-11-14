package dev.muntedcrocodile.filexplorer.archives

/** Test process custody ONLY. Dedicated forkEvery=1 fault classes retain actual
 * unknown owners/bytes; process exit never counts as Native typed retirement. */
internal object ArchiveHeldTestOwners {
    private val originals=ArrayList<List<Any?>>()
    @Synchronized fun retain(vararg actual:Any?){check(originals.size<32);originals+=actual.toList()}
}
