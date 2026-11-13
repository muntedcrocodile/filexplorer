// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.runtime

import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.connections.CredentialKeys
import dev.muntedcrocodile.filexplorer.jobs.FileJobJournal
import dev.muntedcrocodile.filexplorer.storage.MutationGuarantee
import dev.muntedcrocodile.filexplorer.terminal.TerminalEngine
import dev.muntedcrocodile.filexplorer.ui.*
import dev.muntedcrocodile.filexplorer.workspace.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.IdentityHashMap
import java.util.concurrent.Executors
import javax.crypto.SecretKey

/** Controlled issuer/app lifetime tests, not native/Android execution. */
class ApplicationTerminalsTest {
    private fun <T> ok(value:Outcome<T>):T=(value as? Outcome.Success)?.value?:error("$value")
    private inline fun <reified T> unused():T=Proxy.newProxyInstance(T::class.java.classLoader,arrayOf(T::class.java)){_,method,_->error("Unexpected ${method.name}")} as T
    private data class Entry(val session:TerminalSession,val observation:CwdObservation)
    private inner class Issuer(val scope:CoroutineScope,val ui:CoroutineDispatcher):TerminalOwner by unused<TerminalOwner>() {
        inner class Lease:SessionLease
        inner class Attachment:InitialAttachmentToken
        inner class Intent:InputIntent
        inner class Ticket(val bytes:ByteArray):InputTicket
        val entries=IdentityHashMap<SessionLease,Entry>();val tokens=IdentityHashMap<InitialAttachmentToken,InitialAttachmentFacts>()
        val engines=mutableMapOf<SessionId,TerminalEngine>();val input=mutableListOf<Pair<SessionId,ByteArray>>()
        var opens=0
        override suspend fun openLease(binding:ShellBinding,size:TerminalSize):Outcome<SessionLease>{
            val id=SessionId("test-source-${++opens}");val lease=Lease();val owner=ShellOwner(id,1,1,OwnerRole.ACTIVE)
            val location=(binding as ShellBinding.Local).directory
            val observed=CwdObservation(NativePosition(owner,1,1),AddressEvidence.Known(location.navigationPath,location.navigationPath,binding))
            val intents=java.util.Collections.newSetFromMap(IdentityHashMap<InputIntent,Boolean>())
            val tickets=java.util.Collections.newSetFromMap(IdentityHashMap<InputTicket,Boolean>())
            val session=object:TerminalSession by unused<TerminalSession>(),RegisteredTerminalInput{
                override val id=id
                override fun beginInput(origin:InputOrigin):Outcome<InputIntent> = Intent().also{intents.add(it)}.let{Outcome.Success(it)}
                override fun abandonInput(intent:InputIntent):Outcome<Unit>{check(intents.remove(intent));return Outcome.Success(Unit)}
                override fun encodeInput(intent:InputIntent,encodedBytes:ByteArray):Outcome<InputTicket>{check(intents.remove(intent));return Ticket(encodedBytes.copyOf()).also{tickets.add(it)}.let{Outcome.Success(it)}}
                override suspend fun flushInput(ticket:InputTicket):InputWriteOutcome{check(tickets.remove(ticket));synchronized(input){input+=id to (ticket as Ticket).bytes};return InputWriteOutcome.Written}
                override suspend fun observeOutput(emit:suspend(ByteArray)->Unit):Outcome<Unit> = awaitCancellation()
                override suspend fun observeEvents(emit:suspend(ShellEvent)->Unit):Outcome<Unit>{emit(ShellEvent.StateChanged(ShellSessionState.Live(id,ShellBoundary.BUSY,owner)));awaitCancellation()}
                override suspend fun resize(size:TerminalSize):Outcome<Unit> = Outcome.Success(Unit)
            }
            entries[lease]=Entry(session,observed)
            withContext(ui){engines[id]=TerminalEngine(session,size,scope)}
            return Outcome.Success(lease)
        }
        override fun session(lease:SessionLease):Outcome<TerminalSession> = entries[lease]?.let{Outcome.Success(it.session)}?:Outcome.Failed(Failure(FailureCode.CHANGED,"Foreign lease"))
        override suspend fun initialAttachment(tab:TabId,lease:SessionLease,expected:Location)=resume(tab,lease,expected)
        suspend fun resume(tab:TabId,lease:SessionLease,expected:Location):Outcome<InitialAttachmentToken>{
            val e=entries[lease]?:return Outcome.Failed(Failure(FailureCode.CHANGED,"Foreign"))
            if((e.observation.address as AddressEvidence.Known).binding!=ShellBinding.Local(expected as Location.Local))return Outcome.Failed(Failure(FailureCode.CHANGED,"Mapping"))
            tokens.entries.removeAll{it.value.lease===lease};val token=Attachment();tokens[token]=InitialAttachmentFacts(tab,lease,e.observation,ShellSessionState.Live(e.session.id,ShellBoundary.BUSY,e.observation.at.owner));return Outcome.Success(token)
        }
        override fun resolveInitial(token:InitialAttachmentToken,tab:TabId,expected:Location):Outcome<InitialAttachmentFacts> = tokens[token]?.takeIf{it.tab==tab && (it.observation.address as AddressEvidence.Known).binding==ShellBinding.Local(expected as Location.Local)}?.let{Outcome.Success(it)}?:Outcome.Failed(Failure(FailureCode.CHANGED,"Foreign/stale"))
        override suspend fun observeOwner(lease:SessionLease,afterCursor:Long,emit:suspend(OwnerEvent)->Unit):Outcome<Unit> = awaitCancellation()
        fun latest(lease:SessionLease):Outcome<CwdObservation> = entries[lease]?.let{Outcome.Success(it.observation)}?:Outcome.Failed(Failure(FailureCode.CHANGED,"Foreign"))
        val driver=SameShellWorkspaceDriver(this,::latest,{Outcome.Success(1)},{_,_->Outcome.Failed(Failure(FailureCode.UNSUPPORTED,"No CD in this app model fixture"))},::resume)
        val facade=ApplicationTerminals(driver){engines[it]}
    }
    private inner class Fixture {
        val root=Files.createTempDirectory("app-terminal-model-");val user=Files.createDirectory(root.resolve("user"));val other=Files.createDirectory(root.resolve("other"))
        val disk=DiskBackend();val executor=Executors.newSingleThreadExecutor();val ui=executor.asCoroutineDispatcher();val scope=CoroutineScope(SupervisorJob()+ui)
        val issuer=Issuer(scope,ui)
        val keys=object:CredentialKeys{override fun create(id:String):SecretKey=error("No implicit keys");override fun existing(id:String):SecretKey=error("No implicit keys")}
        fun assembly(terminals:ApplicationTerminals?=issuer.facade)=RuntimeAssembly({root.resolve("private")},{listOf(disk)},{FileJobJournal(it.resolve("host"))},keys,terminals=terminals)
        val owner=ApplicationRuntimeOwner(assembly());val model=WorkspaceScreenModel(owner)
        fun location(path:java.nio.file.Path)=disk.location(path)
        suspend fun start(){model.start().join();until{model.state.value.workspace!=null}}
        suspend fun open(path:java.nio.file.Path):TabId{model.dispatch(ScreenAction.Open(location(path))).join();until{model.state.value.workspace?.tabs?.any{it.state.navigation.current==location(path)}==true};return model.state.value.workspace!!.tabs.last{it.state.navigation.current==location(path)}.state.id}
        suspend fun close(){model.stopObserving();owner.shutdown();scope.cancel();ui.close();executor.shutdownNow()}
    }
    private suspend fun until(test:()->Boolean)=withTimeout(10000){while(!test())delay(2)}
    private suspend fun fixture(action:suspend Fixture.()->Unit){val f=Fixture();try{withTimeout(15000){f.action()}}finally{f.close()}}

