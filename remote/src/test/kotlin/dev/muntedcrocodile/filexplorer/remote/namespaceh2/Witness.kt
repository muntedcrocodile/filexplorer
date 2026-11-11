// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote.namespaceh2

import java.io.IOException
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.IdentityHashMap

/** PRIVATE HOST PROOF: facts and this registry issue NO production mapped authority. */
internal object Witness {
    const val NAME="namespace-v1@filexplorer.invalid"
    val policy=hex("f117e011ee5e4337b0460542c613a6c1")
    fun hex(s:String)=s.chunked(2).map{it.toInt(16).toByte()}.toByteArray()
    fun nonce()=ByteArray(32).also{SecureRandom().nextBytes(it)}
    fun payload(helper:ByteArray,challenge:ByteArray,generation:Long=1):ByteArray {
        require(helper.size==32&&challenge.size==32&&generation>0)
        return ByteBuffer.allocate(96).putInt(1).put(helper).put(challenge).put(policy).putLong(generation).putInt(1).array()
    }
    fun decode(body:ByteArray,request:ByteArray):Facts {
        if(body.size!=208||request.size!=96)throw IOException("H2 fixed length")
        val b=ByteBuffer.wrap(body)
        if(b.int!=1||b.int!=0||b.long!=255L||b.int!=1||b.int!=0)throw IOException("H2 status/mask/method")
        val echo=ByteArray(64).also{b.get(it)}
        if(!echo.contentEquals(request.copyOfRange(4,68)))throw IOException("H2 correlation")
        val incarnation=ByteArray(32).also{b.get(it)}
        val actualPolicy=ByteArray(16).also{b.get(it)};val generation=b.long
        if(!actualPolicy.contentEquals(request.copyOfRange(68,84))||generation!=ByteBuffer.wrap(request,84,8).long)throw IOException("H2 policy")
        val namespace=ByteArray(56).also{b.get(it)} // boot16 + ns16 + root16 + mount8
        if(b.long!=1L||b.hasRemaining())throw IOException("H2 sequence")
        return Facts(body.copyOf(),incarnation,namespace,actualPolicy,generation)
    }
    class Facts(val wire:ByteArray,val incarnation:ByteArray,val namespace:ByteArray,val policy:ByteArray,val generation:Long)
}

/** Test-only canonical membership; NOT PreparedSshAuthority or a namespace witness for Locations.
 * Live references remain held, bounded, invalidation never proves remote process death. */
internal class ProofIssuer {
    class Helper internal constructor(internal val issuer:ProofIssuer,internal val actual:Any,internal val nonce:ByteArray,internal val facts:Witness.Facts)
    class Client internal constructor(internal val issuer:ProofIssuer,internal val helper:Helper,internal val actual:Any,internal val request:ByteArray){internal var live=true;internal var facts:Witness.Facts?=null;internal var engine:Any?=null;internal var subsystem:Any?=null}
    class Report internal constructor(internal val client:Client,internal val facts:Witness.Facts)
    private val helpers=IdentityHashMap<Helper,Boolean>()
    private val clients=IdentityHashMap<Client,Boolean>()
    private val reports=IdentityHashMap<Report,Boolean>()
    fun helper(actual:Any,nonce:ByteArray,facts:Witness.Facts):Helper {
        require(helpers.size<8&&helpers.keys.none{it.actual===actual})
        return Helper(this,actual,nonce.copyOf(),facts).also{helpers[it]=true}
    }
    fun reserve(helper:Helper,actual:Any,generation:Long=helper.facts.generation):Client {
        require(helper.issuer===this&&helpers[helper]==true&&clients.size<8&&clients.keys.none{it.actual===actual})
        return Client(this,helper,actual,Witness.payload(helper.nonce,Witness.nonce(),generation)).also{clients[it]=true}
    }
    fun admit(client:Client,facts:Witness.Facts):Report {
        require(client.issuer===this&&clients.containsKey(client)&&client.live&&client.engine!=null&&client.subsystem!=null&&client.facts==null&&reports.size<128)
        val checked=Witness.decode(facts.wire,client.request)
        require(helpers[client.helper]==true&&checked.namespace.contentEquals(client.helper.facts.namespace)&&checked.policy.contentEquals(client.helper.facts.policy)&&checked.generation==client.helper.facts.generation)
        client.facts=checked
        return Report(client,checked).also{reports[it]=true}
    }
    fun bind(client:Client,engine:Any,subsystem:Any){
        require(client.issuer===this&&clients.containsKey(client)&&client.live&&client.engine==null&&client.subsystem==null)
        require(clients.keys.none{it.engine===engine||it.subsystem===subsystem})
        client.engine=engine;client.subsystem=subsystem
    }
    fun resolve(report:Report,client:Client):Witness.Facts {
        require(reports.containsKey(report)&&report.client===client&&client.issuer===this&&clients.containsKey(client)&&client.live&&helpers[client.helper]==true)
        return report.facts
    }
    fun invalidate(client:Client){require(client.issuer===this&&clients.containsKey(client));client.live=false}
    fun invalidateHelper(helper:Helper){require(helper.issuer===this&&helpers.containsKey(helper));helpers[helper]=false}
}
