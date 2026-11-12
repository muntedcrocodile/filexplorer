// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.connection.channel.direct.SessionFactory
import java.io.IOException
import java.io.OutputStream

/** SSHJ 0.41.2 retains a channel packet when flush throws. Revoke BEFORE releasing the
 * actual ChannelOutputStream monitor shared by peer/close cleanup, including failures
 * before a raw socket call. No journal/issuer/caller callback runs in this monitor. */
internal fun ownedSftpOutput(actual: OutputStream, socket: OwnedSshSocket): OutputStream = object : OutputStream() {
    private fun guarded(action: () -> Unit) = synchronized(actual) {
        if (socket.outputRevoked()) throw IOException("Owned SFTP output revoked")
        try { action() } catch (failure: Throwable) { socket.revokeOutput(); throw failure }
    }
    override fun write(value: Int) = guarded { actual.write(value) }
    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        checkBounds(bytes, offset, length)
        guarded { actual.write(bytes, offset, length) }
    }
    override fun flush() = guarded { actual.flush() }
    override fun close() = guarded { actual.close() }
}

internal fun ownedSftpSessions(factory: SessionFactory, socket: OwnedSshSocket): SessionFactory = object : SessionFactory by factory {
    override fun startSession(): Session {
        val actual = factory.startSession()
        return object : Session by actual {
            override fun startSubsystem(name: String): Session.Subsystem {
                check(name == "sftp")
                val subsystem = actual.startSubsystem(name)
                val output = ownedSftpOutput(subsystem.outputStream, socket)
                return object : Session.Subsystem by subsystem { override fun getOutputStream() = output }
            }
        }
    }
}

/** B1 only: actual capture precedes every getter/wrapper; opaque failure stays held. */
internal fun ownedSftpSessions(factory: SessionFactory, socket: OwnedSshSocket,
    resources: SftpOwnedResources): SessionFactory = object : SessionFactory by factory {
    override fun startSession(): Session {
        val actual = resources.session { factory.startSession() }
        return object : Session by actual {
            override fun close() = resources.closeCaptured(actual)
            override fun startSubsystem(name: String): Session.Subsystem {
                check(name == "sftp")
                val sub = resources.subsystem { actual.startSubsystem(name) }
                val output = ownedSftpOutput(sub.outputStream, socket)
                return object : Session.Subsystem by sub {
                    override fun getOutputStream() = output
                    override fun close() = resources.closeCaptured(sub)
                }
            }
        }
    }
}
