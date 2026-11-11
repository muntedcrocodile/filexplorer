package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.MutationGuarantee
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.file.*
import java.security.MessageDigest

class ArchiveAdmissionsVersionTest {
    @Test fun strongOnlyArchiveCodecRefusesToSilentlyDropObservedPathConsent()=fixture{root->
        val original=records(root).first();val request=original.request
        val disk=DiskBackend()
        val source=runBlocking{(disk.inspect(request.sources.single().location) as Outcome.Success).value}
        val parent=runBlocking{(disk.inspect(request.destinationDirectory) as Outcome.Success).value}
        val consent=ObservedPathConsent(listOf(ObservedPathSource(source.location,PathObservation.from(source))),
            ObservedPathDirectory(parent.location,PathObservation.from(parent)),java.time.Instant.now())
        val store=Files.createDirectory(root.resolve("journal"))
        ArchiveAdmissions(store).use{
            try{it.commit(listOf(original.copy(request=request.copy(observedPath=consent))));fail("Unsupported permission choice was silently dropped")}
            catch(_:IllegalArgumentException){}
            assertTrue(it.poisoned)
        }
        assertEquals("real observed private bytes",Files.readString(root.resolve("private-input")))
    }
    private fun fixture(block:(Path)->Unit){val root=Files.createTempDirectory("admission-version-");try{block(root)}finally{Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}}}
    private fun records(root:Path):List<ArchiveAdmission> = runBlocking {
        val disk=DiskBackend();val source=Files.writeString(root.resolve("private-input"),"real observed private bytes")
        val destination=Files.createDirectory(root.resolve("chosen"));val child=Files.createDirectory(destination.resolve("direct"))
        suspend fun observed(path:Path)=(disk.inspect(disk.location(path)) as Outcome.Success).value
        val input=observed(source);val anchor=observed(destination);val parent=observed(child)
        val binding=DirectoryBinding(DirectoryIdentity(anchor.location,anchor.evidence.objectToken!!),listOf(DirectoryIdentity(parent.location,parent.evidence.objectToken!!)))
        listOf(false to false,false to true,true to false,true to true).mapIndexed{index,(time,mode)->
            ArchiveAdmission("00000000-0000-0000-0000-00000000000${index+1}",OperationRequest.Copy(listOf(SourceObject(input.location,input.evidence)),parent.location,TransferOptions(CopyVerification.SHA256_READ_BACK,time,mode),binding),
                if(index%2==0)AdmissionPhase.TRACKING else AdmissionPhase.UNKNOWN,if(index%2==0)JobId("observed-fixture-$index")else null,if(index%2==0)MutationGuarantee.CHECKED else MutationGuarantee.CONDITIONAL)
        }
    }
    private fun digest(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun signed(payload:ByteArray)=digest(payload)+payload
    @Test fun allV2PreservationCombinationsReopenExactlyWithoutContentEffects()=fixture{root->
        val expected=records(root);val store=Files.createDirectory(root.resolve("journal"))
        ArchiveAdmissions(store).use{it.commit(expected);assertFalse(it.poisoned)}
        val bytes=Files.readAllBytes(store.resolve("admissions.bin"));assertEquals(2,ByteBuffer.wrap(bytes,32,4).int)
        ArchiveAdmissions(store).use{reopened->assertEquals(expected,reopened.records);assertTrue(reopened.blocked);assertFalse(reopened.poisoned)}
        assertEquals("real observed private bytes",Files.readString(root.resolve("private-input")))
        assertEquals(setOf("direct"),Files.list(root.resolve("chosen")).use{it.map{p->p.fileName.toString()}.toList().toSet()})
        assertArrayEquals(bytes,Files.readAllBytes(store.resolve("admissions.bin")))
    }
    @Test fun frozenGenuineV1ReopensAndExplicitV2CommitPreservesEveryOldFact()=fixture{root->
        val fixture=javaClass.getResourceAsStream("/archive-admissions-v1.bin")!!.use{it.readBytes()}
        assertEquals("9bb4c9451d5e042f836ad348242e703d305b06c0315c3ee782b6622d293b78ba",digest(fixture).joinToString(""){"%02x".format(it)})
        val store=Files.createDirectory(root.resolve("journal"));Files.write(store.resolve("admissions.bin"),fixture)
        val prior=ArchiveAdmissions(store).use{old->
            assertFalse(old.poisoned);assertTrue(old.blocked);val records=old.records
            assertEquals(listOf(AdmissionPhase.TRACKING,AdmissionPhase.UNKNOWN),records.map{it.phase})
            assertEquals(JobId("actual-prior-completed"),records[0].job);assertNull(records[1].job)
            assertTrue(records.all{it.request.options==TransferOptions(CopyVerification.SHA256_READ_BACK,false,false)})
            assertArrayEquals(fixture,Files.readAllBytes(store.resolve("admissions.bin"))) // opening is not a commit/replay
            old.commit(records);records
        }
        assertEquals(2,ByteBuffer.wrap(Files.readAllBytes(store.resolve("admissions.bin")),32,4).int)
        ArchiveAdmissions(store).use{assertEquals(prior,it.records);assertTrue(it.blocked);assertFalse(it.poisoned)}
        assertEquals(setOf("journal"),Files.list(root).use{it.map{p->p.fileName.toString()}.toList().toSet()})
    }
    @Test fun malformedVersionBooleansChecksumTruncationAndTrailingBytesFailClosedWithoutReset()=fixture{root->
        val expected=records(root);val good=Files.createDirectory(root.resolve("good"))
        ArchiveAdmissions(good).use{it.commit(expected.take(1))}
        val raw=Files.readAllBytes(good.resolve("admissions.bin"));val payload=raw.copyOfRange(32,raw.size)
        val hostile=listOf(
            signed(payload.copyOf().also{ByteBuffer.wrap(it).putInt(99)}),
            signed(payload.copyOf().also{ByteBuffer.wrap(it).putInt(4,33)}),
            signed(payload.copyOf().also{it[it.lastIndex]=2}),
            signed(payload.copyOf().also{it[it.lastIndex-1]=(-1).toByte()}),
            raw.copyOf().also{it[0]=(it[0].toInt() xor 1).toByte()},
            signed(payload.copyOf(payload.size-1)), signed(payload+byteArrayOf(0)),
        )
        hostile.forEachIndexed{index,bytes->
            val store=Files.createDirectory(root.resolve("bad-$index"));val file=Files.write(store.resolve("admissions.bin"),bytes)
            repeat(2){ArchiveAdmissions(store).use{journal->
                assertTrue(journal.blocked);assertTrue(journal.poisoned)
                try{journal.commit(emptyList());fail("Poisoned codec reset state")}catch(_:IllegalStateException){}
                assertArrayEquals(bytes,Files.readAllBytes(file))
            }}
        }
        assertEquals("real observed private bytes",Files.readString(root.resolve("private-input")))
    }
    @Test fun invalidEncodeStillPoisonsOwnerAndRetainsPreviousCommittedState()=fixture{root->
        val expected=records(root);val store=Files.createDirectory(root.resolve("journal"))
        ArchiveAdmissions(store).use{journal->
            journal.commit(expected);val prior=Files.readAllBytes(store.resolve("admissions.bin"))
            val invalid=expected.first().let{it.copy(request=it.request.copy(options=it.request.options.copy(copyVerification=CopyVerification.BYTE_COUNT)))}
            try{journal.commit(listOf(invalid));fail("Invalid verification encoded")}catch(_:IllegalArgumentException){}
            assertTrue(journal.poisoned);assertTrue(journal.blocked);assertEquals(expected,journal.records);assertArrayEquals(prior,Files.readAllBytes(store.resolve("admissions.bin")))
            try{journal.commit(expected);fail("Poisoned owner replayed commit")}catch(_:IllegalStateException){}
        }
        ArchiveAdmissions(store).use{assertEquals(expected,it.records);assertFalse(it.poisoned)}
    }
}
