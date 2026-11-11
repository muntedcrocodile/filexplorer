package dev.muntedcrocodile.filexplorer.ui

import android.content.Intent
import android.test.ActivityInstrumentationTestCase2
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.TextView
import dev.muntedcrocodile.filexplorer.FileXplorerApplication
import dev.muntedcrocodile.filexplorer.MainActivity
import dev.muntedcrocodile.filexplorer.R
import dev.muntedcrocodile.filexplorer.core.*
import kotlinx.coroutines.*
import java.io.File

/** Native Activity + real Application/SQLite/local fixture scenarios. COMPILED ONLY; no Android
 * UI, permission, focus, rendering, performance, accessibility or GrapheneOS acceptance claimed. */
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class NativeWorkspaceActivityTest : ActivityInstrumentationTestCase2<MainActivity>(MainActivity::class.java) {
    private fun loc(file: File) = Location.Local(AbsolutePath(file.absolutePath))
    private suspend fun waitFor(test: () -> Boolean) = withTimeout(15_000) { while (!test()) delay(10) }
    fun testTextRowClickKeepsTheShownIdentityAcrossADeferredRebind() {
        instrumentation.runOnMainSync {
            val context = instrumentation.targetContext
            var clicked: String? = null
            val rows = TextRows<String>(context, { it }, { clicked = it })
            rows.update(listOf("shown"))
            val view = rows.getView(0, null, FrameLayout(context)) as TextView
            assertEquals("shown", view.text.toString())
            rows.update(listOf("replacement"))
            view.performClick()
            assertEquals("shown", clicked)
            rows.update(emptyList())
            view.performClick()
            assertEquals("shown", clicked)
        }
    }
    fun testIndependentCustodyDialogIsReadOnlyForActualActiveOwner() = runBlocking {
        val activity = activity
        val app = activity.application as FileXplorerApplication
        waitFor { app.screens.state.value.workspace != null }
        val runtime = (app.runtime.open() as Outcome.Success).value
        val before = runtime.withServices { (files.jobs() as Outcome.Success).value.map { it.id } }
        instrumentation.runOnMainSync { app.screens.page(WorkspacePage.JOBS) }
        waitFor {
            var present = false
            instrumentation.runOnMainSync { present = activity.findViewById<Button>(R.id.job_custody) != null }
            present
        }
        instrumentation.runOnMainSync { assertTrue(activity.findViewById<Button>(R.id.job_custody).performClick()) }
        waitFor { instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText("Original job-owner custody")?.isNotEmpty() == true }
        val actual = (app.runtime.inspectJobCustody() as Outcome.Success).value
        assertEquals(dev.muntedcrocodile.filexplorer.runtime.ApplicationCustodyPhase.ACTIVE, actual.phase)
        assertFalse(jobCustodyPresentation(actual).canAcknowledgeAddressFacts)
        assertEquals(before, runtime.withServices { (files.jobs() as Outcome.Success).value.map { it.id } })
    }
    fun testActualHiddenNamesPathFirstRecycledRowsAndUnavailableTerminal() = runBlocking {
        val activity = activity
        val app = activity.application as FileXplorerApplication
        val model = app.screens
        val fixtures = File(activity.cacheDir, "native-ui-${System.nanoTime()}").apply { mkdir() }
        File(fixtures, ".hidden\nβ").writeText("real native UI bytes")
        var tab: TabId? = null
        try {
            waitFor { model.state.value.workspace != null }
            model.dispatch(ScreenAction.Open(loc(fixtures))).join()
            waitFor { model.state.value.workspace!!.tabs.any { it.state.navigation.current == loc(fixtures) } }
            tab = model.state.value.workspace!!.tabs.single { it.state.navigation.current == loc(fixtures) }.state.id
            model.dispatch(ScreenAction.Show(tab, listOf(tab))).join()
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                val exact = activity.findViewById<TextView>(R.id.exact_path)
                assertEquals(fixtures.absolutePath, exact.text.toString())
                val list = activity.findViewById<ListView>(R.id.directory_list)
                assertEquals(2, list.adapter.count) // navigation parent plus actual hidden entry
                val row = list.adapter.getView(1, null, list)
                assertSame(row, list.adapter.getView(1, row, list)) // native row recycling
                assertTrue(allText(row).any { it.contains(".hidden\\nβ") })
                assertFalse(activity.findViewById<Button>(R.id.bottom_terminal).isEnabled)
                val tabs = activity.findViewById<Button>(R.id.bottom_tabs)
                assertEquals(0, (tabs.parent as ViewGroup).indexOfChild(tabs))
                assertTrue(tabs.performClick()) // actual left drawer, no simulated tabs
            }
        } finally {
            tab?.let { model.dispatch(ScreenAction.Close(it)).join() }
            fixtures.deleteRecursively()
        }
    }
    fun testRecreationReusesApplicationModelAndConfirmedWorkspaceWithoutReopeningOwner() = runBlocking {
        val old = activity; val app = old.application as FileXplorerApplication; val model = app.screens
        waitFor { model.state.value.workspace != null }
        val fixtures = File(old.cacheDir, "native-recreate-${System.nanoTime()}").apply { mkdir() }
        var tab: TabId? = null
        try {
            model.dispatch(ScreenAction.Open(loc(fixtures))).join()
            waitFor { model.state.value.workspace!!.tabs.any { it.state.navigation.current == loc(fixtures) } }
            tab = model.state.value.workspace!!.tabs.single { it.state.navigation.current == loc(fixtures) }.state.id
            val ownerBefore = app.runtime.open().let { (it as Outcome.Success).value }
            val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
            instrumentation.runOnMainSync { old.recreate() }
            val replacement = instrumentation.waitForMonitorWithTimeout(monitor, 10_000) as MainActivity
            instrumentation.removeMonitor(monitor)
            instrumentation.waitForIdleSync()
            assertSame(model, (replacement.application as FileXplorerApplication).screens)
            assertSame(ownerBefore, (app.runtime.open() as Outcome.Success).value)
            assertTrue(model.state.value.workspace!!.tabs.any { it.state.id == tab })
        } finally { tab?.let { model.dispatch(ScreenAction.Close(it)).join() }; fixtures.deleteRecursively() }
    }
    private fun allText(view: View): List<String> = when (view) {
        is ViewGroup -> (0 until view.childCount).flatMap { allText(view.getChildAt(it)) }
        is TextView -> listOf(view.text.toString())
        else -> emptyList()
    }
}
