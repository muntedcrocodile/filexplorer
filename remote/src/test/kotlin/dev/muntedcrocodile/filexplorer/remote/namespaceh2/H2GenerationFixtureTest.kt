// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote.namespaceh2

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

/** Admin-owned ephemeral overlay policy only. No baseline/source/trust/profile changes. */
class H2GenerationFixtureTest {
    private fun command(vararg args:String):String{
        val p=ProcessBuilder(*args).redirectErrorStream(true).start()
        check(p.waitFor(5,TimeUnit.SECONDS)){"Bounded owned admin command"}
        val text=p.inputStream.readBytes();check(text.size<=4096&&p.exitValue()==0)
        return text.toString(Charsets.UTF_8).trim()
    }
    @Test fun realPolicyReplacementDoesNotRewriteOldHelperOrAdmitNewGeneration(){
        assumeTrue(!System.getenv("FILEXPLORER_FIXTURE_STATE").isNullOrEmpty())
        val cid=command("docker","ps","-q","--no-trunc","--filter","label=com.docker.compose.project=fx-proto-c7fc00511cba","--filter","label=com.docker.compose.service=ssh")
        check(cid.matches(Regex("[0-9a-f]{64}")))
        val image=command("docker","inspect",cid,"--format","{{.Config.Image}}")
        check(image.startsWith("local/filexplorer-h2:"))
        fun generation(n:Int){
            val script="import os,struct; p='/opt/filexplorer-h2/policy.bin'; b=bytearray(open(p,'rb').read()); assert len(b)==40 and b[:4]==b'FXP2'; b[20:28]=struct.pack('>Q',$n); q=p+'.new'; f=open(q,'wb'); f.write(b); f.close(); os.chmod(q,0o644); os.replace(q,p)"
            command("docker","exec","-u","0",cid,"python3","-c",script)
        }
        try{
            H2Fixture().use{f->val ssh=f.connect();val issuer=ProofIssuer();val helper=f.helper(ssh,issuer).first;assertEquals(1,helper.facts.generation)
                generation(2)
                val sub=ssh.client.startSession().startSubsystem("sftp");H2Fixture.init(sub)
                val stale=Witness.payload(helper.nonce,Witness.nonce(),1);H2Fixture.send(sub,H2Fixture.request(1,stale));val rejected=f.bounded{H2Fixture.receive(sub)}
                assertEquals(1,ByteBuffer.wrap(rejected,9,4).int);assertEquals(2,ByteBuffer.wrap(rejected,25,4).int)
                val fresh=issuer.reserve(helper,Any(),2);val second=ssh.client.startSession().startSubsystem("sftp");issuer.bind(fresh,Any(),second);H2Fixture.init(second)
                H2Fixture.send(second,H2Fixture.request(1,fresh.request));val raw=f.bounded{H2Fixture.receive(second)};val facts=Witness.decode(raw.copyOfRange(5,raw.size),fresh.request)
                assertEquals(2,facts.generation);assertEquals(1,helper.facts.generation)
                try{issuer.admit(fresh,facts);fail("Actual new policy cannot reuse old helper membership")}catch(_:IllegalArgumentException){}
            }
        }finally{generation(1)}
    }
}
