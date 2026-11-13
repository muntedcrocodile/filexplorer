package dev.muntedcrocodile.filexplorer.jobs

/** Actual private journal wrapper. Successful close is idempotent; uncertainty is sticky.
 * Final implementation and its private actual delegate preserve the canonical store chain
 * without accepting a caller-implemented membership Boolean or forwarding interface. */
class OwnedJobJournal(private val delegate: JobJournal) : JobJournal {
    private var closed = false
    private var closeFailure: Throwable? = null
    override fun load(): ByteArray? = synchronized(this) { check(!closed && closeFailure == null); delegate.load() }
    override fun save(bytes: ByteArray) = synchronized(this) { check(!closed && closeFailure == null); delegate.save(bytes) }
    internal fun matchesManaged(factory: ManagedInputFactory): Boolean = matchesManaged(factory, 0)
    private fun matchesManaged(factory: ManagedInputFactory, depth: Int): Boolean = synchronized(this) {
        if (closed || closeFailure != null || depth >= 16) return@synchronized false
        when (val actual = delegate) {
            is OwnedFileJobJournal -> actual.acceptsManagedInputFactory(factory)
            is OwnedJobJournal -> actual.matchesManaged(factory, depth + 1)
            else -> false
        }
    }
    internal fun matchesEffects(factory:JobEffectFactory):Boolean=matchesEffects(factory,0)
    private fun matchesEffects(factory:JobEffectFactory,depth:Int):Boolean=synchronized(this){
        if(closed||closeFailure!=null||depth>=16)return@synchronized false
        when(val actual=delegate){
            is OwnedFileJobJournal->actual.acceptsJobEffectFactory(factory)
            is OwnedJobJournal->actual.matchesEffects(factory,depth+1)
            else->false
        }
    }
    override fun close() = synchronized(this) {
        if (closed) return@synchronized
        closeFailure?.let { throw it }
        try { delegate.close(); closed = true } catch (failure: Throwable) { closeFailure = failure; throw failure }
    }
}
