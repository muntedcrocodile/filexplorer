// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import java.io.IOException
import java.util.IdentityHashMap

enum class HelperRawRetirement { OPEN, REQUESTED, CONFIRMED, UNCONFIRMED }
data class HelperLocalDisposition(val raw:HelperRawRetirement,val actualCalls:Int,val nativeOutputCalls:Int,
    val cleanupComplete:Boolean,val helperMayExist:Boolean) {
    val localRetired:Boolean get()=raw==HelperRawRetirement.CONFIRMED&&actualCalls==0&&nativeOutputCalls==0&&cleanupComplete
}
data class HelperChannelCustodyFacts(val identity:String,val hasActualChannel:Boolean,val locallyRetired:Boolean,val helperMayExist:Boolean)
/** Application retained. No pending/UNKNOWN eviction, callbacks/IO under registry lock,
 * constructor IO, public force close or remote process-death inference. */
class HelperChannelCustody {
    internal class Entry(val identity:String) {var actual:SshHelperChannel?=null;var socket:OwnedSshSocket?=null}
    private val lock=Any();private val entries=IdentityHashMap<Entry,Entry>();private var serial=0L
    internal fun reserve():Entry=synchronized(lock){if(entries.size>=8||serial==Long.MAX_VALUE)throw IOException("Helper channel custody capacity");Entry("helper-resource:${++serial}").also{entries[it]=it}}
    internal fun socket(entry:Entry,socket:OwnedSshSocket)=synchronized(lock){check(entries[entry]===entry&&entry.socket==null);entry.socket=socket}
    internal fun attach(entry:Entry,actual:SshHelperChannel)=synchronized(lock){check(entries[entry]===entry&&entry.actual==null);entry.actual=actual}
    internal fun retireNoRemote(entry:Entry)=synchronized(lock){check(entries[entry]===entry)
        val actual=entry.actual
        check(entry.socket?.rawCloseConfirmed()!=false && (actual==null||actual.localDisposition().let{it.localRetired&&!it.helperMayExist}))
        entries.remove(entry);Unit
    }
    fun snapshot():List<HelperChannelCustodyFacts> {
        val values=synchronized(lock){entries.values.toList()}
        return values.map{entry->val facts=entry.actual?.localDisposition();HelperChannelCustodyFacts(entry.identity,entry.actual!=null,facts?.localRetired==true,facts?.helperMayExist?:false)}
    }
}
