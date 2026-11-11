// SPDX-License-Identifier: Apache-2.0
package dev.muntedcrocodile.filexplorer.ui

import android.test.ActivityInstrumentationTestCase2
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import dev.muntedcrocodile.filexplorer.MainActivity
import dev.muntedcrocodile.filexplorer.FileXplorerApplication
import dev.muntedcrocodile.filexplorer.R
import dev.muntedcrocodile.filexplorer.core.*
import dev.muntedcrocodile.filexplorer.terminal.*
import kotlinx.coroutines.*
import java.io.File

/** Compiled ONLY in this handoff. Real packaged path/PTY/UI execution remains gated. */
@Suppress("DEPRECATION")
class NativeTerminalActivityTest:ActivityInstrumentationTestCase2<MainActivity>(MainActivity::class.java) {
    private suspend fun waitFor(test:()->Boolean)=withTimeout(15000){while(!test())delay(5)}
    fun testActualRetainedSurfaceFourteenKeysFocusAndNoRebindOnSnapshotChurn()=runBlocking {
        var current=activity;val app=current.application as FileXplorerApplication;val model=app.screens
        val directory=File(current.filesDir,"terminal-ui-${System.nanoTime()}").apply{mkdir()}
        val location=Location.Local(AbsolutePath(directory.canonicalPath));var tab:TabId?=null
        var engine:TerminalEngine?=null
        try {
            waitFor{model.state.value.workspace!=null}
            model.dispatch(ScreenAction.Open(location)).join()
            waitFor{model.state.value.workspace!!.tabs.any{it.state.navigation.current==location}}
            tab=model.state.value.workspace!!.tabs.single{it.state.navigation.current==location}.state.id
            model.dispatch(ScreenAction.Show(tab,listOf(tab))).join()
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync{assertFalse(current.findViewById<Button>(R.id.bottom_terminal).isEnabled)}
            // The only shell launch is this explicit action through actual controller/issuer.
            model.dispatch(ScreenAction.EnableTerminal(tab,TerminalSize(80,24,0,0))).join()
            waitFor{model.state.value.page==WorkspacePage.TERMINAL}
            instrumentation.waitForIdleSync()
            lateinit var surface:FileXplorerTerminalView
            lateinit var connection:android.view.inputmethod.InputConnection
            instrumentation.runOnMainSync {
                surface=current.findViewById(R.id.terminal_surface)
                val keys=current.findViewById<ViewGroup>(R.id.terminal_extra_keys)
                val buttons=buttons(keys)
                assertEquals(listOf("ESC","/","-","HOME","↑","END","PGUP","TAB","CTRL","ALT","←","↓","→","PGDN"),buttons.map{it.text.toString()})
                assertTrue(buttons.all{!it.isFocusable})
                engine=(model.terminalEngine(model.state.value.terminalSelection!!) as Outcome.Success).value.second
                surface.requestFocus();buttons[8].performClick()
                assertTrue(surface.hasFocus());assertTrue(engine!!.modifiers.control);assertTrue(buttons[8].isSelected)
                buttons[8].performClick();assertFalse(engine!!.modifiers.control)
                connection=surface.onCreateInputConnection(EditorInfo())
                assertTrue(connection.setComposingText("λ🙂",1))
                model.notice("Harmless status update")
            }
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                assertSame(surface,current.findViewById(R.id.terminal_surface))
                // Existing connection/surface survives status churn; actual commit goes through
                // registered IME input, not a command form or model-stored string.
                assertEquals("λ🙂",connection.getTextBeforeCursor(4,0).toString())
                connection.setComposingText("",1);connection.finishComposingText()
                assertTrue(connection.commitText("print -r -- TERMINAL_UI_LIVE\r",1))
            }
            waitFor{
                var seen=false
                instrumentation.runOnMainSync{seen=engine!!.emulator.screen.screen.transcriptText.lineSequence().any{it=="TERMINAL_UI_LIVE"}}
                seen
            }
            val originalEngine=engine!!
            val monitor=instrumentation.addMonitor(MainActivity::class.java.name,null,false)
            instrumentation.runOnMainSync{current.recreate()}
            current=instrumentation.waitForMonitorWithTimeout(monitor,10000) as MainActivity
            instrumentation.removeMonitor(monitor);instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync{
                assertSame(model,(current.application as FileXplorerApplication).screens)
                assertSame(originalEngine,(model.terminalEngine(model.state.value.terminalSelection!!) as Outcome.Success).value.second)
                assertTrue(current.findViewById<View>(R.id.terminal_surface).isShown)
            }
            model.page(WorkspacePage.EXPLORE);instrumentation.waitForIdleSync();model.showHeldTerminal(tab,engine!!.session.id)
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {assertTrue(current.findViewById<View>(R.id.terminal_surface).isShown)}
        }finally {
            // Known bounded test only, normal user exit. No production generic disposer/kill.
            engine?.let { value->instrumentation.runOnMainSync{value.send(TerminalInput.CommitText("exit\r"))} }
            engine?.let {value->waitFor{
                var exited=false;instrumentation.runOnMainSync{exited=value.state is ShellSessionState.Exited};exited
            }}
            tab?.let{model.dispatch(ScreenAction.Close(it)).join()}
            directory.deleteRecursively()
        }
    }
    private fun buttons(view:View):List<Button> = when(view){
        is Button->listOf(view)
        is ViewGroup->(0 until view.childCount).flatMap{buttons(view.getChildAt(it))}
        else->emptyList()
    }
}
