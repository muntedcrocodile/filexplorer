// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import java.io.InputStream
import java.nio.file.Path

/** Facts only. Original App retains this provider before its Native validation/FS. */
data class TerminalPrivateStoreFacts(val phase:String,val journal:TerminalMemberStoreFacts?,val terminfo:TerminalMemberStoreFacts?)
class TerminalPrivateStoreOpening internal constructor(){
    @Volatile private var actual:PackagedTerminalMemberStores?=null
    internal fun capture(owner:PackagedTerminalMemberStores){check(actual==null);actual=owner}
    fun snapshot()=actual?.snapshot()?:TerminalPrivateStoreFacts("CAPTURED",null,null)
    suspend fun closeAndJoin():Outcome<Unit> = actual?.retireUntouched()?:Outcome.Success(Unit)
}

/** Actual original Native root/member cohort; immutable path is a verified source
 * hint for child process HOME/TERMINFO, never a UI/caller Location permission. */
internal class PackagedTerminalMemberStores private constructor(private val parent:PrivateIoMember,
    private val hint:Path,private val opening:TerminalPrivateStoreOpening){
    @Volatile private var phase="CAPTURED"
    @Volatile private var journalOpening:TerminalMemberStoreOpening?=null
    @Volatile private var dataOpening:TerminalMemberStoreOpening?=null
    private var journal:MemberOwnerJournal?=null;private var data:MemberAuthoredTerminfo?=null
    private var homeMember:PrivateIoMember?=null
    fun snapshot()=TerminalPrivateStoreFacts(phase,journalOpening?.snapshot(),dataOpening?.snapshot())
    companion object{
        fun open(gate:PrivateIoGate,parent:PrivateIoMember,binding:PrivateIoStoreBinding,originalRoot:Any,hint:Path,
            assets:(String)->InputStream,retain:(TerminalPrivateStoreOpening)->Unit):PackagedTerminalMemberStores{
            return openOwned(gate,parent,binding,originalRoot,hint,assets,
                TerminalMemberStoreOpening(TerminalStoreModes.owner),TerminalMemberStoreOpening(TerminalStoreModes.terminfo),retain)
        }
        internal fun openOwned(gate:PrivateIoGate,parent:PrivateIoMember,binding:PrivateIoStoreBinding,originalRoot:Any,hint:Path,
            assets:(String)->InputStream,journalOpening:TerminalMemberStoreOpening,dataOpening:TerminalMemberStoreOpening,
            retain:(TerminalPrivateStoreOpening)->Unit):PackagedTerminalMemberStores {
            val opening=TerminalPrivateStoreOpening();val actual=PackagedTerminalMemberStores(parent,hint,opening)
            opening.capture(actual);retain(opening) // BEFORE validation/Native/asset acquisition
            try{
                actual.phase="VALIDATING"
                gate.validateStoreBinding(binding,originalRoot)
                actual.phase="OPENING"
                actual.journal=MemberOwnerJournal.openOwned(parent,journalOpening){actual.journalOpening=it}
                actual.data=MemberAuthoredTerminfo.openOwned(parent,hint,assets,dataOpening){actual.dataOpening=it}
                val previous=parent.probe("terminal-home"){} // gate retains the actual bounded probe before FS
                check(previous is PrivateIoProbe.Missing||previous is PrivateIoProbe.Present&&previous.type==PrivateIoNodeType.DIRECTORY&&previous.mode and 0x1ff==0x1c0)
                actual.homeMember=parent.child("terminal-home",previous is PrivateIoProbe.Missing){actual.homeMember=it}
                actual.phase="OPEN";return actual
            }catch(primary:Throwable){actual.phase="HELD";throw primary}
        }
    }
    @Synchronized internal fun retireUntouched():Outcome<Unit>{
        if(phase=="CLOSED")return Outcome.Success(Unit)
        if(phase!="CAPTURED"||journal!=null||data!=null||journalOpening!=null||dataOpening!=null||homeMember!=null)
            return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original terminal opening already entered acquisition"))
        phase="CLOSED";return Outcome.Success(Unit)
    }
    fun journal():LocalOwnerJournalStore{check(phase=="OPEN");return checkNotNull(journal)}
    fun prepareTerminfo():Path{check(phase=="OPEN");try{return checkNotNull(data).prepare()}catch(primary:Throwable){phase="HELD";throw primary}}
    fun privateDataHint():Path=checkNotNull(hint.parent)
    fun home():String{check(phase=="OPEN"&&homeMember!=null);return hint.resolve("terminal-home").toString()}
    /** Only original terminal actor calls this after actual contexts/input/leases /
     * recovery custody are empty. Never kills or abandons a session/outcome. */
    fun close():Outcome<Unit>{
        if(phase=="CLOSED")return Outcome.Success(Unit)
        if(phase!="OPEN")return Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original terminal private stores remain held"))
        return try{data?.close();journal?.close();phase="CLOSED";Outcome.Success(Unit)}catch(_:Throwable){phase="HELD";Outcome.Failed(Failure(FailureCode.AMBIGUOUS_OUTCOME,"Original terminal private store retirement uncertain"))}
    }
}
