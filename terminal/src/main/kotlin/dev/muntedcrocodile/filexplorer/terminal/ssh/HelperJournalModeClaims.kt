// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.terminal.ssh

import java.util.IdentityHashMap

/** Negative process exclusion BEFORE any journal descriptor. It is not a mapping,
 * file read, remote owner or recovery permission. Unknown actual openings never evict. */
internal class HelperJournalModeClaims {
    private val monitor=Any()
    private val legacy=IdentityHashMap<HelperJournalOpening,HelperJournalOpening>()
    private val members=IdentityHashMap<HelperMemberJournalOpening,HelperMemberJournalOpening>()
    fun reserveLegacy(actual:HelperJournalOpening)=synchronized(monitor){
        if(legacy.isNotEmpty()||members.isNotEmpty())false else{legacy[actual]=actual;true}
    }
    fun releaseLegacy(actual:HelperJournalOpening)=synchronized(monitor){check(legacy.remove(actual)===actual)}
    fun reserveMember(actual:HelperMemberJournalOpening)=synchronized(monitor){
        if(legacy.isNotEmpty()||members.size>=8)false else{members[actual]=actual;true}
    }
    fun releaseMember(actual:HelperMemberJournalOpening)=synchronized(monitor){check(members.remove(actual)===actual)}
    companion object{val process=HelperJournalModeClaims()}
}
