// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

/** Opaque identities only. Arbitrary implementations/copies/facts cannot resolve. */
internal interface CustodianS8HelloReceipt
internal interface CustodianS8FrameReceipt
internal data class CustodianIngressFacts(val helloReceived:Boolean,val retainedFrames:Int,val stopped:Boolean,val publicationUnknown:Boolean)

/** Actual-stream private ingress, not an Application/helper/namespace issuer.
 * A retained actual IO component must complete real SSHJ auth/subsystem startup
 * before negotiate can read anything. No constructor accepts a transcript, decoded
 * HELLO, public facts, stream substitute or caller assertion of authentication.
 * The original task owner captures this object BEFORE entropy/HELLO/pump startup.
 */
internal class CustodianS8Ingress private constructor(private val io:CustodianSshjIo) {
    private class Hello(val facts:CustodianHelloFacts):CustodianS8HelloReceipt
    private class Frame(val actual:CustodianWireFrame):CustodianS8FrameReceipt
    private val lock=Any()
    private val attempted=AtomicBoolean();private val stopped=AtomicBoolean()
    private val pumping=AtomicBoolean()
    private var publicationUnknown=false
    private var hello:Hello?=null
    private val frames=CustodianIngressWindow<Frame>()
    companion object {
        fun capture(io:CustodianSshjIo,retain:(CustodianS8Ingress)->Unit):CustodianS8Ingress {
            val actual=CustodianS8Ingress(io)
            try{retain(actual)}catch(primary:Throwable){synchronized(actual.lock){actual.publicationUnknown=true};actual.stop();throw primary}
            return actual
        }
    }
    fun inspect()=synchronized(lock){CustodianIngressFacts(hello!=null,frames.retained().size,stopped.get(),publicationUnknown)}
    /** Pure/nonblocking; no cancellation callback, queue cleanup or native close. */
    fun stop(){stopped.set(true);io.requestClose()}
    private fun current(){if(stopped.get()||io.framingLost())throw IOException("Custodian ingress lost")}
    /** Blocking original startup producer; exactly one original challenge. A write
     * result is only transport submission. Positive receipt follows the actual
     * bounded first read and exact S8 challenge/policy/generation/type validation. */
    fun negotiate(policy:ByteArray):CustodianS8HelloReceipt {
        require(policy.size==16)
        val ownedPolicy=policy.copyOf()
        if(!attempted.compareAndSet(false,true))throw IOException("Custodian HELLO already attempted")
        try{
            current()
            val challenge=ByteArray(32).also{SecureRandom().nextBytes(it)}
            val sent=io.send(1,CustodianS8Wire.hello(challenge))
            if(sent !is CustodianSend.Submitted||sent.serial!=1L)throw IOException("Custodian first HELLO submission unknown")
            val frame=io.read()?:throw IOException("Custodian HELLO stream ended")
            val facts=CustodianS8Wire.verifyHello(frame,challenge,ownedPolicy,CustodianS8Wire.POLICY_GENERATION)
            val actual=Hello(facts)
            // Actual received/validated knowledge survives a concurrent loss;
            // current use still requires the separate liveness check below.
            synchronized(lock){if(publicationUnknown)throw IOException("Custodian HELLO publication refused");hello=actual}
            current()
            return actual
        }catch(primary:Throwable){stop();throw primary}
    }
    private fun actualHello(token:CustodianS8HelloReceipt):Hello=synchronized(lock){
        hello?.takeIf{it===token}?:throw IOException("Foreign custodian HELLO receipt")
    }
    /** Same actual ingress member plus live transport; values alone never admit. */
    fun resolveHello(token:CustodianS8HelloReceipt):CustodianHelloFacts {
        val actual=actualHello(token);current();return actual.facts
    }
    fun receivedHello():CustodianS8HelloReceipt=synchronized(lock){hello?:throw IOException("No actual custodian HELLO received")}
    fun historicalHello(token:CustodianS8HelloReceipt):CustodianHelloFacts=actualHello(token).facts
    /** One retained original pump. Reserve a slot BEFORE reading another frame;
     * backpressure stops stream reads at32 bodies, never silently drops/overwrites.
     * The original actor captures/joins this task and its actual scope separately. */
    suspend fun pump() {
        if(!pumping.compareAndSet(false,true))throw IOException("Custodian ingress pump already started")
        try{
            synchronized(lock){if(hello==null)throw IOException("Custodian HELLO missing")}
            while(true){
                current()
                frames.produce{
                    current()
                    val decoded=io.read()?:throw IOException("Custodian authenticated stream ended")
                    Frame(decoded)
                }
            }
        }catch(primary:Throwable){stop();throw primary}
    }
    /** The concrete protocol owner's actual consumer task must be retained before
     * calling. Capture the receipt before cancellable return to its awaiter. */
    suspend fun next(token:CustodianS8HelloReceipt,retain:(CustodianS8FrameReceipt)->Unit):CustodianS8FrameReceipt {
        actualHello(token);current()
        try{return frames.next{current();retain(it)}}
        catch(primary:Throwable){synchronized(lock){publicationUnknown=true};stop();throw primary}
    }
    fun resolveFrame(token:CustodianS8HelloReceipt,receipt:CustodianS8FrameReceipt):CustodianWireFrame {
        val actual=historicalFrame(token,receipt)
        current();return actual
    }
    /** Received knowledge only. Loss never downgrades a known original frame,
     * nor does this historical lookup restore live/current use or native SAFE. */
    fun historicalFrame(token:CustodianS8HelloReceipt,receipt:CustodianS8FrameReceipt):CustodianWireFrame {
        actualHello(token)
        return frames.requireMember(receipt as? Frame?:throw IOException("Foreign custodian frame receipt")).actual
    }
    /** Actual original objects for lost-delivery reconciliation, not id/hash/facts
     * adoption. Historical membership does not make a lost transport current. */
    fun retainedFrames(token:CustodianS8HelloReceipt):List<CustodianS8FrameReceipt> {
        actualHello(token);return frames.retained()
    }
    /** LOCAL buffer/processing ACK ONLY. It is never remote INPUT_ACK, durable CD
     * consume/retire, source release, SAFE/native success or namespace authority.
     * Upper protocol/journal owners must commit their own actual outcome first. */
    fun acknowledgeFrame(token:CustodianS8HelloReceipt,receipt:CustodianS8FrameReceipt) {
        actualHello(token)
        frames.acknowledge(receipt as? Frame?:throw IOException("Foreign custodian frame receipt"))
    }
}
