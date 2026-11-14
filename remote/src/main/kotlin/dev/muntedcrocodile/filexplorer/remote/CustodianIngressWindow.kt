// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import java.io.IOException
import java.util.IdentityHashMap

/** Local memory/processing custody ONLY, never authenticated ingress or remote
 * effect/consume authority. Reserve BEFORE the actual bounded frame read. Exact
 * object members survive canceled/failed delivery until original processing ACK. */
internal class CustodianIngressWindow<T:Any> {
    private class Row<T>(val actual:T){var publishing=true;var queueGone=false;var consumers=0}
    private val lock=Any()
    private val slots=Semaphore(32)
    private val members=IdentityHashMap<T,Row<T>>()
    private val delivery=Channel<T>(32,onUndeliveredElement={actual->
        synchronized(lock){members[actual]?.queueGone=true} // pure actual queue-reference retirement
    })
    suspend fun produce(read:()->T) {
        slots.acquire()
        var registered=false
        var row:Row<T>?=null
        try{
            val actual=read() // outside monitor, slot reserved before body allocation
            synchronized(lock){
                if(members.size>=32||members.containsKey(actual))throw IOException("Custodian window member refused")
                Row(actual).also{members[actual]=it;row=it};registered=true
            }
            delivery.send(actual)
        }finally{
            synchronized(lock){row?.publishing=false}
            if(!registered)slots.release()
        }
    }
    suspend fun next(retain:(T)->Unit):T {
        val actual=delivery.receive()
        val row=synchronized(lock){
            val found=members[actual]?:throw IOException("Custodian delivery member missing")
            found.queueGone=true;found.consumers++;found
        }
        try{retain(actual);return actual}
        finally{synchronized(lock){row.consumers--}}
    }
    fun retained():List<T> = synchronized(lock){members.keys.toList()}
    fun requireMember(actual:T):T=synchronized(lock){members[actual]?.actual?:throw IOException("Foreign/retired custodian window member")}
    fun acknowledge(actual:T) {
        synchronized(lock){
            val row=members[actual]?:throw IOException("Foreign/retired custodian window ACK")
            if(row.publishing||!row.queueGone||row.consumers!=0)throw IOException("Custodian frame references still held")
            members.remove(actual)
        }
        slots.release()
    }
}
