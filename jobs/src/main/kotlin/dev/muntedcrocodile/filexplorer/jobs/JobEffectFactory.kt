package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.storage.*

/** Final native store chain; no caller implemented membership check or forwarding adapter. */
class JobEffectFactory internal constructor(private val journal:OwnedFileJobJournal,
    private val member:PrivateIoMember,private val retainSession:(JobEffectSession)->Unit,
    private val onSessionReady:(JobEffectSession)->Unit){
    internal fun belongsTo(actual:OwnedFileJobJournal)=actual===journal
    internal fun requireJournal(actual:JobJournal){
        require(when(actual){
            is OwnedFileJobJournal->actual===journal&&actual.acceptsJobEffectFactory(this)
            is OwnedJobJournal->actual.matchesEffects(this)
            else->false
        }){"Job effects require the original concrete native journal"}
    }
    internal fun open(actualOwner:Any,retain:(JobEffectSession)->Unit):JobEffectSession{
        var captured:JobEffectSession?=null
        val actual=JobEffectSession.open(member,journal.binding,journal,actualOwner){original->
            captured=original;retain(original);retainSession(original)
        }
        check(captured===actual)
        onSessionReady(actual) // Original App may reserve a concrete lazy delegate issuer here.
        actual.start(actualOwner)
        return actual
    }
}
