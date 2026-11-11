// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote.namespaceh2

import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.connection.channel.direct.SessionFactory
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPEngine
import net.schmizz.sshj.sftp.PacketType
import java.io.InputStream
import java.util.concurrent.TimeUnit

/** Exact public delegation, TEST SOURCE ONLY. Actual caller owns SSH/socket retirement.
 * No user operation/client escapes before the canonical issuer admits this engine. */
internal class GuardedClient private constructor(val client:SFTPClient,val gate:StartupGate,val report:ProofIssuer.Report,val membership:ProofIssuer.Client) {
    companion object {
        fun open(ssh:SSHClient,issuer:ProofIssuer,helper:ProofIssuer.Helper):GuardedClient {
            val actualRef=Any();val membership=issuer.reserve(helper,actualRef)
            var gate:StartupGate?=null
            val factory=object:SessionFactory by ssh{
                override fun startSession():Session{
                    val actual=ssh.startSession()
                    return object:Session by actual{
                        override fun startSubsystem(name:String):Session.Subsystem{
                            require(name=="sftp");val sub=actual.startSubsystem(name)
                            val startup=StartupGate(sub.inputStream,membership.request);check(gate==null);gate=startup
                            return object:Session.Subsystem by sub{override fun getInputStream():InputStream=startup}
                        }
                    }
                }
            }
            var engine:SFTPEngine?=null
            try {
                engine=SFTPEngine(factory);issuer.bind(membership,engine,engine.subsystem);engine.timeoutMs=3000;engine.init()
                val req=engine.newExtendedRequest(Witness.NAME).putRawBytes(membership.request)
                check(req.requestID==1L)
                val response=engine.request(req).retrieve(3,TimeUnit.SECONDS)
                check(response.type==PacketType.EXTENDED_REPLY&&response.requestID==1L)
                val actualGate=checkNotNull(gate);val facts=checkNotNull(actualGate.facts)
                val report=issuer.admit(membership,facts)
                actualGate.releaseToLegacy()
                return GuardedClient(SFTPClient(engine),actualGate,report,membership)
            }catch(e:Exception){
                issuer.invalidate(membership)
                // Test fixture's actual socket is revoked/closed by owner before cleanup.
                // Do not invoke library channel.close/flush here on unknown writes.
                throw e
            }
        }
    }
}
