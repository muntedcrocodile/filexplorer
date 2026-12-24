// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.perf

import android.app.Activity
import android.app.UiAutomation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.test.platform.app.InstrumentationRegistry
import dev.muntedcrocodile.filexplorer.MainActivity
import dev.muntedcrocodile.filexplorer.fs.Location
import dev.muntedcrocodile.filexplorer.thumbs.Thumbnails
import dev.muntedcrocodile.filexplorer.ui.AppState
import dev.muntedcrocodile.filexplorer.ui.Page
import dev.muntedcrocodile.filexplorer.workspace.ViewMode
import dev.muntedcrocodile.filexplorer.workspace.Workspace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * Opt-in scroll and memory measurement of the real explorer over a folder of 10,000 or 50,000
 * generated files. It opens the folder in a new tab, then for the grid and for the list flings from
 * top to bottom (cold thumbnail cache) and back to the top (warm), and finally toggles selections
 * at the bottom. It reports numbers; it fails only when the listing or scrolling does not work.
 *
 * Measured with [FrameMetrics] (platform API): total frame time percentiles, frames that missed
 * their deadline, and Java heap, native heap and PSS before, at the peak of and after each pass.
 *
 * ## Running it
 *
 * Build and install the debug app and its test APK, keep the screen on and unlocked, then:
 *
 * ```
 * ./gradlew :app:assembleDebug :app:assembleDebugAndroidTest
 * adb install -r app/build/outputs/apk/debug/app-debug.apk
 * adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
 * adb shell am instrument -w -e fxPerf true \
 *   -e class dev.muntedcrocodile.filexplorer.perf.GridScrollPerfTest#entries10k \
 *   dev.muntedcrocodile.filexplorer.test/androidx.test.runner.AndroidJUnitRunner
 * ```
 *
 * Use `#entries50k` for the large folder, or the class alone for both. `-e flings 60` caps the
 * flings per direction (default 60). A pass that reaches the cap jumps to the end and says
 * `reachedEnd=false`; raise the cap for a complete scroll of 50,000 entries. Results are printed by
 * `am instrument` and logged under the tag `FxGridPerf`.
 *
 * ## What it touches
 *
 * - Without `fxPerf true` every test is skipped. It lives in `androidTestDebug`, so the minified
 *   smoke APK that CI runs does not contain it.
 * - Files go to app-private storage (about 4 KiB each on disk: 40 MB or 200 MB) and are deleted
 *   afterwards. A run that was killed leaves them there; the next run removes them and their tab.
 * - The app's thumbnail caches are cleared before and after. The user's tabs, split and active tab
 *   are restored. Nothing outside app-private storage is read or written.
 * - Do not use `connectedDebugAndroidTest` on a device with user data: Gradle uninstalls the app
 *   when it finishes. A device that has a release-signed build needs a different test device, since
 *   installing the debug build would mean uninstalling it.
 *
 * Debug builds are slower than release ones, so compare runs of the same build type with each other
 * and do not read the absolute numbers as release performance.
 */
class GridScrollPerfTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val arguments = InstrumentationRegistry.getArguments()
    private val maxFlings = arguments.getString("flings")?.toInt() ?: 60
    private val root = File(context.noBackupFilesDir, "fx-perf")

    // Without this flag the automation connection turns accessibility on, and Compose then keeps
    // its accessibility tree up to date while scrolling, which would be measured too.
    private val automation by lazy { instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_USE_ACCESSIBILITY) }

    @Before fun optIn() = assumeTrue("Pass -e fxPerf true to run", arguments.getString("fxPerf") == "true")

    @Test fun entries10k() = measure(10_000)

    @Test fun entries50k() = measure(50_000)

    private fun measure(count: Int) {
        report("device=${Build.MANUFACTURER} ${Build.MODEL} sdk=${Build.VERSION.SDK_INT} heapLimit=${mib(Runtime.getRuntime().maxMemory())} entries=$count")
        root.deleteRecursively()
        assertTrue(root.mkdirs())
        val dir = File(root, "folder-$count").apply { mkdir() }
        var activity: Activity? = null
        var tab: String? = null
        var before: Pair<String?, String?>? = null
        try {
            assumeTrue("Not enough free space", root.usableSpace > count * 3L * 4096)
            createFiles(dir, count)
            val launched = instrumentation.startActivitySync(
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            activity = launched
            await("workspace") { Workspace.state.value.activeTab != null }
            onMain { launched.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            closeLeftovers()
            before = Workspace.state.value.let { it.activeTab?.id to it.split }
            Thumbnails.clearAll()
            heap("before opening")
            val started = SystemClock.elapsedRealtime()
            val id = onMain {
                AppState.page = Page.EXPLORE
                Workspace.setSplit(null)
                Workspace.openTab(Location.Local(dir.path))
            }
            tab = id
            await("listing", 180_000) { Workspace.dirs.value[id]?.loading == false }
            report("listed in ${SystemClock.elapsedRealtime() - started} ms")
            assertEquals(count, Workspace.dirs.value.getValue(id).entries.size)
            for (mode in listOf(ViewMode.GRID, ViewMode.LIST)) {
                Thumbnails.clearAll()
                onMain { Workspace.setViewMode(id, mode) }
                scenario(launched, id, mode, count)
            }
        } finally {
            onMain {
                tab?.let { AppState.clearSelection(it); Workspace.closeTab(it) }
                before?.let { (active, split) ->
                    active?.let(Workspace::activate)
                    Workspace.setSplit(split)
                }
                activity?.finish()
            }
            root.deleteRecursively()
            Thumbnails.clearAll()
        }
    }

    private fun scenario(activity: Activity, tab: String, mode: ViewMode, count: Int) {
        val name = mode.name.lowercase()
        // The list is on screen once it has been sorted.
        await("$name on screen", 60_000) { onMain { scroller(activity) } != null }
        SystemClock.sleep(1_500)
        val scroller = checkNotNull(onMain { scroller(activity) })
        heap("$name at top")
        pass(activity, "$name down, cold cache") { flingToEnd(scroller, forward = true, count) }
        heap("$name at bottom")
        // Every selection change rebuilds what depends on it; the bottom is the worst place for it.
        val entries = Workspace.dirs.value.getValue(tab).entries
        pass(activity, "$name toggle, 1-20 selected") { toggles(tab, entries.take(20).map { it.location }) }
        onMain { AppState.selection[tab] = entries.mapTo(mutableSetOf()) { it.location } }
        SystemClock.sleep(1_000)
        pass(activity, "$name toggle, all selected") { toggles(tab, entries.take(20).map { it.location }) }
        onMain { AppState.clearSelection(tab) }
        SystemClock.sleep(500)
        pass(activity, "$name up, warm cache") { flingToEnd(scroller, forward = false, count) }
        heap("$name back at top")
    }

    private fun toggles(tab: String, locations: List<Location>): String {
        for (l in locations) {
            onMain { AppState.toggle(tab, l) }
            SystemClock.sleep(120)
        }
        return "changes=${locations.size}"
    }

    // ---------------------------------------------------------------- scrolling

    /** The explorer's vertical lazy layout and where it is on screen. */
    private class Scroller(val range: ScrollAxisRange, val toIndex: (Int) -> Boolean, val x: Float, val top: Float, val bottom: Float) {
        fun canScroll(forward: Boolean) = if (forward) range.value() < range.maxValue() else range.value() > 0f
    }

    /** Main thread. Read once per scenario: the range reads live scroll state, so polling stays cheap. */
    private fun scroller(activity: Activity): Scroller? {
        val compose = find(activity.window.decorView) ?: return null
        val node = compose.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false)
            .filter { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }
            .maxByOrNull(SemanticsNode::heightPx) ?: return null
        val origin = IntArray(2).also(compose.view::getLocationOnScreen)
        val inRoot = node.boundsInRoot
        val scrollTo = node.config.getOrNull(SemanticsActions.ScrollToIndex)?.action ?: return null
        return Scroller(
            node.config[SemanticsProperties.VerticalScrollAxisRange], scrollTo,
            x = origin[0] + inRoot.left + inRoot.width * 0.4f, top = origin[1] + inRoot.top, bottom = origin[1] + inRoot.bottom,
        )
    }

    private fun find(view: View): ViewRootForTest? {
        if (view is ViewRootForTest) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
        return null
    }

    private fun flingToEnd(s: Scroller, forward: Boolean, count: Int): String {
        var flings = 0
        while (flings < maxFlings && onMain { s.canScroll(forward) }) {
            swipe(s, forward)
            flings++
            SystemClock.sleep(450)
        }
        // Let the last fling end.
        var last = Float.NaN
        while (true) {
            val now = onMain { s.range.value() }
            if (now == last) break
            last = now
            SystemClock.sleep(300)
        }
        val reached = onMain { !s.canScroll(forward) }
        if (!reached) {
            onMain { s.toIndex(if (forward) count else 0) } // the parent row is item 0
            SystemClock.sleep(500)
        }
        return "flings=$flings reachedEnd=$reached"
    }

    /** A fast 70 ms swipe over 60 % of the layout's height; released at speed, so it flings. */
    private fun swipe(s: Scroller, forward: Boolean) {
        val height = s.bottom - s.top
        val from = s.top + height * if (forward) 0.8f else 0.2f
        val to = s.top + height * if (forward) 0.2f else 0.8f
        val down = SystemClock.uptimeMillis()
        val steps = 9
        for (i in 0..steps) {
            val action = when (i) { 0 -> MotionEvent.ACTION_DOWN; steps -> MotionEvent.ACTION_UP; else -> MotionEvent.ACTION_MOVE }
            // The up event repeats the last position, as a finger leaving the screen does.
            val fraction = minOf(i, steps - 1) / (steps - 1f)
            val at = down + i * 8L
            SystemClock.sleep((at - SystemClock.uptimeMillis()).coerceAtLeast(0))
            val event = MotionEvent.obtain(down, at, action, s.x, from + (to - from) * fraction, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            assertTrue("The device refused injected input", automation.injectInputEvent(event, false))
            event.recycle()
        }
    }

    // ---------------------------------------------------------------- measuring

    private class Frames : Window.OnFrameMetricsAvailableListener {
        private val totals = ArrayList<Long>()
        private var missed = 0
        private var lost = 0
        var javaPeak = 0L
        var nativePeak = 0L

        @Synchronized override fun onFrameMetricsAvailable(window: Window, metrics: FrameMetrics, dropCountSinceLastInvocation: Int) {
            lost += dropCountSinceLastInvocation
            if (metrics.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 1L) return
            val total = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            totals += total
            if (total > metrics.getMetric(FrameMetrics.DEADLINE)) missed++
            if (totals.size % 10 == 0) {
                javaPeak = maxOf(javaPeak, javaUsed())
                nativePeak = maxOf(nativePeak, Debug.getNativeHeapAllocatedSize())
            }
        }

        @Synchronized fun summary(): String {
            if (totals.isEmpty()) return "frames=0"
            val sorted = totals.sorted()
            fun ms(q: Double) = "%.1f".format(sorted[((sorted.size - 1) * q).toInt()] / 1e6)
            return "frames=${sorted.size} p50=${ms(0.5)} p90=${ms(0.9)} p95=${ms(0.95)} p99=${ms(0.99)} max=${ms(1.0)} ms " +
                "missedDeadline=$missed (${"%.1f".format(100.0 * missed / sorted.size)} %) over700ms=${sorted.count { it > 700_000_000 }} " +
                "unreported=$lost peakJava=${mib(javaPeak)} peakNative=${mib(nativePeak)}"
        }
    }

    private fun pass(activity: Activity, label: String, block: () -> String) {
        val thread = HandlerThread("fx-perf-frames").apply { start() }
        val frames = Frames()
        try {
            onMain { activity.window.addOnFrameMetricsAvailableListener(frames, Handler(thread.looper)) }
            val note = try {
                block().also { SystemClock.sleep(300) }
            } finally {
                onMain { activity.window.removeOnFrameMetricsAvailableListener(frames) }
            }
            report("[$label] $note ${frames.summary()}")
        } finally {
            thread.quitSafely()
        }
    }

    private fun heap(label: String) {
        Runtime.getRuntime().gc()
        SystemClock.sleep(300)
        val info = Debug.MemoryInfo().also(Debug::getMemoryInfo)
        report("[$label] java=${mib(javaUsed())} native=${mib(Debug.getNativeHeapAllocatedSize())} " +
            "pss=${mib(info.totalPss * 1024L)} graphics=${mib((info.getMemoryStat("summary.graphics")?.toLong() ?: 0) * 1024)}")
    }

    private fun report(line: String) {
        Log.i(TAG, line)
        instrumentation.sendStatus(0, Bundle().apply { putString("stream", "\n$TAG $line") })
    }

    // ---------------------------------------------------------------- fixture

    /** Seven JPEGs of 320 x 240 for every three text files, one of which has a long name. */
    private fun createFiles(dir: File, count: Int) {
        val images = List(32, ::jpeg)
        val text = (1..40).joinToString("\n") { "Line $it of a generated text file" }.toByteArray()
        for (i in 0 until count) {
            val (name, bytes) = when (i % 10) {
                0, 1 -> "notes-%06d.txt".format(i) to text
                2 -> "A longer document name for the archive, revision %06d.txt".format(i) to text
                else -> "IMG_20240101_%06d.jpg".format(i) to images[i % images.size]
            }
            File(dir, name).writeBytes(bytes)
        }
    }

    private fun jpeg(seed: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val hue = seed * 360f / 32
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(0f, 0f, 320f, 240f, Color.HSVToColor(floatArrayOf(hue, 0.8f, 0.9f)),
            Color.HSVToColor(floatArrayOf((hue + 90) % 360, 0.8f, 0.3f)), Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, 320f, 240f, paint)
        paint.shader = null
        paint.color = Color.WHITE
        paint.textSize = 96f
        canvas.drawText("$seed", 100f, 150f, paint)
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 60, it); bitmap.recycle() }.toByteArray()
    }

    /** Tabs left by a run that was killed; their files are already gone. */
    private fun closeLeftovers() = onMain {
        Workspace.state.value.tabs
            .filter { (it.location as? Location.Local)?.path?.startsWith(root.path + "/") == true }
            .forEach { Workspace.closeTab(it.id) }
    }

    // ---------------------------------------------------------------- helpers

    private fun <T> onMain(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(block)) }
        return result.get().getOrThrow()
    }

    private fun await(what: String, timeoutMs: Long = 30_000, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!condition()) {
            if (SystemClock.elapsedRealtime() > deadline) throw AssertionError("Timed out waiting for $what")
            SystemClock.sleep(50)
        }
    }

    private companion object {
        const val TAG = "FxGridPerf"
        fun javaUsed() = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
        fun mib(bytes: Long) = "%.1fMiB".format(bytes / 1048576.0)
    }
}

private fun SemanticsNode.heightPx(): Int = size.height
