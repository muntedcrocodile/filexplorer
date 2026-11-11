// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.workspace

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.storage.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.IdentityHashMap

/** Controlled issuer tests. Actual native production-owner/PTY integration is separate. */
class WorkspaceTerminalTest {
    private fun <T> ok(v: Outcome<T>): T = (v as? Outcome.Success)?.value ?: error("Refused $v")
    private suspend fun until(test: () -> Boolean) = withTimeout(5000) { while (!test()) delay(2) }
    private inline fun <reified T> unused(): T = Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, m, _ -> error("Unexpected ${m.name}") } as T
    private inner class Issuer(initial: Location.Local) : TerminalOwner by unused<TerminalOwner>() {
        inner class Lease : SessionLease
        inner class Attachment : InitialAttachmentToken
        inner class Observation : ObservationToken
        inner class Operation : DirectoryOperationToken
        inner class Receipt : DirectoryReceiptToken
        inner class Commit : NavigationCommitToken
        val lease = Lease(); val id = SessionId("actual-incarnation")
        val shellOwner = ShellOwner(id, 1, 1, OwnerRole.ACTIVE)
        var seq = 1L; var cursor = 0L; var nextId = 0L
        var current = observation(initial)
        var request: DirectoryRequestFacts? = null
        var token: Operation? = null
        var status: DirectoryStatus = DirectoryStatus.Sent
        var cancelled = false; var consumed = false; var retired = false; var opens = 0
        var claim: TabId? = null
        var openGate: CompletableDeferred<Unit>? = null
        var openStarted = false
        var observerFailure = false
        val events = MutableSharedFlow<OwnerEvent>(replay = 64)
        val observed = IdentityHashMap<ObservationToken,CwdObservation>()
        val attachments = IdentityHashMap<InitialAttachmentToken,InitialAttachmentFacts>()
        val finals = IdentityHashMap<DirectoryReceiptToken,DirectoryReceiptFacts>()
        val commits = IdentityHashMap<NavigationCommitToken,NavigationCommitFacts>()
        val session = object : TerminalSession by unused<TerminalSession>() { override val id = this@Issuer.id }
        fun observation(location: Location.Local, operationId: Long? = null) = CwdObservation(NativePosition(shellOwner, seq, seq),
            AddressEvidence.Known(location.navigationPath, location.navigationPath, ShellBinding.Local(location)), operationId)
        override suspend fun openLease(binding: ShellBinding, size: TerminalSize): Outcome<SessionLease> { opens++; openStarted=true;openGate?.await();return Outcome.Success(lease) }
        override fun session(lease: SessionLease): Outcome<TerminalSession> { assertSame(this.lease,lease); return Outcome.Success(session) }
        override suspend fun initialAttachment(tab: TabId, lease: SessionLease, expected: Location): Outcome<InitialAttachmentToken> {
            assertNull(claim);claim=tab;return resume(tab,lease,expected)
        }
        suspend fun resume(tab: TabId, lease: SessionLease, expected: Location): Outcome<InitialAttachmentToken> {
            assertSame(this.lease,lease); assertEquals(claim,tab)
            if (token != null && !retired || expected != (current.address as AddressEvidence.Known).binding.let { (it as ShellBinding.Local).directory })
                return Outcome.Failed(Failure(FailureCode.CONFLICT,"Held mapping/outcome"))
            attachments.clear();val t=Attachment();attachments[t]=InitialAttachmentFacts(tab,lease,current,ShellSessionState.Live(id,ShellBoundary.BUSY,shellOwner));return Outcome.Success(t)
        }
        override fun resolveInitial(token: InitialAttachmentToken, tab: TabId, expected: Location): Outcome<InitialAttachmentFacts> =
            attachments[token]?.takeIf { it.tab==tab && it.observation==current && (it.observation.address as AddressEvidence.Known).binding==ShellBinding.Local(expected as Location.Local) }?.let { Outcome.Success(it) }
                ?: Outcome.Failed(Failure(FailureCode.CHANGED,"Foreign/stale"))
        override fun resolve(token: ObservationToken): Outcome<CwdObservation> = observed[token]?.let { Outcome.Success(it) } ?: Outcome.Failed(Failure(FailureCode.CHANGED,"Foreign"))
        override fun retireObservation(token: ObservationToken): Outcome<Unit> { observed.remove(token);return Outcome.Success(Unit) }
        override suspend fun enqueue(lease: SessionLease, request: DirectoryRequestFacts): Outcome<DirectoryOperationToken> {
            this.request=request;val t=Operation();token=t;status=DirectoryStatus.Queued(request.observed)
            events.emit(OwnerEvent.Directory(++cursor,t,status));return Outcome.Success(t)
        }
        override fun resolve(operation: DirectoryOperationToken): Outcome<DirectoryStatus> { assertSame(token,operation);return Outcome.Success(status) }
        override fun resolve(receipt: DirectoryReceiptToken, request: DirectoryRequestFacts): Outcome<DirectoryReceiptFacts> = finals[receipt]?.takeIf { it.request==request }?.let { Outcome.Success(it) } ?: Outcome.Failed(Failure(FailureCode.CHANGED,"Foreign receipt"))
        override suspend fun cancel(operation: DirectoryOperationToken): Outcome<Unit> { assertSame(token,operation);cancelled=true;return Outcome.Success(Unit) }
        override suspend fun consume(receipt: DirectoryReceiptToken): Outcome<Unit> { assertTrue(finals.containsKey(receipt));consumed=true;events.emit(OwnerEvent.ConsumeReported(++cursor,request!!.nativeId));return Outcome.Success(Unit) }
        override suspend fun retire(operation: DirectoryOperationToken): Outcome<DirectoryStatus> { assertSame(token,operation);assertTrue(consumed || status is DirectoryStatus.Refused);retired=true;return Outcome.Success(status) }
        override suspend fun observeOwner(lease: SessionLease, afterCursor: Long, emit: suspend (OwnerEvent) -> Unit): Outcome<Unit> { if(observerFailure)return Outcome.Failed(Failure(FailureCode.CHANGED,"cursor gap"));events.collect { if (it.cursor>afterCursor) emit(it) } }
        suspend fun report(location: Location.Local, tagged: Long? = null, physical: AbsolutePath? = null) {
            seq++;current=observation(location,tagged).let { if(physical==null)it else it.copy(address=(it.address as AddressEvidence.Known).copy(physical=physical)) };val t=Observation();observed[t]=current;events.emit(OwnerEvent.Observed(++cursor,current,t))
        }
        suspend fun final(effect: DirectoryEffect, beforeDelivery: suspend () -> Unit = {}) {
            val r=request!!
            if (effect==DirectoryEffect.APPLIED) report(Location.Local(r.target),r.nativeId)
            val final=DirectoryReceiptFacts(r,current.at,r.observed,if(effect==DirectoryEffect.APPLIED) seq-1 else null,
                if(effect==DirectoryEffect.APPLIED)current.at else null,effect,if(effect==DirectoryEffect.APPLIED)0 else null,current.address,"test-$effect")
            val receipt=Receipt();finals[receipt]=final;beforeDelivery();status=DirectoryStatus.Final(final,receipt);events.emit(OwnerEvent.Directory(++cursor,token!!,status))
        }
        fun commit(tab: TabId, operation: DirectoryOperationToken): Outcome<NavigationCommitToken> {
            assertSame(token,operation);val f=(status as? DirectoryStatus.Final)?.facts ?: return Outcome.Failed(Failure(FailureCode.CHANGED,"Pending"))
            if(current.operationId!=request!!.nativeId || current.address!=f.addressAtEffect)return Outcome.Failed(Failure(FailureCode.CHANGED,"Historical"))
            val t=Commit();commits[t]=NavigationCommitFacts(tab,request!!.navigation,shellOwner,Location.Local(request!!.target),TerminalAvailability.Available((current.address as AddressEvidence.Known).binding),ShellSessionState.Live(id,ShellBoundary.BUSY,shellOwner),current,0)
            return Outcome.Success(t)
        }
        override fun resolve(token: NavigationCommitToken, tab: TabId, request: NavigationRequestId): Outcome<NavigationCommitFacts> = commits[token]?.takeIf { it.tab==tab && it.request==request && it.lastObserved==current }?.let { Outcome.Success(it) } ?: Outcome.Failed(Failure(FailureCode.CHANGED,"Foreign/stale commit"))
        override suspend fun refresh(lease: SessionLease): Outcome<CwdObservation> { report((current.address as AddressEvidence.Known).binding.let { (it as ShellBinding.Local).directory });return Outcome.Success(current) }
        fun driver() = SameShellWorkspaceDriver(this,{ Outcome.Success(current) },{ Outcome.Success(++nextId) },::commit,::resume)
        suspend fun lost() { events.emit(OwnerEvent.ControlLost(++cursor,id,"lost")) }
    }
    private inner class Fixture {
        val root=Files.createTempDirectory("workspace-issuer-");val source=Files.createDirectory(root.resolve("source"));val target=Files.createDirectory(root.resolve("target"))
        val disk=DiskFixture();val backend=BackendFileWorkspace(BackendRegistry(listOf(disk)))
        val files=object:FileWorkspace by backend {
            override suspend fun inspect(location:Location):Outcome<DirectoryEntry> = if(location is Location.Local)backend.inspect(location)
                else Outcome.Success(DirectoryEntry(location,"virtual-dir",EntryMetadata(type=Metadata.Reported(EntryType.DIRECTORY)),ObjectEvidence("opaque-dir","v1")))
            override suspend fun parent(location:Location):Outcome<ParentNavigation> = if(location is Location.Local)backend.parent(location)
                else Outcome.Success(ParentNavigation.Boundary(BoundaryKind.PROVIDER_GRANT,"Bounded fixture"))
            override suspend fun list(location:Location,emit:suspend(ListingEvent)->Unit):Outcome<Unit> = if(location is Location.Local)backend.list(location,emit)
                else {emit(ListingEvent.Entries(emptyList()));Outcome.Success(Unit)}
        }
        val issuer=Issuer(loc(source));val driver=issuer.driver();var controller: WorkspaceController?=null
        val store=FileWorkspaceStore(root.resolve("state"))
        fun loc(p:Path)=Location.Local(AbsolutePath(p.toString()))
        suspend fun open(custom: WorkspaceStore=store):WorkspaceController=ok(WorkspaceController.open(files,custom,terminal=driver)).also { controller=it }
        suspend fun tab(c:WorkspaceController):TabId=ok(c.openTab(loc(source))).also { ok(c.enableTerminal(it,TerminalSize(80,24,0,0))) }
        suspend fun close(){controller?.shutdown()}
    }
    private suspend fun fixture(block:suspend Fixture.()->Unit){val f=Fixture();try{withTimeout(10_000){f.block()}}finally{f.close()}}
    private fun WorkspaceController.tab(id:TabId)=state.value.tabs.single { it.state.id==id }

    @Test fun queuedCdDoesNotListOrCommitThenDeniedListingKeepsActualCwd()=runBlocking{fixture{
        val c=open();val id=tab(c);disk.denied+=loc(target)
        val scans=disk.closedListings;val task=ok(c.navigate(id,loc(target)));until{issuer.request!=null}
        assertEquals(loc(source),c.tab(id).state.navigation.current);assertEquals(scans,disk.closedListings)
        issuer.final(DirectoryEffect.APPLIED);val result=task.await()
        assertTrue(result.navigationCommitted);assertEquals(ListingStatus.DENIED,result.listing.status);assertEquals(loc(target),c.tab(id).state.navigation.current)
        until{issuer.retired};assertTrue(issuer.consumed)
    }}
    @Test fun cancellationSubmissionCannotPretendNoEffectAndAppliedWins()=runBlocking{fixture{
        val c=open();val id=tab(c);val task=ok(c.navigate(id,loc(target)));until{issuer.request!=null}
        ok(c.cancelScan(id));until{issuer.cancelled};assertNotNull(c.tab(id).state.navigation.pending)
        issuer.final(DirectoryEffect.APPLIED);val result=task.await();assertTrue(result.navigationCommitted)
        assertEquals(loc(target),c.tab(id).state.navigation.current);assertEquals(ListingStatus.CANCELLED,result.listing.status)
        until{issuer.retired}
    }}
    @Test fun cancelledBeforeEffectPreservesLocationAndHistory()=runBlocking{fixture{
        val c=open();val id=tab(c);val before=c.tab(id).state.navigation.history
        val task=ok(c.navigate(id,loc(target)));until{issuer.request!=null};ok(c.cancelScan(id));until{issuer.cancelled};issuer.final(DirectoryEffect.CANCELLED)
        assertFalse(task.await().navigationCommitted);assertEquals(loc(source),c.tab(id).state.navigation.current);assertEquals(before,c.tab(id).state.navigation.history);until{issuer.retired}
    }}
    @Test fun actualIssuerShellOriginRelistsAndUnchangedMappingPreservesPending()=runBlocking{fixture{
        Files.writeString(target.resolve("native-file"),"real")
        val c=open();val id=tab(c);val task=ok(c.navigate(id,loc(target)));until{issuer.request!=null}
        issuer.report(loc(source));delay(30);assertNotNull(c.tab(id).state.navigation.pending)
        issuer.final(DirectoryEffect.CANCELLED);task.await();until{issuer.retired}
        issuer.report(loc(target));until{c.tab(id).listing.status==ListingStatus.COMPLETE && c.tab(id).listing.location==loc(target)}
        assertEquals(loc(target),c.tab(id).state.navigation.current);assertEquals("native-file",c.tab(id).listing.entries.single().rawName)
    }}
    @Test fun lostControlKeepsUnknownPendingAndBothCloseAndReopenRetainSource()=runBlocking{fixture{
        var c=open();val id=tab(c);val task=ok(c.navigate(id,loc(target)));until{issuer.request!=null};issuer.lost();task.await()
        assertNotNull(c.tab(id).state.navigation.pending);assertEquals(issuer.id,c.tab(id).heldTerminal!!.session);assertFalse(issuer.consumed)
        c.shutdown();c=open(FileWorkspaceStore(root.resolve("state")));assertNotNull(c.tab(id).heldTerminal)
        assertTrue(c.enableTerminal(id,TerminalSize(80,24,0,0)) is Outcome.Failed);assertEquals(1,issuer.opens);assertFalse(issuer.consumed)
        ok(c.closeTab(id));assertTrue(c.state.value.retainedTerminals.any{it.session==issuer.id})
    }}
    @Test fun controllerPersistenceFailureDoesNotConsumeOnlyNativeRecoveryRecord()=runBlocking{fixture{
        var fail=false
        val wrapper=object:WorkspaceStore by store{override fun commit(record:WorkspaceRecord){if(fail)throw java.io.IOException("uncertain");store.commit(record)}}
        val c=open(wrapper);val id=tab(c);val task=ok(c.navigate(id,loc(target)));until{issuer.request!=null};fail=true;issuer.final(DirectoryEffect.APPLIED)
        task.await();until{c.state.value.unavailable!=null};assertFalse(issuer.consumed);assertTrue(driver.pending(id));assertNotNull(driver.heldSource(id))
    }}
    @Test fun policyReopenUsesSameClaimAndNeverPersistsLiveIdentity()=runBlocking{fixture{
        var c=open();val id=tab(c);c.shutdown();c=open(FileWorkspaceStore(root.resolve("state")))
        assertEquals(ShellSessionState.Absent,c.tab(id).state.shell);assertNotNull(c.tab(id).heldTerminal)
        ok(c.enableTerminal(id,TerminalSize(80,24,0,0)));assertEquals(1,issuer.opens);assertEquals(issuer.id,(c.tab(id).state.shell as ShellSessionState.Live).id)
        val bytes=Files.readAllBytes(root.resolve("state/workspace.bin"))
        for(charset in listOf(Charsets.UTF_8,Charsets.UTF_16BE,Charsets.UTF_16LE)) {
            val needle=issuer.id.value.toByteArray(charset)
            assertFalse((0..(bytes.size-needle.size)).any { offset->needle.indices.all { bytes[offset+it]==needle[it] } })
        }
    }}
    @Test fun unsupportedContextShowsOriginalHeldSourceAndNeverReplacesInputTarget()=runBlocking{fixture{
        val c=open();val id=tab(c)
        val document=Location.Document("content://fixture/tree/root/document/other","content://fixture/tree/root")
        val task=ok(c.navigate(id,document));assertTrue(task.await().navigationCommitted)
        val t=c.tab(id);assertEquals(document,t.state.navigation.current);assertTrue(t.state.terminal is TerminalAvailability.Unavailable)
        assertEquals(issuer.id,t.heldTerminal!!.session);assertEquals(ShellBinding.Local(loc(source)),t.heldTerminal.binding)
        assertTrue(t.state.shell is ShellSessionState.Live);assertEquals(issuer.id,ok(driver.sourceSession(id)).id)
        assertTrue(c.enableTerminal(id,TerminalSize(80,24,0,0)) is Outcome.Failed);assertEquals(1,issuer.opens)
        issuer.report(loc(target));until{c.tab(id).heldTerminal?.binding==ShellBinding.Local(loc(target))}
        assertEquals(document,c.tab(id).state.navigation.current)
    }}
    @Test fun documentsAndRemotesRemainExplorerOnlyWithoutInjectedDriver()=runBlocking{fixture{
        val c=ok(WorkspaceController.open(files,store));controller=c
        val document=Location.Document("content://fixture/document/root","content://fixture/tree/root")
        val id=ok(c.openTab(document));val remote=Location.Remote(RemoteEndpoint(EndpointId("fixture"),RemoteProtocol.SFTP,"invalid.example",22),AbsolutePath("/opaque"))
        assertTrue(ok(c.navigate(id,remote)).await().navigationCommitted)
        assertTrue(c.tab(id).state.terminal is TerminalAvailability.Unavailable);assertEquals(ShellSessionState.Absent,c.tab(id).state.shell)
        assertEquals(0,issuer.opens)
    }}
    @Test fun foreignResumeCapabilityCannotAuthorizeRestoredTab()=runBlocking{fixture{
        var foreign=false
        val injected=SameShellWorkspaceDriver(issuer,{Outcome.Success(issuer.current)},{Outcome.Success(++issuer.nextId)},issuer::commit,
            {tab,lease,location->if(foreign)Outcome.Success(object:InitialAttachmentToken{})else issuer.resume(tab,lease,location)})
        var c=ok(WorkspaceController.open(files,store,terminal=injected));controller=c
        val id=ok(c.openTab(loc(source)));ok(c.enableTerminal(id,TerminalSize(80,24,0,0)));c.shutdown();foreign=true
        c=ok(WorkspaceController.open(files,FileWorkspaceStore(root.resolve("state")),terminal=injected));controller=c
        assertTrue(c.enableTerminal(id,TerminalSize(80,24,0,0)) is Outcome.Failed)
        assertEquals(ShellSessionState.Absent,c.tab(id).state.shell);assertNotNull(c.tab(id).heldTerminal);assertEquals(1,issuer.opens)
    }}

    @Test fun closeDuringSuccessfulOpenRetainsExactSourceInsteadOfInvisibleOrphan()=runBlocking{fixture{
        val c=open();val id=ok(c.openTab(loc(source)));issuer.openGate=CompletableDeferred()
        val opening=async{c.enableTerminal(id,TerminalSize(80,24,0,0))};until{issuer.openStarted}
        ok(c.closeTab(id));issuer.openGate!!.complete(Unit)
        assertTrue(opening.await() is Outcome.Failed)
        until{c.state.value.retainedTerminals.any{it.session==issuer.id}}
        assertEquals(issuer.id,ok(driver.sourceSession(id)).id);assertEquals(1,issuer.opens)
    }}
    @Test fun localObserverFailureIsUnavailableWithoutInventedNativeCursor()=runBlocking{fixture{
        issuer.observerFailure=true;val c=open();val id=ok(c.openTab(loc(source)))
        c.enableTerminal(id,TerminalSize(80,24,0,0))
        until{c.tab(id).heldTerminal!=null && c.tab(id).state.terminal is TerminalAvailability.Unavailable}
        assertEquals(0L,issuer.cursor);assertEquals(1,issuer.opens)
    }}
    @Test fun newerCwdBeforeFinalDeliveryKeepsHistoricalReceiptFromReplacingIt()=runBlocking{fixture{
        val other=Files.createDirectory(root.resolve("other"));val c=open();val id=tab(c)
        val task=ok(c.navigate(id,loc(target)));until{issuer.request!=null}
        issuer.final(DirectoryEffect.APPLIED){issuer.report(loc(other))}
        task.await();until{c.tab(id).state.navigation.current==loc(other)};until{issuer.retired}
        assertEquals(loc(other),c.tab(id).listing.location)
        assertFalse(c.tab(id).state.navigation.history.contains(loc(target)))
        assertTrue(issuer.consumed)
    }}
    @Test fun partialListingAfterAppliedCdKeepsActualConfirmedLocation()=runBlocking{fixture{
        Files.writeString(target.resolve("one"),"1");Files.writeString(target.resolve("two"),"2");disk.partialAfter=1
        val c=open();val id=tab(c);val task=ok(c.navigate(id,loc(target)));until{issuer.request!=null};issuer.final(DirectoryEffect.APPLIED)
        val result=task.await();assertTrue(result.navigationCommitted);assertEquals(ListingStatus.PARTIAL,result.listing.status)
        assertEquals(loc(target),c.tab(id).state.navigation.current);until{issuer.retired}
    }}

    @Test fun definitePreAdmissionRefusalClearsPendingWithoutPretendingUnknownEffect()=runBlocking{fixture{
        val injected=SameShellWorkspaceDriver(issuer,{Outcome.Success(issuer.current)},
            {Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"No native ID capacity"))},issuer::commit,issuer::resume)
        val c=ok(WorkspaceController.open(files,store,terminal=injected));controller=c
        val id=ok(c.openTab(loc(source)));ok(c.enableTerminal(id,TerminalSize(80,24,0,0)))
        val result=ok(c.navigate(id,loc(target))).await()
        assertFalse(result.navigationCommitted);assertNull(c.tab(id).state.navigation.pending)
        assertEquals(loc(source),c.tab(id).state.navigation.current);assertNull(issuer.request);assertFalse(issuer.consumed)
    }}

    @Test fun localNoSendCancellationIsNotNativeReceiptAndNeedsNoConsumeAck()=runBlocking{fixture{
        val c=open();val id=tab(c);val task=ok(c.navigate(id,loc(target)));until{issuer.request!=null}
        ok(c.cancelScan(id));until{issuer.cancelled}
        issuer.status=DirectoryStatus.Refused("LOCAL_CANCELLED_BEFORE_SEND")
        issuer.events.emit(OwnerEvent.Directory(++issuer.cursor,issuer.token!!,issuer.status))
        val result=task.await();assertFalse(result.navigationCommitted);assertEquals(ListingStatus.CANCELLED,result.listing.status)
        until{issuer.retired};assertFalse(issuer.consumed);assertEquals(loc(source),c.tab(id).state.navigation.current)
    }}

    @Test fun sameLogicalDifferentPhysicalMappingRelistsEvenWithEmptySelectionAndNoPending()=runBlocking{fixture{
        val c=open();val id=tab(c);val scans=disk.closedListings;val history=c.tab(id).state.navigation.history
        issuer.report(loc(source),physical=loc(target).navigationPath)
        until{disk.closedListings>scans && c.tab(id).listing.status==ListingStatus.COMPLETE}
        assertEquals(loc(source),c.tab(id).state.navigation.current);assertEquals(history,c.tab(id).state.navigation.history)
        assertEquals(loc(target).navigationPath,(c.tab(id).state.navigation.lastObservedShell!!.address as AddressEvidence.Known).physical)
    }}

    @Test fun closedHeldSourceSnapshotContinuesOrderedCwdUpdatesWithoutReattachingTab()=runBlocking{fixture{
        val c=open();val id=tab(c);ok(c.closeTab(id));issuer.report(loc(target))
        until{c.state.value.retainedTerminals.any{it.session==issuer.id && it.binding==ShellBinding.Local(loc(target))}}
        assertTrue(c.state.value.tabs.isEmpty());assertEquals(issuer.id,ok(driver.sourceSession(id)).id);assertEquals(1,issuer.opens)
    }}

}
