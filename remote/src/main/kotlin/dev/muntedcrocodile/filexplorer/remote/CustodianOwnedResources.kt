// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.direct.Session
import java.io.IOException
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal data class CustodianResourceFacts(val slots:Int,val activeCalls:Int,val unknown:Int,val closing:Boolean)
internal enum class CustodianResourceSettlement { RESOURCES_CONFIRMED, HELD }

/** Local resource FACET for the NEW fixed-subsystem client opening. Constructor is
 * IO-free; actual parent must retain this owner BEFORE socket/SSHJ allocation and
 * retain/join original coroutine tasks independently. Confirmed resources do NOT
 * prove those task joins, SSH/source death, durable outcome or mapped authority.
 * No raw/old H1 transport/security path selects this new ledger. */
internal class CustodianOwnedResources {
    private enum class Role { SOCKET, CLIENT, SESSION, SUBSYSTEM }
    private enum class State { ALLOCATING, CAPTURED, ATTEMPTED, CONFIRMED, UNKNOWN }
    private class Entry(val role:Role){var actual:Any?=null;var close:(()->Unit)?=null;var alias:Entry?=null;var state=State.ALLOCATING}
    private val monitor=Any()
    private val entries=ArrayList<Entry>(8)
    private val actuals=IdentityHashMap<Any,Entry>()
    private val stopped=AtomicBoolean()
    private val calls=MutableStateFlow(0)
    private val retirement=Mutex()
    @Volatile private var socket:OwnedSshSocket?=null
    private var firstFailure:Throwable?=null
    private companion object {val current=ThreadLocal<CustodianOwnedResources?>()}
    fun inspect()=synchronized(monitor){CustodianResourceFacts(entries.size,calls.value,entries.count{it.state==State.UNKNOWN},stopped.get())}
    fun originalFailure():Throwable?=synchronized(monitor){firstFailure}
    /** Every original blocking allocation/configuration/getter/callback stays within
     * this actual call, not merely the allocator's return. No caller Job is copied. */
    fun <T> call(action:()->T):T {
        synchronized(monitor){if(stopped.get()||calls.value>=32)throw IOException("Custodian call admission refused");calls.update{it+1}}
        val previous=current.get();current.set(this)
        try{return action()}finally{current.set(previous);calls.update{it-1}}
    }
    private fun <T:Any> allocate(role:Role,producer:()->T,closer:(T)->Unit):T=call {
        val row=synchronized(monitor){
            if(stopped.get()||entries.size>=8||entries.any{it.role==role})throw IOException("Custodian resource admission refused")
            Entry(role).also{entries.add(it)}
        }
        try{
            val actual=producer()
            synchronized(monitor){
                row.actual=actual // BEFORE any getter/configuration/consumer return.
                row.alias=actuals[actual]
                if(row.alias==null){actuals[actual]=row;row.close={closer(actual)}}
                row.state=State.CAPTURED
                if(role==Role.SOCKET)socket=actual as OwnedSshSocket
            }
            if(role==Role.SOCKET&&stopped.get())(actual as OwnedSshSocket).revokeOutput()
            actual
        }catch(primary:Throwable){synchronized(monitor){row.state=State.UNKNOWN;if(firstFailure==null)firstFailure=primary};throw primary}
    }
    fun socket(producer:()->OwnedSshSocket)=allocate(Role.SOCKET,producer){it.close()}
    fun client(producer:()->SSHClient):SSHClient {
        check(socket!=null) { "Actual owned socket must be captured first" }
        return allocate(Role.CLIENT,producer){it.close()}
    }
    fun session(producer:()->Session)=allocate(Role.SESSION,producer){it.close()}
    fun subsystem(producer:()->Session.Subsystem)=allocate(Role.SUBSYSTEM,producer){it.close()}
    /** Pure/nonblocking: never waits for a network-write or library monitor. The
     * future transport calls this INSIDE the same SSHJ output monitor on failure. */
    fun requestClose(){stopped.set(true);socket?.revokeOutput()}
    private fun closeEntry(row:Entry){
        val alias=synchronized(monitor){row.alias};if(alias!=null){closeEntry(alias);return}
        val close=synchronized(monitor){
            if(row.state==State.CONFIRMED)return
            if(row.state!=State.CAPTURED)throw IOException("Custodian resource close unconfirmed")
            row.state=State.ATTEMPTED;checkNotNull(row.close)
        }
        try{close();synchronized(monitor){row.state=State.CONFIRMED}}
        catch(primary:Throwable){synchronized(monitor){row.state=State.UNKNOWN;if(firstFailure==null)firstFailure=primary};throw primary}
    }
    /** Known busy dependencies are drainable. Actual raw/library failure is sticky.
     * This never calls raw close a second time or trusts isClosed/no-op. All OTHER
     * never-attempted library entries are still tried after one library failure. */
    suspend fun settleResources():CustodianResourceSettlement {
        if(current.get()===this)return CustodianResourceSettlement.HELD // before NC/dispatch/wait
        requestClose()
        return withContext(Dispatchers.IO){retirement.withLock {
            val actual=socket
            if(actual!=null){
                if(actual.rawCloseState()==OwnedSshSocket.RawClose.UNATTEMPTED)try{actual.close()}catch(primary:Throwable){synchronized(monitor){if(firstFailure==null)firstFailure=primary}}
                if(!actual.rawCloseConfirmed())return@withLock CustodianResourceSettlement.HELD
            }
            calls.first{it==0}
            // A socket allocated by an earlier admitted producer after the initial
            // snapshot must receive its ONE real close, never be skipped as null.
            val returned=socket
            if(returned!==actual){
                if(returned!=null&&returned.rawCloseState()==OwnedSshSocket.RawClose.UNATTEMPTED)try{returned.close()}catch(primary:Throwable){synchronized(monitor){if(firstFailure==null)firstFailure=primary}}
                if(returned!=null&&!returned.rawCloseConfirmed())return@withLock CustodianResourceSettlement.HELD
            }
            returned?.awaitNativeOutputSettlement()
            val order=synchronized(monitor){entries.sortedBy{when(it.role){Role.SUBSYSTEM->0;Role.SESSION->1;Role.CLIENT->2;Role.SOCKET->3}}}
            if(order.any{it.state==State.ALLOCATING})return@withLock CustodianResourceSettlement.HELD
            for(row in order){
                if(row.role==Role.SOCKET){
                    synchronized(monitor){if(returned?.rawCloseConfirmed()==true)row.state=State.CONFIRMED}
                }else try{closeEntry(row)}catch(_:Throwable){}
            }
            synchronized(monitor){if(firstFailure==null&&entries.all{row->(row.alias?:row).state==State.CONFIRMED})CustodianResourceSettlement.RESOURCES_CONFIRMED else CustodianResourceSettlement.HELD}
        }}
    }
}
