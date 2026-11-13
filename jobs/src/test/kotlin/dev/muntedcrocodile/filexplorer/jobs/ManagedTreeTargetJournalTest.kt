package dev.muntedcrocodile.filexplorer.jobs

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class ManagedTreeTargetJournalTest {
    private fun image(): JobJournalImage {
        val root = Location.Local(AbsolutePath("/private/tree"))
        val leaf = Location.Local(AbsolutePath("/private/tree/file"))
        val nativeMode = Metadata.Reported(PosixMode(0x180))
        val nativeTime = Metadata.Reported(Instant.ofEpochSecond(50))
        fun source(location:Location,size:Long)=SourceObject(location,ObjectEvidence("inode:$location","revision:$location",Metadata.Reported(size),nativeTime))
        val rootSource=source(root,4096);val fileSource=source(leaf,3)
        val origin=Location.Archive(Location.Local(AbsolutePath("/original 界.zip")),"dir/file")
        val intent=ManagedTreeTargetMetadata(1,origin,false,EntryMetadata(
            type=Metadata.Reported(EntryType.REGULAR_FILE),mode=Metadata.Reported(PosixMode(0)),
            modified=Metadata.Synthetic(Instant.ofEpochSecond(1),"Archive local time interpretation"),
            owner=Metadata.Reported(Principal(42,"archive owner")),sizeBytes=Metadata.Reported(3)),
            policy=ManagedTreeMetadataPolicy.REPORT_LOSSES,
            knownSourceLosses=listOf(ManagedTreeMetadataLoss(ManagedTreeMetadataField.MODIFIED_TIME,ManagedTreeSourceLoss.SYNTHETIC_TIME))).owned()
        val plan=RecursivePlan(listOf(
            PlannedNode(0,null,0,rootSource,"tree",EntryType.DIRECTORY,Metadata.Reported(PosixMode(0x1c0)),nativeTime,null,unknown(),unknown(),
                ManagedTreeTargetMetadata(0,null,true,EntryMetadata()).owned()),
            PlannedNode(1,0,0,fileSource,"file",EntryType.REGULAR_FILE,nativeMode,nativeTime,null,unknown(),unknown(),intent)),
            RecursiveJobLimits(),3,0)
        val destination=Location.Local(AbsolutePath("/target"))
        val binding=DirectoryBinding(DirectoryIdentity(destination,"target-inode"))
        val request=OperationRequest.Copy(listOf(rootSource),destination,TransferOptions(CopyVerification.SHA256_READ_BACK),binding)
        val items=plan.nodes.map { node -> WorkItem(ItemSnapshot(ItemId("item-${node.index}"),node.source.location,null,
            ItemState.PENDING,0,node.source.expected.sizeBytes.valueOrNull(),null,emptyList(),emptyList())) }.toMutableList()
        return JobJournalImage(listOf(WorkJob(JobId("job"),request,MutationGuarantee.CHECKED,JobState.QUEUED,items,binding=binding,plan=plan)),emptyList())
    }
    @Test fun schema13KeepsOriginalTargetAttributesSeparateFromActualSourceAndOldWritersRefuse() {
        val original=image()
        for(version in 10..12)assertThrows(IllegalArgumentException::class.java){JournalCodec.encodeImage(original,version)}
        val decoded=JournalCodec.decodeImage(JournalCodec.encodeImage(original,13))
        assertEquals(original,decoded)
        val node=decoded.jobs.single().plan!!.nodes[1]
        assertEquals(Metadata.Reported(PosixMode(0x180)),node.mode)
        assertEquals(Metadata.Reported(PosixMode(0)),node.targetMetadata!!.archiveMetadata.mode)
        assertTrue(node.targetMetadata.archiveMetadata.modified is Metadata.Synthetic)
        assertEquals(4096L,decoded.jobs.single().plan!!.nodes[0].source.expected.sizeBytes.valueOrNull())
        assertEquals(3L,decoded.jobs.single().plan!!.knownBytes)
    }
    @Test fun boundedIteratorFreezesLossesWithoutTrustingCallerSizeOrIndexAndRejectsMismatchedNode() {
        val original=image();val node=original.jobs.single().plan!!.nodes[1]
        val losses=mutableListOf(ManagedTreeMetadataLoss(ManagedTreeMetadataField.MODIFIED_TIME,ManagedTreeSourceLoss.SYNTHETIC_TIME))
        val hostile=object:AbstractList<ManagedTreeMetadataLoss>(){
            override val size:Int get()=error("Caller size must not be consulted")
            override fun get(index:Int):ManagedTreeMetadataLoss=error("Caller index must not be consulted")
            override fun iterator():Iterator<ManagedTreeMetadataLoss> = losses.iterator()
        }
        val frozen=node.targetMetadata!!.copy(knownSourceLosses=hostile).owned()
        losses.clear();assertEquals(1,frozen.knownSourceLosses.size)
        assertThrows(UnsupportedOperationException::class.java){(frozen.knownSourceLosses as MutableList).clear()}
        val badPlan=original.jobs.single().plan!!.copy(nodes=listOf(original.jobs.single().plan!!.nodes[0],node.copy(targetMetadata=frozen.copy(nativeIndex=0))))
        assertThrows(IllegalArgumentException::class.java){JournalCodec.encodeImage(original.copy(jobs=listOf(original.jobs.single().copy(plan=badPlan))),13)}
    }
    @Test fun restartRetainsFullIntentButCannotReconstructNativeConsumerOrWakeOriginalTree()=runBlocking {
        var saved=JournalCodec.encodeImage(image(),13);var effects=0
        val journal=object:JobJournal{
            override fun load()=saved.copyOf()
            override fun save(bytes:ByteArray){saved=bytes.copyOf()}
            override fun close(){}
        }
        val backend=object:StorageBackend by LocalStorageBackend(){
            override suspend fun inspect(location:Location):Outcome<DirectoryEntry>{effects++;error("Recovered private facts must not acquire IO")}
        }
        val engine=DurableJobEngine.open(BackendRegistry(listOf(backend)),journal)
        try {
            val job=(engine.jobs() as Outcome.Success).value.single()
            assertEquals(JobState.NEEDS_ATTENTION,job.state)
            assertEquals(0,effects)
            assertEquals(image().jobs.single().plan,JournalCodec.decodeImage(saved).jobs.single().plan)
            assertTrue(engine.control(job.id,JobControl.Resume) is Outcome.Failed)
        }finally{engine.shutdown()}
    }
}
