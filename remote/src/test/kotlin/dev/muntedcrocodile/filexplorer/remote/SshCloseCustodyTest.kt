// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.remote

import dev.muntedcrocodile.filexplorer.core.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.Base64
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Actual Socket.close state transitions, no network/fixture or private credentials. */
class SshCloseCustodyTest {
    private class FaultSocket(private val afterNative:Boolean):OwnedSshSocket() {
        var attempts=0
        override fun closeNativeSocket() {
            attempts++
            if(afterNative){super.closeNativeSocket();throw IOException("owned after-native close fault")}
            if(attempts==1)throw IOException("owned before-native close fault")
            super.closeNativeSocket()
        }
        fun fixtureForceClose()=super.closeNativeSocket()
    }
    private fun transport(socket:OwnedSshSocket):SshPtyTransport {
        val wire=ByteArrayOutputStream();DataOutputStream(wire).use{it.writeInt(11);it.writeBytes("ssh-ed25519");it.writeInt(32);it.write(ByteArray(32))}
        val pin=SftpHostKey.fromOpenSshPublicKey("ssh-ed25519 "+Base64.getEncoder().encodeToString(wire.toByteArray()))
        val profile=SftpProfile(RemoteEndpoint(EndpointId("pure-close"),RemoteProtocol.SFTP,"127.0.0.1",1),"fixture",listOf(pin),SftpCredentials{error("Must not acquire")})
        return SshPtyTransport(profile,SshPtyRequest(TerminalSize(80,24,0,0),"xterm-256color"),socket)
    }
    @Test fun nativeCloseThenThrowNeverBecomesConfirmedFromIsClosedOrLaterNoop() {
        val socket=FaultSocket(true)
        try {
            val transport=transport(socket)
            assertFalse(transport.abortSocketFirst().socketClosed);assertTrue(socket.isClosed)
            assertFalse(transport.localCloseStatus().socketClosed)
            assertFalse(transport.abortSocketFirst().socketClosed)
            assertFalse(transport.localCloseStatus().libraryCleanupComplete);assertEquals(1,socket.attempts)
        } finally {socket.fixtureForceClose()}
    }
    @Test fun failureBeforeNativeCloseCannotRetryIntoSuccess() {
        val socket=FaultSocket(false)
        try {
            val transport=transport(socket)
            assertFalse(transport.abortSocketFirst().socketClosed);assertFalse(socket.isClosed)
            assertFalse(transport.abortSocketFirst().socketClosed)
            assertFalse(transport.localCloseStatus().socketClosed);assertEquals(1,socket.attempts)
        } finally {socket.fixtureForceClose()}
    }
    private class MemorySocket:OwnedSshSocket() {
        var writes=0;var flushes=0;var closes=0;var failWrite=false
        val entered=CountDownLatch(1);val proceed=CountDownLatch(1)
        var block=false
        override fun nativeOutputStream()=object:OutputStream(){
            override fun write(value:Int)=write(byteArrayOf(value.toByte()))
            override fun write(bytes:ByteArray,offset:Int,length:Int){
                writes++;entered.countDown()
                if(block)check(proceed.await(2,TimeUnit.SECONDS))
                if(failWrite)throw IOException("owned raw write fault")
            }
            override fun flush(){flushes++}
        }
        override fun closeNativeSocket(){closes++;super.closeNativeSocket()}
    }
    private fun ioRefused(action:()->Unit){try{action();fail("Revoked operation must refuse")}catch(_:IOException){}}
    @Test fun confirmedCloseIsSingleAttemptAndStreamCloseCannotBypassIt() {
        val socket=MemorySocket();val out=socket.getOutputStream()
        out.write(byteArrayOf(1,2));out.flush()
        assertEquals(1,socket.writes);assertEquals(1,socket.flushes)
        out.close();socket.close();out.close()
        assertTrue(socket.outputRevoked());assertTrue(socket.rawCloseConfirmed());assertEquals(1,socket.closes)
        ioRefused{out.write(1)};ioRefused{out.write(byteArrayOf(3))};ioRefused{out.flush()};ioRefused{socket.getOutputStream()}
        assertEquals(1,socket.writes);assertEquals(1,socket.flushes)
    }
    @Test fun encryptedWriteBoundAndRawFailureRevokeWithoutRetry() {
        val socket=MemorySocket();val out=socket.getOutputStream()
        try{out.write(ByteArray(OwnedSshSocket.MAX_ENCRYPTED_WRITE+1));fail("Bound must precede raw IO")}catch(_:IllegalArgumentException){}
        assertEquals(0,socket.writes)
        socket.failWrite=true;ioRefused{out.write(byteArrayOf(1))}
        assertTrue(socket.outputRevoked());ioRefused{out.write(2)};ioRefused{out.flush()}
        assertEquals(1,socket.writes);assertEquals(0,socket.flushes);socket.close()
    }
    @Test fun revocationDoesNotWaitForAlreadyAdmittedBlockedNetworkDelegate() {
        val socket=MemorySocket().apply{block=true};val out=socket.getOutputStream()
        val pool=Executors.newFixedThreadPool(2)
        try {
            val original=pool.submit{out.write(byteArrayOf(1))}
            assertTrue(socket.entered.await(1,TimeUnit.SECONDS))
            pool.submit{socket.revokeOutput();socket.close()}.get(1,TimeUnit.SECONDS)
            assertFalse(original.isDone) // an admitted original IO can remain in-flight/UNKNOWN
            ioRefused{out.write(2)};ioRefused{out.flush()};assertEquals(1,socket.writes)
            socket.proceed.countDown();original.get(1,TimeUnit.SECONDS)
        } finally {socket.proceed.countDown();socket.close();pool.shutdownNow()}
    }
    @Test fun concurrentCloseDoesNotAttemptRawCloseAgainOrInventConfirmation() {
        val entered=CountDownLatch(1);val proceed=CountDownLatch(1);val attempts=AtomicInteger()
        val socket=object:OwnedSshSocket(){override fun closeNativeSocket(){attempts.incrementAndGet();entered.countDown();check(proceed.await(2,TimeUnit.SECONDS));super.closeNativeSocket()}}
        val pool=Executors.newSingleThreadExecutor()
        try {
            val first=pool.submit{socket.close()};assertTrue(entered.await(1,TimeUnit.SECONDS))
            assertTrue(socket.outputRevoked());assertFalse(socket.rawCloseConfirmed())
            ioRefused{socket.close()};assertEquals(1,attempts.get());assertFalse(socket.rawCloseConfirmed())
            proceed.countDown();first.get(1,TimeUnit.SECONDS)
            assertTrue(socket.rawCloseConfirmed());socket.close();assertEquals(1,attempts.get())
        } finally {proceed.countDown();pool.shutdownNow()}
    }

}
