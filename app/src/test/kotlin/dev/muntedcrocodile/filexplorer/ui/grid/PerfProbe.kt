// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.ui.grid

import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import java.io.File
import java.lang.management.ManagementFactory
import java.util.Locale

/**
 * Report-only cost probe: CPU time (not wall time, so a loaded machine distorts it less) and bytes
 * allocated by the calling thread. Lines go to stdout as `PERF ...` and to
 * `app/build/reports/tests/gv-perf/jvm.txt` (CI uploads that directory). Tests assert counts and generous ceilings, never time.
 */
internal object PerfProbe {
    data class Cost(val micros: Double, val bytes: Long)

    private val bean = ManagementFactory.getThreadMXBean()
    // com.sun.management is not on the Android compile classpath.
    private val allocated = runCatching {
        Class.forName("com.sun.management.ThreadMXBean").getMethod("getThreadAllocatedBytes", Long::class.javaPrimitiveType)
    }.getOrNull()

    /** Gradle runs unit tests in the module directory. Truncated once per test process. */
    private val file: File by lazy {
        File("build/reports/tests/gv-perf/jvm.txt").apply { parentFile!!.mkdirs(); writeText("") }
    }

    private fun bytes(): Long = allocated?.invoke(bean, Thread.currentThread().id) as? Long ?: 0

    @Synchronized fun note(line: String) {
        println("PERF $line")
        file.appendText(line + "\n")
    }

    /** Median of [runs] after [warmup] runs; [per] divides the result (operations in one run). */
    fun measure(label: String, per: Int = 1, warmup: Int = 5, runs: Int = 9, block: () -> Any?): Cost {
        repeat(warmup) { sink = block() }
        val samples = List(runs) {
            val b = bytes()
            val t = bean.currentThreadCpuTime
            sink = block()
            Cost((bean.currentThreadCpuTime - t) / 1000.0, bytes() - b)
        }
        val cost = Cost(samples.map { it.micros }.sorted()[runs / 2] / per, samples.map { it.bytes }.sorted()[runs / 2] / per)
        note(String.format(Locale.ROOT, "%-62s %12.2f us %12d B", label, cost.micros, cost.bytes))
        return cost
    }

    /** Keeps results reachable, so the JIT cannot drop the measured work. */
    @Volatile private var sink: Any? = null
}

/** Deterministic synthetic listing: camera images, long document names, text and some folders. */
internal fun syntheticListing(n: Int, dir: String = "/storage/emulated/0/DCIM/Camera"): List<Entry> = List(n) { i ->
    // A fixed permutation (n is not a multiple of 7919), so sorting has work to do.
    val id = ((i.toLong() * 7919 + 13) % n).toInt()
    val name = when (id % 10) {
        0 -> "Folder $id"
        1 -> "notes-$id.txt"
        2 -> "Quarterly report for the archive, revision $id (final).pdf"
        else -> String.format(Locale.ROOT, "IMG_20240101_%06d.jpg", id)
    }
    Entry(
        Location.Local("$dir/$name"), name, if (id % 10 == 0) EntryType.DIRECTORY else EntryType.FILE,
        size = 1_000L + id * 37L % 9_000_000, modified = 1_700_000_000_000 + id * 61_000L, mode = 0b110_100_100,
        owner = "u0_a100", group = "u0_a100",
    )
}
