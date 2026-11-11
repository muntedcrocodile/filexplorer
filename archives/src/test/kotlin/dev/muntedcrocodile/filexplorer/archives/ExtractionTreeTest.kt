package dev.muntedcrocodile.filexplorer.archives

import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import java.nio.file.*
import java.nio.file.attribute.*
import java.time.Instant
import org.apache.commons.compress.archivers.tar.*
import org.apache.commons.compress.archivers.zip.*

class ExtractionTreeTest {
    private lateinit var root:Path;private lateinit var cache:Path
    private val workspace=DiskWorkspace()
    @Before fun setup(){root=Files.createTempDirectory("extraction-tree");cache=Files.createDirectory(root.resolve("cache"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))}
    @After fun cleanup(){
        // Fail loudly on product ownership leaks before test fixture teardown.
        assertEquals("Live private tree descriptors",0,PrivateTreeDescriptors.count())
        Files.walk(root).use{it.filter{p->Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS)}.forEach{p->Files.setPosixFilePermissions(p,PosixFilePermissions.fromString("rwx------"))}}
        Files.walk(root).use{it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)}
    }
    private fun service(w:FileWorkspace=workspace,limits:ArchiveLimits=ArchiveLimits(),factory:PrivateTreeFactory=NioPrivateTrees)=ArchiveService(w,cache,limits,factory)
    private suspend fun source(name:String,bytes:ByteArray)=workspace.source(Files.write(root.resolve(name),bytes))
    private suspend fun container(format:ArchiveFormat):SourceObject {
        val one=source("one","one café 雪".toByteArray());val two=source("two",byteArrayOf(1,2,3))
        ArchiveCreator(workspace,cache).create(listOf(CreationSource("dir/.hidden café 雪",one),CreationSource("dir/sub/%2F.bin",two)),format,"archive.bin",ArchiveConsent.EXPLICIT_STAGING).use{output->
            return workspace.source(Files.copy(Paths.get((output.source().location as Location.Local).navigationPath.value),root.resolve(format.name),StandardCopyOption.REPLACE_EXISTING))
        }
    }
    private suspend fun path(output:PreparedArchiveOutput)=Paths.get((output.source().location as Location.Local).navigationPath.value)
    @Test fun realMultiFormatExtractionTreeBytesAndOneBoundRecursiveCopyPreparation()=runBlocking<Unit> {
        val destination=Files.createDirectory(root.resolve("chosen"));val parent=workspace.source(destination)
        val binding=DirectoryBinding(DirectoryIdentity(parent.location,parent.expected.objectToken!!))
        for(format in listOf(ArchiveFormat.ZIP,ArchiveFormat.TAR,ArchiveFormat.TAR_GZ,ArchiveFormat.TAR_XZ)) {
            val input=container(format)
            service().open(input.location,input.expected,format,ArchiveConsent.EXPLICIT_STAGING).use{session->
                session.extractAll("new-output",consent=ArchiveConsent.EXPLICIT_STAGING).use{tree->
                    val actual=path(tree);assertEquals("new-output",actual.fileName.toString())
                    assertEquals("one café 雪",Files.readString(actual.resolve("dir/.hidden café 雪")))
                    assertArrayEquals(byteArrayOf(1,2,3),Files.readAllBytes(actual.resolve("dir/sub/%2F.bin")))
                    assertEquals(2,tree.report.entries.count{!it.directory});assertTrue(tree.report.entries.filter{!it.directory}.all{it.sha256?.length==64})
                    assertTrue(tree.report.entries.filter{it.directory}.all{it.syntheticDirectory})
                    val copy=tree.prepareCopy(parent.location,binding)
                    assertEquals(1,copy.sources.size);assertEquals(tree.source(),copy.sources.single());assertEquals(binding,copy.expectedDestinationDirectory)
                    assertEquals(CopyVerification.SHA256_READ_BACK,copy.options.copyVerification)
                    assertTrue(copy.options.preservePosixMode);assertTrue(copy.options.preserveModificationTime)
                    assertTrue(Files.list(destination).use{it.count()}==0L) // preparation did not publish
                }
            }
            assertEquals(0,Files.list(cache).use{it.count()})
        }
    }
    @Test fun realHiddenAesAndEncodedSevenZExtraction()=runBlocking<Unit> {
        for(name in listOf("hidden-aes","encoded")) {
            val input=source("$name.7z",javaClass.getResourceAsStream("/sevenz/$name.7z")!!.use{it.readBytes()})
            service().open(input.location,input.expected,ArchiveFormat.SEVEN_Z,ArchiveConsent.EXPLICIT_STAGING,if(name=="hidden-aes")"FixtureOnly".toCharArray()else null).use{session->
                session.extractAll("decoded",consent=ArchiveConsent.EXPLICIT_STAGING).use{tree->
                    val actual=path(tree);val files=Files.walk(actual).use{it.filter{p->Files.isRegularFile(p)}.toList()}
                    assertEquals(if(name=="encoded")20 else 1,files.size)
                    for(file in files)assertEquals("archive fixture: café 雪\n",Files.readString(file))
                }
            }
        }
    }
    @Test fun exactSelectionIssuerAndImplicitDirectorySubset()=runBlocking<Unit> {
        val input=container(ArchiveFormat.ZIP)
        service().open(input.location,input.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING).use{session->
            val locations=mutableListOf(Location.Archive(input.location,"dir/sub/"))
            val selected=session.selectForExtraction(locations);locations[0]=Location.Archive(input.location,"dir/")
            session.extract(selected,"subset",consent=ArchiveConsent.EXPLICIT_STAGING).use{tree->
                val actual=path(tree);assertFalse(Files.exists(actual.resolve("dir/.hidden café 雪")));assertTrue(Files.exists(actual.resolve("dir/sub/%2F.bin")))
            }
            try{session.selectForExtraction(listOf(Location.Archive(input.location,"dir/sub")));fail("Alias selection accepted")}catch(e:ArchiveException){assertEquals(ArchiveCode.INVALID,e.code)}
            service().open(input.location,input.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING).use{other->
                try{other.extract(selected,"wrong",consent=ArchiveConsent.EXPLICIT_STAGING);fail("Foreign snapshot selection accepted")}catch(e:ArchiveException){assertEquals(ArchiveCode.INVALID,e.code)}
            }
        }
    }
    private suspend fun tarMetadata():SourceObject {
        val path=root.resolve("metadata.tar")
        TarArchiveOutputStream(Files.newOutputStream(path)).use{tar->
            val directory=TarArchiveEntry("folder/").apply{mode=365;setLastModifiedTime(FileTime.from(Instant.parse("2020-02-03T04:05:06Z")))}
            tar.putArchiveEntry(directory);tar.closeArchiveEntry()
            val file=TarArchiveEntry("folder/file").apply{size=3;mode=416;setLastModifiedTime(FileTime.from(Instant.parse("2021-02-03T04:05:06Z")))}
            tar.putArchiveEntry(file);tar.write(byteArrayOf(1,2,3));tar.closeArchiveEntry()
        }
        return workspace.source(path)
    }
    @Test fun supportedModeAndTimePreservedReadOnlyDirectoriesRemainCleanable()=runBlocking<Unit> {
        val input=tarMetadata()
        service().open(input.location,input.expected,ArchiveFormat.TAR,ArchiveConsent.EXPLICIT_STAGING).use{session->
            session.extractAll("metadata",ExtractionOptions(metadata=ExtractionMetadataPolicy.REQUIRE_EXACT),ArchiveConsent.EXPLICIT_STAGING).use{tree->
                val actual=path(tree)
                assertEquals("r-xr-xr-x",PosixFilePermissions.toString(Files.getPosixFilePermissions(actual.resolve("folder"))));assertEquals("rw-r-----",PosixFilePermissions.toString(Files.getPosixFilePermissions(actual.resolve("folder/file"))))
                assertEquals(Instant.parse("2020-02-03T04:05:06Z"),Files.getLastModifiedTime(actual.resolve("folder")).toInstant())
                assertEquals(Instant.parse("2021-02-03T04:05:06Z"),Files.getLastModifiedTime(actual.resolve("folder/file")).toInstant())
                assertTrue(tree.report.metadataLosses.isEmpty());assertFalse(tree.report.ownershipRestored)
                assertEquals(PosixMode(416),tree.report.entries.single{!it.directory}.stagedMode)
                assertEquals(Instant.parse("2021-02-03T04:05:06Z"),tree.report.entries.single{!it.directory}.stagedModified)
            }
        }
        assertEquals(0,Files.list(cache).use{it.count()})
    }
    @Test fun unsupportedAncestorsAndMembersAreRejectedOrExactlyReportedWithoutFollowing()=runBlocking<Unit> {
        val file=root.resolve("reparse.7z")
        org.apache.commons.compress.archivers.sevenz.SevenZOutputFile(file.toFile()).use{out->
            out.setContentCompression(org.apache.commons.compress.archivers.sevenz.SevenZMethod.COPY)
            val dir=org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry().apply{name="link";isDirectory=true;hasWindowsAttributes=true;windowsAttributes=0x410}
            out.putArchiveEntry(dir);out.closeArchiveEntry()
            for(name in listOf("link/inside","safe")){val entry=org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry().apply{this.name=name};out.putArchiveEntry(entry);out.write(byteArrayOf(9));out.closeArchiveEntry()}
        }
        val input=workspace.source(file)
        service().open(input.location,input.expected,ArchiveFormat.SEVEN_Z,ArchiveConsent.EXPLICIT_STAGING).use{session->
            val baseline=Files.list(cache).use{it.toList().toSet()}
            try{session.extractAll("reject",consent=ArchiveConsent.EXPLICIT_STAGING).close();fail("Unsupported default silently skipped")}catch(e:ArchiveException){assertEquals(ArchiveCode.UNSUPPORTED,e.code)}
            assertEquals(baseline,Files.list(cache).use{it.toList().toSet()})
            session.extractAll("reported",ExtractionOptions(unsupported=UnsupportedExtractionPolicy.REPORT_AND_SKIP),ArchiveConsent.EXPLICIT_STAGING).use{tree->
                val actual=path(tree);assertFalse(Files.exists(actual.resolve("link")));assertArrayEquals(byteArrayOf(9),Files.readAllBytes(actual.resolve("safe")))
                assertEquals(2,tree.report.skipped.size)
                assertEquals(ExtractionSkipReason.UNSUPPORTED_MEMBER,tree.report.skipped.single{it.location.memberPath=="link"}.reason)
                val child=tree.report.skipped.single{it.location.memberPath=="link/inside"}
                assertEquals(ExtractionSkipReason.UNSUPPORTED_ANCESTOR,child.reason);assertEquals(Location.Archive(input.location,"link"),child.unsupportedAncestor)
            }
        }
    }
    @Test fun zipDosAmbiguityAndUnreadableSpecialModeLossesAreVisibleAndStrictRefuses()=runBlocking<Unit> {
        val dos=root.resolve("dos-only.zip")
        java.util.zip.ZipOutputStream(Files.newOutputStream(dos)).use{out->val entry=java.util.zip.ZipEntry("file").apply{time=Instant.parse("2020-02-03T04:05:06Z").toEpochMilli()};out.putNextEntry(entry);out.write(byteArrayOf(1));out.closeEntry()}
        val input=workspace.source(dos)
        service().open(input.location,input.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING).use{session->
            session.extractAll("losses",consent=ArchiveConsent.EXPLICIT_STAGING).use{tree->assertTrue(tree.report.metadataLosses.any{it.reason==ExtractionLossReason.SYNTHETIC_TIME});assertTrue(tree.report.metadataLosses.any{it.reason==ExtractionLossReason.NOT_REPORTED})}
            try{session.extractAll("strict",ExtractionOptions(metadata=ExtractionMetadataPolicy.REQUIRE_EXACT,preservePosixMode=false),ArchiveConsent.EXPLICIT_STAGING);fail("Synthetic timestamp passed as exact UTC")}catch(e:ArchiveException){assertEquals(ArchiveCode.UNSUPPORTED,e.code)}
        }
        val tar=root.resolve("special-mode.tar")
        TarArchiveOutputStream(Files.newOutputStream(tar)).use{out->val entry=TarArchiveEntry("file").apply{size=1;mode=0x800;userId=12345;groupId=54321};out.putArchiveEntry(entry);out.write(byteArrayOf(1));out.closeArchiveEntry()}
        val src=workspace.source(tar)
        service().open(src.location,src.expected,ArchiveFormat.TAR,ArchiveConsent.EXPLICIT_STAGING).use{session->
            session.extractAll("safe-mode",consent=ArchiveConsent.EXPLICIT_STAGING).use{tree->
                val file=path(tree).resolve("file");assertEquals("rw-------",PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
                assertEquals(0,(Files.getAttribute(file,"unix:mode") as Int) and 0xe00)
                assertEquals(Files.getAttribute(root,"unix:uid"),Files.getAttribute(file,"unix:uid"))
                assertTrue(tree.report.metadataLosses.any{it.reason==ExtractionLossReason.SPECIAL_MODE_BITS});assertTrue(tree.report.metadataLosses.any{it.reason==ExtractionLossReason.SOURCE_ACCESS_REQUIRED})
            }
        }
    }
    @Test fun sourceChangeAndReadbackMismatchNeverMintFreshPrivateAuthority()=runBlocking<Unit> {
        val input=container(ArchiveFormat.ZIP)
        service().open(input.location,input.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING).use{session->
            session.extractAll("changed",consent=ArchiveConsent.EXPLICIT_STAGING).use{tree->
                val actual=path(tree);Files.write(actual.resolve("dir/.hidden café 雪"),byteArrayOf(7))
                try{tree.source();fail("Changed private bytes silently recaptured")}catch(e:ArchiveException){assertEquals(ArchiveCode.SOURCE_FAILED,e.code)}
            }
        }
        val bad=object:FileWorkspace by workspace {
            override suspend fun openRead(location:Location,expected:ObjectEvidence?,offsetBytes:Long):Outcome<ContentReader>{
                val actual=(workspace.openRead(location,expected,offsetBytes) as Outcome.Success).value
                if(location !is Location.Local||!location.navigationPath.value.contains("/bad-readback/"))return Outcome.Success(actual)
                return Outcome.Success(object:ContentReader{override suspend fun read(buffer:ByteArray,offset:Int,length:Int):Int{val n=actual.read(buffer,offset,length);if(n>0)buffer[offset]=(buffer[offset].toInt() xor 1).toByte();return n};override fun close()=actual.close()})
            }
        }
        service(bad).open(input.location,input.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING).use{session->
            try{session.extractAll("bad-readback",consent=ArchiveConsent.EXPLICIT_STAGING);fail("Bad readback returned completed tree")}catch(e:ArchiveException){assertEquals(ArchiveCode.SOURCE_FAILED,e.code)}
            assertEquals(1,Files.list(cache).use{it.count()});assertTrue(service().retainedCleanupFailures().isEmpty())
        }
    }
    @Test fun boundedCacheAndUnsafeOutputNameFailWithoutOwnedTreeLeaks()=runBlocking<Unit> {
        val input=container(ArchiveFormat.ZIP);val bytes=Files.size(Paths.get((input.location as Location.Local).navigationPath.value))
        val limited=service(limits=ArchiveLimits(cacheBytes=bytes+2))
        limited.open(input.location,input.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING).use{session->
            repeat(2){try{session.extractAll("bounded",consent=ArchiveConsent.EXPLICIT_STAGING);fail("Cache budget bypassed by retry")}catch(e:ArchiveException){assertEquals(ArchiveCode.LIMIT,e.code)}}
            try{session.extractAll("../escape",consent=ArchiveConsent.EXPLICIT_STAGING);fail("Unsafe root accepted")}catch(e:ArchiveException){assertEquals(ArchiveCode.UNSAFE,e.code)}
            assertEquals(1,Files.list(cache).use{it.count()});assertTrue(limited.retainedCleanupFailures().isEmpty())
        }
    }
    @Test fun selectionFreezesBeforeFirstDispatchWhileRealSessionMutexIsHeld()=runBlocking<Unit> {
        val input=container(ArchiveFormat.ZIP)
        service().open(input.location,input.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING).use{session->
            val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
            val holder=launch(start=CoroutineStart.UNDISPATCHED){session.list{entered.complete(Unit);release.await()}}
            entered.await();val locations=mutableListOf(Location.Archive(input.location,"dir/sub/"));val dispatcher=DeliveryDispatcher()
            val pending=async(dispatcher){session.selectForExtraction(locations)}
            dispatcher.next().run();locations.clear();locations.add(Location.Archive(input.location,"dir/"))
            release.complete(Unit);holder.join();dispatcher.finish(pending)
            val selection=pending.await();assertEquals(listOf(Location.Archive(input.location,"dir/sub/")),selection.locations)
            session.extract(selection,"frozen",consent=ArchiveConsent.EXPLICIT_STAGING).use{tree->assertFalse(Files.exists(path(tree).resolve("dir/.hidden café 雪")))}
        }
    }
    @Test fun cancelledCompletedTreeDeliveryClosesActualOwnerAndNextExtractionSucceeds()=runBlocking<Unit> {
        val input=container(ArchiveFormat.ZIP)
        service().open(input.location,input.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING).use{session->
            val selection=session.selectForExtraction(listOf(Location.Archive(input.location,"")));val baseline=Files.list(cache).use{it.toList().toSet()}
            val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
            val holder=launch(start=CoroutineStart.UNDISPATCHED){session.list{entered.complete(Unit);release.await()}}
            entered.await();val dispatcher=DeliveryDispatcher();var delivered=false
            val job=launch(dispatcher){session.extract(selection,"discarded",consent=ArchiveConsent.EXPLICIT_STAGING).use{delivered=true}}
            dispatcher.next().run();release.complete(Unit);holder.join();val delivery=dispatcher.next()
            assertEquals(baseline.size+1,Files.list(cache).use{it.count()}.toInt());job.cancel();delivery.run();dispatcher.finish(job)
            assertFalse(delivered);assertEquals(baseline,Files.list(cache).use{it.toList().toSet()});assertTrue(service().retainedCleanupFailures().isEmpty())
            session.extract(selection,"retry",consent=ArchiveConsent.EXPLICIT_STAGING).close()
        }
    }
    @Test fun cancelledDeliveryWithUnexpectedLinkRetainsDiscoverableRetryRecordAndNeverTraverses()=runBlocking<Unit> {
        val input=container(ArchiveFormat.ZIP);val outside=Files.createDirectory(root.resolve("outside"));val keep=Files.write(outside.resolve("keep"),byteArrayOf(8))
        val svc=service()
        svc.open(input.location,input.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING).use{session->
            val selection=session.selectForExtraction(listOf(Location.Archive(input.location,"")));val baseline=Files.list(cache).use{it.toList().toSet()}
            val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
            val holder=launch(start=CoroutineStart.UNDISPATCHED){session.list{entered.complete(Unit);release.await()}};entered.await()
            val dispatcher=DeliveryDispatcher();var cancelled:CancellationException?=null
            val job=launch(dispatcher){try{session.extract(selection,"discarded",consent=ArchiveConsent.EXPLICIT_STAGING).close()}catch(e:CancellationException){cancelled=e;throw e}}
            dispatcher.next().run();release.complete(Unit);holder.join();val delivery=dispatcher.next()
            val output=Files.list(cache).use{it.filter{p->p !in baseline}.toList()}.single();val link=Files.createSymbolicLink(output.resolve("discarded/unexpected"),outside)
            val reason=CancellationException("Original controlled cancellation");job.cancel(reason);delivery.run();dispatcher.finish(job)
            assertNotNull(cancelled);assertTrue(generateSequence(cancelled as Throwable?){it.cause}.any{it===reason});assertArrayEquals(byteArrayOf(8),Files.readAllBytes(keep))
            val record=svc.retainedCleanupFailures().single();assertEquals(output.toString(),record.privateLocation.navigationPath.value)
            try{svc.retryCleanup(record.id);fail("Unexpected tree was deleted")}catch(e:ArchiveException){assertEquals(ArchiveCode.ATTENTION,e.code)}
            assertTrue(Files.isSymbolicLink(link));Files.delete(link) // explicit test-operator reconciliation
            svc.retryCleanup(record.id);assertTrue(svc.retainedCleanupFailures().isEmpty());assertEquals(baseline,Files.list(cache).use{it.toList().toSet()})
        }
    }

    @Test fun extraDirectoryAndReplacedRecordedLeafRefuseUntilExplicitPrivateReconciliation()=runBlocking<Unit> {
        val input=container(ArchiveFormat.ZIP);val svc=service()
        svc.open(input.location,input.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING).use{session->
            for(kind in listOf("extra","replace")) {
                val tree=session.extractAll("protected",consent=ArchiveConsent.EXPLICIT_STAGING);val actual=path(tree)
                val leaf=actual.resolve("dir/.hidden café 雪");val backup=root.resolve("recorded-backup")
                if(kind=="extra"){Files.createDirectory(actual.resolve("unowned"));Files.write(actual.resolve("unowned/keep"),byteArrayOf(6))}
                else{Files.move(leaf,backup);Files.write(leaf,byteArrayOf(7))}
                try{tree.close();fail("Unowned/replaced node silently removed")}catch(e:ArchiveException){assertEquals(ArchiveCode.ATTENTION,e.code)}
                val retained=svc.retainedCleanupFailures().single();assertEquals(tree.cleanupId,retained.id)
                if(kind=="extra") {
                    assertArrayEquals(byteArrayOf(6),Files.readAllBytes(actual.resolve("unowned/keep")))
                    assertEquals("one café 雪",Files.readString(leaf))
                    Files.delete(actual.resolve("unowned/keep"));Files.delete(actual.resolve("unowned"))
                }else{
                    assertArrayEquals(byteArrayOf(7),Files.readAllBytes(leaf));assertEquals("one café 雪",Files.readString(backup))
                    Files.delete(leaf);Files.move(backup,leaf)
                }
                svc.retryCleanup(retained.id);assertTrue(svc.retainedCleanupFailures().isEmpty())
            }
        }
    }
    @Test fun realDescriptorAndRegistryCapacityStayBounded() {
        val live=LinkedHashSet<PrivateTreeHandle>()
        val resources=object:PrivateTreeResources{override fun acquired(handle:PrivateTreeHandle){live.add(handle)};override fun released(handle:PrivateTreeHandle){live.remove(handle)}}
        val directories=ArrayList<PrivateTreeDirectory>()
        try {
            repeat(256){directories.add(NioPrivateTrees.open(cache,resources))}
            try{NioPrivateTrees.open(cache,resources);fail("Descriptor cap bypassed")}catch(e:ArchiveException){assertEquals(ArchiveCode.LIMIT,e.code)}
            assertEquals(256,PrivateTreeDescriptors.count())
        }finally{directories.forEach{it.close()}}
        assertEquals(0,PrivateTreeDescriptors.count());assertTrue(live.isEmpty())
        val second=Files.createDirectory(root.resolve("second-cache"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        val owners=ArrayList<PrivateTreeOwner>()
        try {
            repeat(32){owners.add(PrivateTreeOwner.create(if(it%2==0)cache else second,ArchiveLimits(),NioPrivateTrees))}
            try{PrivateTreeOwner.create(cache,ArchiveLimits(),NioPrivateTrees);fail("Failed-cleanup/live owner registry cap bypassed")}catch(e:ArchiveException){assertEquals(ArchiveCode.LIMIT,e.code)}
            assertEquals(32,Files.list(cache).use{it.count()}+Files.list(second).use{it.count()})
        }finally{owners.forEach{it.close()}}
        assertEquals(0,Files.list(cache).use{it.count()});assertEquals(0,Files.list(second).use{it.count()})
    }
    @Test fun sameAggregateExpandedBudgetPreventsFreshWorkAcrossExtractionRetries()=runBlocking<Unit> {
        val input=container(ArchiveFormat.ZIP)
        val svc=service(limits=ArchiveLimits(memberBytes=40,expandedBytes=40))
        svc.open(input.location,input.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING).use{session->
            session.extractAll("first",consent=ArchiveConsent.EXPLICIT_STAGING).close()
            session.extractAll("second",consent=ArchiveConsent.EXPLICIT_STAGING).close()
            try{session.extractAll("third",consent=ArchiveConsent.EXPLICIT_STAGING);fail("Retry reset session expanded budget")}catch(e:ArchiveException){assertEquals(ArchiveCode.LIMIT,e.code)}
            assertEquals(1,Files.list(cache).use{it.count()});assertTrue(svc.retainedCleanupFailures().isEmpty())
        }
    }

    @Test fun encryptedZipTreeUsesOwnedSessionPasswordAndActualBytes()=runBlocking<Unit> {
        val original=source("secret-input","encrypted archive bytes".toByteArray())
        val password="FixtureOnly".toCharArray()
        ArchiveCreator(workspace,cache).create(listOf(CreationSource("dir/.雪",original)),ArchiveFormat.ZIP,"encrypted.zip",ArchiveConsent.EXPLICIT_STAGING,password).use{output->
            val input=output.source()
            service().open(input.location,input.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING,password).use{session->
                password.fill('x')
                session.extractAll("decrypted",consent=ArchiveConsent.EXPLICIT_STAGING).use{tree->assertEquals("encrypted archive bytes",Files.readString(path(tree).resolve("dir/.雪")))}
            }
        }
        assertEquals(0,Files.list(cache).use{it.count()})
    }

    @Test fun actualPartialWriteFailureCleansTreeAndRetryCannotResetExpandedBudget()=runBlocking<Unit> {
        val input=container(ArchiveFormat.ZIP);var failWrite=true
        val factory=HookedPrivateTrees(afterWrite={if(failWrite){failWrite=false;throw java.io.IOException("Owned test write fault")}})
        val svc=service(factory=factory,limits=ArchiveLimits(memberBytes=40,expandedBytes=40))
        svc.open(input.location,input.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING).use{session->
            try{session.extractAll("partial",consent=ArchiveConsent.EXPLICIT_STAGING);fail("Partial write delivered an owner")}catch(e:ArchiveException){assertEquals(ArchiveCode.PRIVATE_IO,e.code)}
            assertTrue(svc.retainedCleanupFailures().isEmpty());assertEquals(1,Files.list(cache).use{it.count()});assertEquals(0,PrivateTreeDescriptors.count())
            session.extractAll("retry",consent=ArchiveConsent.EXPLICIT_STAGING).close()
            try{session.extractAll("exhausted",consent=ArchiveConsent.EXPLICIT_STAGING);fail("Failed decode attempt refunded expanded bytes")}catch(e:ArchiveException){assertEquals(ArchiveCode.LIMIT,e.code)}
        }
    }

    @Test fun completedImplicitDirectoriesAreActuallySyncedAfterTheirChildren()=runBlocking<Unit> {
        val input=container(ArchiveFormat.ZIP);val synced=ArrayList<Pair<String,Set<String>>>()
        val factory=HookedPrivateTrees(afterSync={dir->synced.add(dir.path.fileName.toString() to dir.names(100))})
        service(factory=factory).open(input.location,input.expected,ArchiveFormat.ZIP,ArchiveConsent.EXPLICIT_STAGING).use{session->
            session.extractAll("synced",consent=ArchiveConsent.EXPLICIT_STAGING).use{tree->
                assertTrue(synced.any{it.first=="sub"&&it.second==setOf("%2F.bin")})
                assertTrue(synced.any{it.first=="dir"&&it.second==setOf("sub",".hidden café 雪")})
                assertTrue(synced.any{it.first=="synced"&&it.second==setOf("dir")})
                assertEquals(2,tree.report.entries.count{it.syntheticDirectory})
            }
        }
    }

    @Test fun ambiguousDeletionAndUnanchoredAcquisitionRetainActualAttentionRecordsInKillableProcesses() {
        for(mode in listOf("unlink","acquire")) {
            val childRoot=Files.createDirectory(root.resolve(mode))
            val process=ProcessBuilder(requireNotNull(System.getProperty("java.home"))+"/bin/java","-Xmx128m","-cp",requireNotNull(System.getProperty("archive.test.classpath")),ExtractionAttentionProbe::class.java.name,mode,childRoot.toString()).redirectErrorStream(true).start()
            if(!process.waitFor(8,java.util.concurrent.TimeUnit.SECONDS)){process.destroyForcibly();assertTrue(process.waitFor(3,java.util.concurrent.TimeUnit.SECONDS));fail("Private cleanup probe exceeded killable deadline")}
            val result=process.inputStream.readBytes().decodeToString().trim();assertEquals(result,0,process.exitValue());assertEquals("$mode retained",result)
        }
    }

    @Test fun failedFinalCleanupSyncIsActuallyRetriedBeforeOwnerRetires()=runBlocking<Unit> {
        lateinit var owner:PrivateTreeOwner;var syncs=0
        val factory=HookedPrivateTrees(afterSync={dir->
            if(dir.path==cache&&!Files.exists(owner.container)){syncs++;if(syncs==1)throw java.io.IOException("After real final parent sync")}
        })
        owner=PrivateTreeOwner.create(cache,ArchiveLimits(),factory);owner.mkdir(listOf("output"))
        try{owner.close();fail("Unacknowledged sync retired owner")}catch(e:ArchiveException){assertEquals(ArchiveCode.ATTENTION,e.code)}
        assertEquals(1,syncs);assertFalse(Files.exists(owner.container));assertEquals(owner.id,service().retainedCleanupFailures().single().id)
        assertTrue(PrivateTreeDescriptors.count()>0)
        service().retryCleanup(owner.id)
        assertEquals(2,syncs);assertTrue(service().retainedCleanupFailures().isEmpty());assertEquals(0,PrivateTreeDescriptors.count())
    }

}

/** Hooks wrap real host filesystem operations, never replace bytes or fake observations. */
internal class HookedPrivateTrees(
    private val afterWrite:()->Unit={},private val afterSync:(PrivateTreeDirectory)->Unit={},
    private val afterUnlink:()->Unit={},
):PrivateTreeFactory {
    override fun open(path:Path,resources:PrivateTreeResources)=wrap(NioPrivateTrees.open(path,resources))
    private fun wrap(actual:PrivateTreeDirectory):PrivateTreeDirectory=object:PrivateTreeDirectory by actual {
        override fun mkdir(rawName:String)=wrap(actual.mkdir(rawName))
        override fun openDirectory(rawName:String)=wrap(actual.openDirectory(rawName))
        override fun createFile(rawName:String):PrivateTreeFile {
            val file=actual.createFile(rawName)
            return object:PrivateTreeFile by file{override fun write(bytes:ByteArray,offset:Int,length:Int){file.write(bytes,offset,length);afterWrite()}}
        }
        override fun sync(){actual.sync();afterSync(actual)}
        override fun unlink(rawName:String,directory:Boolean){actual.unlink(rawName,directory);afterUnlink()}
    }
}

/** Intentionally retained uncertain owners cannot contaminate the host test JVM's registry.
 * The process exits synchronously; OS closes held FDs. Parent tears down its own fixture. */
object ExtractionAttentionProbe {
    @JvmStatic fun main(args:Array<String>)=runBlocking {
        val mode=args[0];val cache=Files.createDirectory(Paths.get(args[1]).resolve("cache"),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        val service=ArchiveService(DiskWorkspace(),cache)
        if(mode=="unlink") {
            var first=true
            val owner=PrivateTreeOwner.create(cache,ArchiveLimits(),HookedPrivateTrees(afterUnlink={if(first){first=false;throw java.io.IOException("After real unlink")}}))
            owner.mkdir(listOf("output"));owner.createFile(listOf("output","keep")).use{it.write(byteArrayOf(1),0,1);it.sync()}
            try{owner.close();error("Ambiguous unlink accepted")}catch(e:ArchiveException){check(e.code==ArchiveCode.ATTENTION)}
            val record=service.retainedCleanupFailures().single();check(record.id==owner.id);check(record.reason==ArchiveCleanupReason.AMBIGUOUS_EFFECT)
            repeat(2){try{service.retryCleanup(record.id);error("Ambiguous effect adopted on retry")}catch(e:ArchiveException){check(e.code==ArchiveCode.ATTENTION)}}
            check(Files.isDirectory(Paths.get(record.privateLocation.navigationPath.value)));check(service.retainedCleanupFailures().single().id==record.id)
        }else{
            try{PrivateTreeOwner.create(cache,ArchiveLimits(),PrivateTreeFactory{_,_->throw java.io.IOException("Before anchored open")});error("Acquire fault lost")}
            catch(_:java.io.IOException){}
            val record=service.retainedCleanupFailures().single();check(record.reason==ArchiveCleanupReason.UNOBSERVED_CREATION)
            check(Files.isDirectory(Paths.get(record.privateLocation.navigationPath.value)))
            try{service.retryCleanup(record.id);error("Unobserved path adopted on retry")}catch(e:ArchiveException){check(e.code==ArchiveCode.ATTENTION)}
            check(service.retainedCleanupFailures().single().id==record.id)
        }
        println("$mode retained")
    }
}
