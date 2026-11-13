package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

/** Actual native members/locks/namespaces, produced bytes, strict borrow and disposal.
 * This fixture does not certify Android Application identity, recovery or managed Copy. */
class ArchivePrivateContentsTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private inner class Fixture {
        val root=Files.createTempDirectory("archive-private-pool-")
        lateinit var opening:PrivateIoGateOpening
        val gate=PrivateIoGate.open{opening=it};val member=gate.enrollRoot(root){}
        val context=gate.initializeEvidence{}
        val namespaces=(0..3).map{index->
            val child=member.child("slot$index",true){};val owner=child.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){}
            val actual=Any();PrivateContentNamespace.openArchive(child,child.bindStore(owner,actual),actual,context){}
        }
        val captures=ArrayList<Pair<ArchivePrivateArtifact,PrivateContentProducer>>();var seals=0
        val pool=ArchivePrivateContents.open(namespaces,{},onProducerCaptured={artifact,producer->captures+=artifact to producer},onSealed={_,_->seals++},maxCacheBytes=1024*1024)
        val limits=ArchiveLimits(cacheBytes=1024*1024)
        fun budget()=Budget(limits,null)
        suspend fun close(){
            pool.closeAndJoin().ok();gate.closeAndJoin().ok()
            Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}
        }
        suspend fun teardownUnknown(){
            pool.closeAndJoin();opening.closeAndJoin()
            Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}
        }
    }
    @Test fun actualFourSlotsPreserveExactBasenamesAndRefuseFifthBeforeCreate()=runBlocking {
        val f=Fixture();val artifacts=ArrayList<ArchivePrivateArtifact>()
        try{
            repeat(4){index->
                val bytes=byteArrayOf(index.toByte(),13,29)
                val artifact=f.pool.produce(".雪 %2F.bin",32,128,f.budget(),{}){write(bytes)};artifacts+=artifact
                val source=artifact.source();assertEquals(".雪 %2F.bin",(source.location as Location.Local).navigationPath.value.substringAfterLast('/'))
                assertNotNull(source.expected.objectToken);assertNotNull(source.expected.revisionToken)
            }
            assertEquals(4,f.captures.size);assertEquals(4,f.seals)
            try{f.pool.produce("fifth",32,128,f.budget(),{fail("No fifth reservation")}){write(byteArrayOf(1))};fail("Four-slot capacity")}
            catch(error:ArchiveException){assertEquals(ArchiveCode.LIMIT,error.code)}
            assertEquals(4,f.captures.size);assertTrue(f.pool.inspect(2).ok().truncated)
            assertEquals(FailureCode.CONFLICT,(f.pool.closeAndJoin() as Outcome.Failed).failure.code)
            artifacts.forEach{it.closeAndJoin().ok();it.closeAndJoin().ok()};assertTrue(f.pool.inspect().ok().entries.isEmpty())
            f.close()
        }catch(failure:Throwable){f.teardownUnknown();throw failure}
    }
    @Test fun genuinePrivateStrictBorrowReadsProducedBytesAndHealthyDisposeReusesSameName()=runBlocking {
        val f=Fixture()
        try{
            val router=LocalPrivateReadRouter.create(f.gate,f.context);f.namespaces.forEach(router::register)
            val files=BackendFileWorkspace(BackendRegistry(listOf(LocalStorageBackend.configuredPrivateOnly(f.gate,f.context,router))))
            repeat(12){number->
                val bytes="real native generation $number café".toByteArray()
                val artifact=f.pool.produce("same.txt",128,1024,f.budget(),{}){write(bytes)}
                val producer=f.captures.last().second;val source=artifact.source();var actual:OwnedStrictRead?=null
                val request=StrictReadRequest(source,bytes.size.toLong()+1)
                files.openReadPrivateStrict(request,producer.borrowReadAdmission(request.maxObservedBytes)){actual=it}.ok()
                val output=java.io.ByteArrayOutputStream();val buffer=ByteArray(8)
                while(true){val n=actual!!.read(buffer);if(n == -1)break;output.write(buffer,0,n)}
                assertTrue(actual!!.finish().ok().eofObserved);producer.settleBorrowedRead(actual!!).ok()
                assertArrayEquals(bytes,output.toByteArray())
                assertTrue(files.openRead(source.location,source.expected) is Outcome.Failed) // Source facts grant no private read.
                artifact.closeAndJoin().ok();artifact.closeAndJoin().ok();assertTrue(f.pool.inspect().ok().entries.isEmpty())
            }
            f.close()
        }catch(failure:Throwable){f.teardownUnknown();throw failure}
    }
    @Test fun cooperativeCancelledKnownPartialUsesCleanupSealWithoutSourceOrSuccessHook()=runBlocking {
        val f=Fixture();var artifact:ArchivePrivateArtifact?=null;val entered=CompletableDeferred<Unit>()
        val original=CancellationException("Original private generation cancellation");var caught:Throwable?=null
        try{
            val caller=launch{try{f.pool.produce("partial",128,1024,f.budget(),{artifact=it}){write(byteArrayOf(5,8,13));entered.complete(Unit);awaitCancellation()}}
                catch(cancel:CancellationException){caught=cancel;throw cancel}}
            entered.await();caller.cancel(original);withTimeout(3000){caller.join()}
            assertTrue(generateSequence(caught){it.cause}.any{it===original});assertEquals(0,f.seals)
            try{artifact!!.source();fail("No successful source") }catch(_:ArchiveException){}
            artifact!!.closeAndJoin().ok();assertEquals(0,f.seals);assertTrue(f.pool.inspect().ok().entries.isEmpty())
            f.close()
        }catch(failure:Throwable){f.teardownUnknown();throw failure}
    }
    @Test fun futureAdmissionBudgetChangesKeepEveryOriginalReservationAndArtifactUnchanged()=runBlocking {
        val f=Fixture();val held=ArrayList<ArchivePrivateArtifact>()
        suspend fun refused(){
            val captures=f.captures.size
            try{f.pool.produce("refused",1,1,f.budget(),{fail("No reservation callback beyond new aggregate limit")}){write(byteArrayOf(1))};fail("Future admission refused")}
            catch(error:ArchiveException){assertEquals(ArchiveCode.LIMIT,error.code)}
            assertEquals(captures,f.captures.size)
        }
        try{
            val first=f.pool.produce("first",512L*1024,1024,f.budget(),{}){write(byteArrayOf(7))};held+=first
            val original=first.source()
            f.pool.setAdmissionBudget(256L*1024);refused()
            assertEquals(original,first.source());assertEquals(512L*1024,f.pool.inspect().ok().entries.single().reservedBytes)
            f.pool.setAdmissionBudget(2L*1024*1024)
            val larger=Budget(ArchiveLimits(cacheBytes=2L*1024*1024),null)
            val second=f.pool.produce("second",1536L*1024,1024,larger,{}){write(byteArrayOf(13))};held+=second
            assertEquals(setOf(512L*1024,1536L*1024),f.pool.inspect().ok().entries.map{it.reservedBytes}.toSet())
            f.pool.setAdmissionBudget(1024L*1024);refused();first.closeAndJoin().ok();refused()
            assertEquals(1L,second.source().expected.sizeBytes.valueOrNull())
            second.closeAndJoin().ok();assertTrue(f.pool.inspect().ok().entries.isEmpty())
            f.pool.setAdmissionBudget(4L*1024*1024*1024)
            val third=f.pool.produce("third",2L*1024*1024,1024,larger,{}){write(byteArrayOf(19))};held+=third
            for(invalid in listOf(0L,4L*1024*1024*1024+1))try{f.pool.setAdmissionBudget(invalid);fail("Budget bounds") }catch(_:IllegalArgumentException){}
            assertEquals(1L,third.source().expected.sizeBytes.valueOrNull());third.closeAndJoin().ok();f.close()
        }catch(error:Throwable){held.forEach{it.closeAndJoin()};f.teardownUnknown();throw error}
    }
}
