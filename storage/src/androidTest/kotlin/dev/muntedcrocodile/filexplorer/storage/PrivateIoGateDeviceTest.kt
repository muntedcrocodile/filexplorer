package dev.muntedcrocodile.filexplorer.storage

import android.test.InstrumentationTestCase
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

/** Real Android JNI/kernel engineering proof in an isolated test package. No generic Local,
 * managed catalog, full Application, authenticated protocol or GrapheneOS parity inference. */
@Suppress("DEPRECATION")
class PrivateIoGateDeviceTest:InstrumentationTestCase(){
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error(failure.toString())}
    fun testActualAndroidRootOfdPrivateStrictEofAndDisposition()=runBlocking {
        val context=instrumentation.targetContext
        // Freeze supplied actual platform facts without invoking the IO-producing noBackup getter.
        val application=context.applicationInfo;val dataDir=application.dataDir;val uid=application.uid;val packageName=context.packageName
        val childName="native-device-proof-${UUID.randomUUID()}"
        var gateOpening:PrivateIoGateOpening?=null
        var bootstrap:PrivateIoAndroidRootOpening?=null
        var closed=false
        try{
            val gate=PrivateIoGate.open{gateOpening=it}
            val parent=gate.enrollAndroidApplicationRoot(packageName,uid,dataDir){bootstrap=it}
            val facts=checkNotNull(checkNotNull(bootstrap).facts())
            assertEquals(uid.toLong(),facts.appUid)
            assertEquals(448,facts.appMode and 511)
            assertTrue(facts.childMode and 511 in setOf(448,505))
            val member=parent.child(childName,true){}
            val evidence=gate.initializeEvidence{}
            val owner=member.claimFile(".proof:owner",PrivateIoFilePurpose.OWNER_LOCK){}
            var duplicate:PrivateIoFileOpening?=null
            try{member.claimFile(".proof:owner",PrivateIoFilePurpose.OWNER_LOCK){duplicate=it};fail("Duplicate owner admitted")}
            catch(expected:StorageFailure){assertEquals(FailureCode.CONFLICT,expected.failure.code)}
            duplicate?.close()?.ok()
            assertEquals(0L,owner.size()) // Original actual descriptor remains usable.
            val actualOwner=Any()
            val namespace=PrivateContentNamespace.openArchive(member,member.bindStore(owner,actualOwner),actualOwner,evidence){}
            val bytes=ByteArray(70_001){(it%251).toByte()}
            val producer=namespace.createArchiveOutput("raw 界.zip",bytes.size.toLong(),maxBorrowBytes=bytes.size+1L){}
            var position=0
            while(position<bytes.size){val n=producer.write(bytes,position,minOf(32768,bytes.size-position));assertTrue(n>0);position+=n}
            val seal=producer.seal()
            val routes=LocalPrivateReadRouter.create(gate,evidence);routes.register(namespace)
            val backend=LocalStorageBackend.configuredPrivateOnly(gate,evidence,routes)
            val workspace=BackendFileWorkspace(BackendRegistry(listOf(backend)))
            assertTrue(workspace.openRead(seal.source.location,seal.source.expected) is Outcome.Failed)
            val request=StrictReadRequest(seal.source,bytes.size+1L)
            var reader:OwnedStrictRead?=null
            workspace.openReadPrivateStrict(request,producer.borrowReadAdmission(bytes.size+1L)){actual->
                assertNull(reader);reader=actual;assertEquals(StrictReadState.OPENING,actual.snapshot().state)
            }.ok()
            val actual=checkNotNull(reader);val output=ByteArrayOutputStream();val buffer=ByteArray(32768)
            while(true){val n=actual.read(buffer);if(n == -1)break;assertTrue(n in 1..buffer.size);output.write(buffer,0,n)}
            val receipt=actual.finish().ok()
            assertEquals(request,receipt.request);assertEquals(bytes.size.toLong(),receipt.observedBytes)
            assertTrue(receipt.eofObserved);assertTrue(receipt.checks.containsAll(StrictReadCheck.entries))
            assertTrue(bytes.contentEquals(output.toByteArray()))
            producer.settleBorrowedRead(actual).ok()
            assertEquals(StrictReadState.CLOSED,actual.snapshot().state)
            producer.dispose{}.ok()
            assertEquals(PrivateContentProducerState.DISPOSED,producer.state())
            assertTrue(member.probe("raw 界.zip"){} is PrivateIoProbe.Missing)
            owner.closeAndJoin().ok()
            gate.closeAndJoin().ok();closed=true
        }finally{
            if(!closed)gateOpening?.closeAndJoin() // Failed original custody is never cleared/reset.
            // Only this test-created directory, and only after positive original gate retirement.
            if(closed){val owned=File(dataDir,"no_backup/$childName");assertTrue(owned.deleteRecursively())}
        }
    }
}
