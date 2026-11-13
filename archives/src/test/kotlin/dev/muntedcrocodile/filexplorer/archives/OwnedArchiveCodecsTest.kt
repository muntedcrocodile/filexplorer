package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Actual host JNI, actual produced/sealed bytes and actual codec builders over owned
 * aliases. No Android, network, App graph or private-disposal acknowledgement claim. */
class OwnedArchiveCodecsTest {
    private fun <T> Outcome<T>.ok():T=when(this){is Outcome.Success->value;is Outcome.Failed->error("Fixture ${failure.code}")}
    private suspend fun fixture(bytes:ByteArray,action:suspend(OwnedArchiveCodecs,Budget)->Unit){
        val root=Files.createTempDirectory("owned-archive-codecs-");var opening:PrivateIoGateOpening?=null
        try{
            val gate=PrivateIoGate.open{opening=it};val member=gate.enrollRoot(root){}
            val owner=member.claimFile("owner.lock",PrivateIoFilePurpose.OWNER_LOCK){};val actual=Any()
            val context=gate.initializeEvidence{}
            val namespace=PrivateContentNamespace.openArchive(member,member.bindStore(owner,actual),actual,context){}
            val producer=namespace.createArchiveOutput("container",bytes.size.toLong(),16L*1024*1024){}
            var offset=0;while(offset<bytes.size){offset+=producer.write(bytes,offset,minOf(32768,bytes.size-offset))}
            val seal=producer.seal();val limits=ArchiveLimits();val budget=Budget(limits,currentCoroutineContext()[Job])
            val input=OwnedArchiveCodecs(producer,seal,limits)
            action(input,budget);assertEquals(0,input.pendingCount())
            producer.freezeAndJoin().ok();gate.closeAndJoin().ok()
        }finally{
            opening?.closeAndJoin()
            Files.deleteIfExists(root.resolve("container"));Files.deleteIfExists(root.resolve("owner.lock"));Files.delete(root)
        }
    }
    private fun bounds(budget:Budget)=PrivateSeekBounds(4L*1024*1024,100000,100000,budget.deadlineNanos)
    @Test fun actualZipCentralDirectoryAndPayloadUseNativeAliasAndOnceCapturedCloser()=runBlocking {
        val bytes="real café\r\n雪".toByteArray();val output=ByteArrayOutputStream()
        ZipOutputStream(output).use{it.putNextEntry(ZipEntry("dir/界.txt"));it.write(bytes);it.closeEntry()}
        fixture(output.toByteArray()){input,budget->
            val decoded=input.zip(bounds(budget),budget){zip,work->
                val rows=zip.entries.toList();assertEquals(listOf("dir/界.txt"),rows.map{it.name})
                work.input({zip.getInputStream(rows.single())}){it.readBytes()}
            }
            assertArrayEquals(bytes,decoded)
        }
    }
    @Test fun actualEncryptedSevenZHeaderAndPayloadUseSameOwnedOperationWorkHook()=runBlocking {
        val bytes=javaClass.getResourceAsStream("/sevenz/plain-aes.7z")!!.use{it.readBytes()}
        fixture(bytes){input,budget->
            val password="FixtureOnly".toCharArray()
            try{
                val decoded=input.seven(bounds(budget),budget,password){seven,work->
                    val rows=seven.entries.toList();assertEquals(1,rows.size)
                    work.input({seven.getInputStream(rows.single())}){it.readBytes()}
                }
                assertEquals("archive fixture: café 雪\n",String(decoded,Charsets.UTF_8))
            }finally{password.fill('\u0000')}
        }
    }
    @Test fun actualTarHeadersAndDataAreReadWithoutAnyPrivatePathOpener()=runBlocking {
        val data="owned tar bytes".toByteArray();val encoded=ByteArrayOutputStream()
        TarArchiveOutputStream(encoded).use{tar->tar.putArchiveEntry(TarArchiveEntry(".hidden").apply{size=data.size.toLong()});tar.write(data);tar.closeArchiveEntry()}
        fixture(encoded.toByteArray()){input,budget->
            val read=input.tar(bounds(budget),budget,ArchiveFormat.TAR){tar->
                assertEquals(".hidden",tar.nextEntry!!.name);val bytes=tar.readBytes();assertNull(tar.nextEntry);tar.verifyEnd();bytes
            }
            assertArrayEquals(data,read)
        }
    }
}
