// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import net.schmizz.keepalive.KeepAlive
import net.schmizz.sshj.DefaultSecurityProviderConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.common.LoggerFactory
import net.schmizz.sshj.transport.Reader
import org.slf4j.Logger
import org.slf4j.helpers.NOPLogger
import java.io.IOException

internal enum class CustodianThreadSettlement { THREADS_JOINED, HELD }
internal data class CustodianThreadFacts(val clientCaptured:Boolean,val readerCaptured:Boolean,val producerActive:Boolean,val fenced:Boolean,val unknown:Boolean)

/** An additional LOCAL facet, selected by no existing transport. The actual outer
 * opening retains this object before allocateClient and separately retains the
 * returned client before configuration. No socket/resource/task/source retirement
 * or authority follows from THREADS_JOINED.
 *
 * SSHJ 0.41.2 Transport.join awaits its close EVENT, not Reader.Thread.join. This
 * unique client's nonlogging factory observes the actual public-final Reader
 * thread object; no message text, thread name or running/close-event fact is used
 * as termination evidence. Only joining that SAME object after fencing starts is
 * positive. Failure before any observation remains conservatively HELD.
 */
internal class CustodianSshjThreads private constructor(private val hooks:Hooks) {
    internal class Hooks(val onReaderObserved:()->Unit={})
    constructor():this(Hooks())
    companion object {
        internal fun forHostProof(hooks:Hooks)=CustodianSshjThreads(hooks)
    }
    private val lock=Any()
    private var allocating=false
    private var allocationAttempted=false
    private var actualClient:SSHClient?=null
    private var actualReader:Reader?=null
    private var actualKeepAlive:KeepAlive?=null
    private var producer:Thread?=null
    private var connectAttempted=false
    private var fenced=false
    private var unknown=false
    private val logger=object:Logger by NOPLogger.NOP_LOGGER {
        override fun debug(message:String?) {
            // The pinned Reader unconditionally invokes debug(String) before
            // returning, including an interrupt before its first input read.
            // The text is deliberately ignored; this is object capture, not an ACK.
            val thread=Thread.currentThread()
            if(thread !is Reader)return
            synchronized(lock){
                if(actualReader!=null&&actualReader!==thread){unknown=true;return}
                actualReader=thread
            }
            hooks.onReaderObserved() // fixed no-op in production; outside lock
        }
    }
    private val loggers=object:LoggerFactory {
        override fun getLogger(name:String):Logger=NOPLogger.NOP_LOGGER
        override fun getLogger(clazz:Class<*>):Logger=if(clazz===Reader::class.java)logger else NOPLogger.NOP_LOGGER
    }
    fun inspect()=synchronized(lock){CustodianThreadFacts(actualClient!=null,actualReader!=null,allocating||producer!=null,fenced,unknown)}

    /** Opaque constructor failure retains this opening. The client is attached
     * before the keepalive getter; a getter failure cannot lose the actual client.
     * The caller must also capture it in its resource ledger before further IO. */
    fun allocateClient():SSHClient {
        synchronized(lock){
            if(fenced||allocationAttempted)throw IOException("Custodian client allocation refused")
            allocationAttempted=true;allocating=true
        }
        try {
            val client=SSHClient(DefaultSecurityProviderConfig().apply{loggerFactory=loggers})
            synchronized(lock){actualClient=client}
            val keepAlive=client.connection.keepAlive
            synchronized(lock){actualKeepAlive=keepAlive}
            return client
        }catch(primary:Throwable){synchronized(lock){unknown=true};throw primary}
        finally{synchronized(lock){allocating=false}}
    }

    /** Trusted original producer only: wrap the real complete connect/init action,
     * including every possible Reader/keepalive start. The eventual fixed client
     * must not export a second unwrapped connect/reconnect/start path. */
    fun <T> connecting(client:SSHClient,action:()->T):T {
        synchronized(lock){
            if(client!==actualClient||fenced||allocating||connectAttempted||unknown)throw IOException("Custodian connect producer refused")
            connectAttempted=true;producer=Thread.currentThread()
        }
        try{return action()}
        finally{synchronized(lock){producer=null}}
    }

    /** Pure admission fence; no close, interrupt, callback, network or wait. */
    fun fenceFutureStarts(){synchronized(lock){fenced=true}}

    /** IO-thread-only, bounded actual Thread.join. Upper owner first revokes/closes
     * the raw socket and settles original calls, and joins its coroutine scope
     * separately. Busy joins may drain later; no native close is retried here.
     * Absent Reader after any attempted connect is UNKNOWN, not a no-start proof. */
    fun joinThreads(timeoutMillis:Long):CustodianThreadSettlement {
        require(timeoutMillis in 1..10_000)
        val threads=synchronized(lock){
            val current=Thread.currentThread()
            if(producer===current||actualReader===current||actualKeepAlive===current)return CustodianThreadSettlement.HELD
            fenced=true
            if(allocating||producer!=null||unknown)return CustodianThreadSettlement.HELD
            if(!allocationAttempted)return CustodianThreadSettlement.THREADS_JOINED
            if(actualClient==null||actualKeepAlive==null)return CustodianThreadSettlement.HELD
            if(connectAttempted&&actualReader==null)return CustodianThreadSettlement.HELD
            listOfNotNull(actualReader,actualKeepAlive)
        }
        val deadline=System.nanoTime()+timeoutMillis*1_000_000
        for(thread in threads){
            val left=deadline-System.nanoTime()
            if(left<=0)return CustodianThreadSettlement.HELD
            thread.join(left/1_000_000,(left%1_000_000).toInt())
            if(thread.isAlive)return CustodianThreadSettlement.HELD
        }
        return synchronized(lock){if(unknown||allocating||producer!=null)CustodianThreadSettlement.HELD else CustodianThreadSettlement.THREADS_JOINED}
    }
}
