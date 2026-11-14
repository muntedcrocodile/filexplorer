package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.zip.GZIPOutputStream
import org.tukaani.xz.XZOutputStream
import org.tukaani.xz.LZMA2Options
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel

class NativeTreeBatchTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private fun zip(entries:List<Pair<String,ByteArray>>,encrypted:Boolean=false)=ByteArrayOutputStream().also{output->
        if(encrypted)net.lingala.zip4j.io.outputstream.ZipOutputStream(output,"FixtureOnly".toCharArray()).use{zip->
            for((name,bytes)in entries){zip.putNextEntry(net.lingala.zip4j.model.ZipParameters().apply{
                fileNameInZip=name;entrySize=bytes.size.toLong();isEncryptFiles=true
                encryptionMethod=net.lingala.zip4j.model.enums.EncryptionMethod.AES
                aesKeyStrength=net.lingala.zip4j.model.enums.AesKeyStrength.KEY_STRENGTH_256
            });zip.write(bytes);zip.closeEntry()}
        }else ZipOutputStream(output).use{zip->for((name,bytes)in entries){
            zip.putNextEntry(ZipEntry(name).apply{method=ZipEntry.STORED;size=bytes.size.toLong();compressedSize=size;crc=CRC32().also{it.update(bytes)}.value})
            zip.write(bytes);zip.closeEntry()
        }}
    }.toByteArray()
    private fun tar(entries:List<Pair<String,ByteArray>>,format:ArchiveFormat)=ByteArrayOutputStream().also{output->
        val encoded=when(format){ArchiveFormat.TAR_GZ->GZIPOutputStream(output);ArchiveFormat.TAR_XZ->XZOutputStream(output,LZMA2Options());else->output}
        TarArchiveOutputStream(encoded).use{tar->for((name,bytes)in entries){tar.putArchiveEntry(TarArchiveEntry(name).apply{size=bytes.size.toLong()});tar.write(bytes);tar.closeArchiveEntry()}}
    }.toByteArray()
    private fun seven(entries:List<Pair<String,ByteArray>>):ByteArray{
        val channel=SeekableInMemoryByteChannel();val seven=SevenZOutputFile(channel)
        return try{
            for((name,bytes)in entries){seven.putArchiveEntry(SevenZArchiveEntry().apply{this.name=name});seven.write(bytes);seven.closeArchiveEntry()}
            seven.finish();channel.array().copyOf(channel.size().toInt())
        }finally{seven.close()}
    }
    private suspend fun fixture(bytes:ByteArray,format:ArchiveFormat,password:CharArray?=null,
        action:suspend(ArchiveSourcesTest.Fixture,NativeArchiveSession,ArchivePrivateTrees)->Unit){
        val f=ArchiveSourcesTest().Fixture(bytes,includeTree=true,includeTreeCatalog=true)
        var stage:ArchivePrivateTreeStage?=null;var producer:PrivateArchiveTreeProducer?=null;var manifest:PrivateArchiveTreeManifest?=null
        val trees=ArchivePrivateTrees.open(f.treeNamespace!!,f.pool,{},onProducerCaptured={s,p->stage=s;producer=p},onManifestCaptured={s,p,m,_->stage=s;producer=p;manifest=m})
        var session:ArchiveSession?=null
        try{
            val opened=ArchiveService(f.files,f.pool).openObserved(f.request(bytes.size.toLong()+1),format,ArchiveConsent.EXPLICIT_UNVERSIONED_STAGING,password,retain={}) as NativeArchiveSession
            session=opened;action(f,opened,trees)
        }finally{
            val m=manifest;val p=producer;val s=stage
            if(m!=null&&p!=null&&s!=null){
                try{
                    val native=f.treeCatalog!!;val catalog=f.treeCatalogIdentity
                    native.freezeForDisposition(catalog,p,m).ok();var actor:ManagedTreeDisposition?=null
                    native.disposeTree(catalog,p,m,Any()){actor=it}.ok();s.acknowledgeDisposition(actor!!).ok()
                    trees.closeAndJoin().ok();(session as AsyncContentClose).closeAndJoin().ok();f.teardown()
                }catch(error:Throwable){ArchiveHeldTestOwners.retain(f,trees,session,stage,producer,manifest);throw error}
            }else ArchiveHeldTestOwners.retain(f,trees,session,stage,producer) // Unknown/incomplete retained through fork exit, NOT typed cleanup.
        }
    }
    private suspend fun all(session:ArchiveSession)=session.selectForExtraction(listOf(Location.Archive(session.container,"")))
    @Test fun tenThousandActualZipFilesUseOneOwnedCodecLoanAndExactNamespace()=runBlocking {
        val members=(0 until 10_000).map{"f$it" to byteArrayOf((it%127).toByte())}
        fixture(zip(members),ArchiveFormat.ZIP){f,session,trees->
            session.stageNativeTree(all(session),"tree",ExtractionOptions(),trees){}
            val fact=trees.inspect().entry!!;assertEquals(10_000,fact.sealedFiles);assertEquals(10_000,fact.capturedWriters);assertEquals(1,fact.codecLoansCaptured)
            val root=f.root.resolve("private/tree-slot/tree")
            assertEquals(members.map{it.first}.toSet(),Files.list(root).use{files->files.map{it.fileName.toString()}.toList().toSet()})
            for((name,bytes)in members){assertFalse(Files.isSymbolicLink(root.resolve(name)));assertArrayEquals(bytes,Files.readAllBytes(root.resolve(name)))}
            assertTrue(f.gate.snapshot().ownedResources<20);assertEquals(1,f.captures.size)
            assertEquals(ArchiveTreePhase.AWAITING_ADMISSION,fact.phase);assertTrue(trees.closeAndJoin() is Outcome.Failed)
        }
    }
    @Test fun multipleEncryptedZipEntriesKeepParentAliasAndReclaimActualClosedChildren()=runBlocking {
        val members=(0 until 12).map{"file$it" to "encrypted member $it 雪".toByteArray()};val password="FixtureOnly".toCharArray()
        try{fixture(zip(members,true),ArchiveFormat.ZIP,password){f,session,trees->
            session.stageNativeTree(all(session),"tree",ExtractionOptions(),trees){}
            val fact=trees.inspect().entry!!;assertEquals(12,fact.sealedFiles);assertEquals(1,fact.codecLoansCaptured)
            for((name,bytes)in members)assertArrayEquals(bytes,Files.readAllBytes(f.root.resolve("private/tree-slot/tree/$name")))
        }}finally{password.fill('\u0000')}
    }
    @Test fun sequentialSevenZBatchUsesOriginalEntryOrderAcrossDirectoryGroups()=runBlocking {
        val members=(0 until 12).map{"${if(it%2==0)"b"else"a"}/file$it" to byteArrayOf(it.toByte(),21,34)}
        fixture(seven(members),ArchiveFormat.SEVEN_Z){f,session,trees->
            session.stageNativeTree(all(session),"tree",ExtractionOptions(),trees){}
            val fact=trees.inspect().entry!!;assertEquals(12,fact.sealedFiles);assertEquals(1,fact.codecLoansCaptured)
            for((name,bytes)in members)assertArrayEquals(bytes,Files.readAllBytes(f.root.resolve("private/tree-slot/tree/$name")))
        }
    }
    @Test fun tarGzipAndXzSelectionScansBoundedSourceButCreatesOnlyExactChosenFile()=runBlocking {
        val members=(0 until 12).map{"dir/file$it" to byteArrayOf(it.toByte(),55,89)}
        for(format in listOf(ArchiveFormat.TAR,ArchiveFormat.TAR_GZ,ArchiveFormat.TAR_XZ))fixture(tar(members,format),format){f,session,trees->
            val chosen=session.selectForExtraction(listOf(Location.Archive(session.container,"dir/file11")))
            session.stageNativeTree(chosen,"tree",ExtractionOptions(),trees){}
            val fact=trees.inspect().entry!!;assertEquals(1,fact.sealedFiles);assertEquals(1,fact.codecLoansCaptured)
            val root=f.root.resolve("private/tree-slot/tree")
            assertEquals(setOf("", "dir", "dir/file11"),Files.walk(root).use{files->files.map{root.relativize(it).toString()}.toList().toSet()})
            assertArrayEquals(members.last().second,Files.readAllBytes(root.resolve("dir/file11")))
        }
    }
    internal suspend fun laterCrcFailureRetainsEarlierActualSealedFileAndBothOriginalWriters(){
        val members=listOf("first" to byteArrayOf(3,5),"second" to byteArrayOf(8,13));val bytes=zip(members)
        val header=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val second=30+(header.getShort(26).toInt() and 65535)+(header.getShort(28).toInt() and 65535)+2
        val offset=second+30+(header.getShort(second+26).toInt() and 65535)+(header.getShort(second+28).toInt() and 65535)
        bytes[offset]=(bytes[offset].toInt() xor 1).toByte()
        fixture(bytes,ArchiveFormat.ZIP){f,session,trees->
            try{session.stageNativeTree(all(session),"tree",ExtractionOptions(),trees){};fail("No completed tree after later CRC error")}
            catch(error:ArchiveException){assertEquals(ArchiveCode.CORRUPT_OR_PASSWORD,error.code)}
            val fact=trees.inspect().entry!!;assertEquals(ArchiveTreePhase.ATTENTION,fact.phase);assertEquals(1,fact.sealedFiles)
            assertEquals(2,fact.capturedWriters);assertEquals(1,fact.codecLoansCaptured);assertTrue(fact.resourcesJoined)
            assertArrayEquals(members.first().second,Files.readAllBytes(f.root.resolve("private/tree-slot/tree/first")))
            assertArrayEquals(bytes.copyOfRange(offset,offset+2),Files.readAllBytes(f.root.resolve("private/tree-slot/tree/second")))
        }
    }
}

/** Intentionally incomplete tree gets its own existing Gradle forkEvery=1 class. */
class NativeTreeBatchCrcFailureTest {
    @Test fun laterCrcFailureRetainsEarlierActualSealedFileAndBothOriginalWriters()=runBlocking {
        NativeTreeBatchTest().laterCrcFailureRetainsEarlierActualSealedFileAndBothOriginalWriters()
    }
}