    @Test fun constructionAndHostAbsentDefaultDoNotOpenShellOrPrivateRuntime()=runBlocking{fixture{
        assertEquals(0,issuer.opens);assertFalse(Files.exists(root.resolve("private")))
        val absent=ApplicationRuntimeOwner(assembly(null));assertNull(absent.terminals)
        val runtime=ok(absent.open());runtime.withServices{assertNull(terminals);assertTrue(terminal is TerminalAvailability.Unavailable)}
        ok(absent.shutdown());assertEquals(0,issuer.opens)
    }}
    @Test fun explicitEnableUsesActualIssuerThenTabSwitchCannotShowOldInterpreter()=runBlocking{fixture{
        start();val first=open(user);assertEquals(0,issuer.opens);assertTrue(model.activeTerminalRoute() is Outcome.Failed)
        model.dispatch(ScreenAction.EnableTerminal(first,TerminalSize(80,24,0,0))).join()
        until{model.state.value.page==WorkspacePage.TERMINAL}
        val original=ok(model.activeTerminalRoute());assertEquals(1,issuer.opens)
        val actual=model.state.value.workspace!!
        val fake=actual.copy(tabs=actual.tabs.map{it.copy(state=it.state.copy(shell=ShellSessionState.Live(SessionId("lookalike"),ShellBoundary.SAFE,it.state.shell.let{live->(live as ShellSessionState.Live).owner})))})
        assertTrue(issuer.facade.route(fake,original.selection) is Outcome.Failed)
        withContext(ui){assertEquals(original.session,ok(model.terminalEngine(original.selection)).second.session.id)}
        val second=open(other);until{model.state.value.workspace!!.active==second && model.state.value.page==WorkspacePage.EXPLORE}
        assertTrue(model.activeTerminalRoute() is Outcome.Failed);assertEquals(1,issuer.opens)
        withContext(ui){assertTrue(model.terminalEngine(original.selection) is Outcome.Failed)}
        model.showHeldTerminal(first,SessionId("forged"));assertEquals(WorkspacePage.EXPLORE,model.state.value.page)
        model.showHeldTerminal(first,original.session);assertEquals(TerminalSelection.Held(first,original.session),model.state.value.terminalSelection)
        withContext(ui){val (_,engine)=ok(model.terminalEngine(model.state.value.terminalSelection!!));assertEquals(original.session,engine.session.id);assertTrue(engine.extraKey(ExtraKey.Text("/")))}
        until{synchronized(issuer.input){issuer.input.any{it.first==original.session&&it.second.contentEquals(byteArrayOf('/'.code.toByte()))}}}
        assertEquals(1,issuer.opens)
    }}
    @Test fun policyReopenRetainsSingletonSourceAndViewDetachmentDoesNotReleaseIt()=runBlocking{fixture{
        start();val tab=open(user);model.dispatch(ScreenAction.EnableTerminal(tab,TerminalSize(80,24,0,0))).join()
        val original=ok(model.activeTerminalRoute());val facade=owner.terminals
        model.attach();model.detach();assertEquals(1,issuer.opens)
        model.choosePolicy(MutationGuarantee.CHECKED).join();assertSame(facade,owner.terminals)
        until{model.state.value.workspace!=null && !model.state.value.starting}
        assertNotNull(model.state.value.workspace!!.tabs.single().heldTerminal);assertEquals(1,issuer.opens)
        model.dispatch(ScreenAction.EnableTerminal(tab,TerminalSize(80,24,0,0))).join()
        until{model.activeTerminalRoute() is Outcome.Success} // Action join precedes ordered screen projection delivery.
        assertEquals(original.session,ok(model.activeTerminalRoute()).session);assertEquals(1,issuer.opens)
        model.dispatch(ScreenAction.Close(tab)).join();model.showHeldTerminal(tab,original.session)
        withContext(ui){assertEquals(original.session,ok(model.terminalEngine(model.state.value.terminalSelection!!)).second.session.id)}
    }}
    @Test fun explicitHeldSourceInputSurvivesFileRuntimeOpeningFailure()=runBlocking{fixture{
        start();val tab=open(user);model.dispatch(ScreenAction.EnableTerminal(tab,TerminalSize(80,24,0,0))).join()
        val original=ok(model.activeTerminalRoute())
        val failedOwner=ApplicationRuntimeOwner(object:RuntimeAssembler{
            override val terminals=issuer.facade
            override suspend fun assemble(configuration:RuntimeConfiguration):ApplicationRuntime=throw RuntimeUnavailable()
        })
        val screen=WorkspaceScreenModel(failedOwner)
        try {
            screen.start().join();assertEquals(RuntimePhase.FAILED,failedOwner.state.value.phase)
            screen.showHeldTerminal(tab,original.session)
            val held=screen.state.value.terminalSelection!!
            withContext(ui){val (route,engine)=ok(screen.terminalEngine(held));assertTrue(route.held);assertTrue(engine.send(TerminalInput.CommitText("held-live")))}
            until{synchronized(issuer.input){issuer.input.any{it.first==original.session&&it.second.contentEquals("held-live".toByteArray())}}}
            assertEquals(1,issuer.opens)
        }finally{screen.stopObserving();failedOwner.shutdown()}
    }}

}
