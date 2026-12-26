// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs

import android.graphics.Bitmap
import dev.muntedcrocodile.filexplorer.fs.Entry
import dev.muntedcrocodile.filexplorer.fs.EntryType
import dev.muntedcrocodile.filexplorer.fs.Location
import kotlinx.coroutines.CancellationException
import java.io.OutputStream
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Distinct Bitmap instances without the platform (android.jar stubs have no constructor). */
internal object FakeBitmaps {
    private val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    private val allocate = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)

    fun new(): Bitmap = allocate.invoke(unsafe, Bitmap::class.java) as Bitmap
}

/** Codec over fake bitmaps: each encodes to "FAKE<id>", padded so its cache file has its disk size. */
internal class FakeCodec : ThumbCodec {
    private data class Info(val id: Int, val bytes: Int, val alpha: Boolean, val diskBytes: Int)

    private val infos = IdentityHashMap<Bitmap, Info>()
    private val byId = HashMap<Int, Bitmap>()
    val decodes = AtomicInteger()

    @Synchronized fun bitmap(bytes: Int = 1000, alpha: Boolean = false, diskBytes: Int = bytes): Bitmap {
        val bitmap = FakeBitmaps.new()
        val info = Info(byId.size + 1, bytes, alpha, diskBytes)
        infos[bitmap] = info
        byId[info.id] = bitmap
        return bitmap
    }

    override val extensions = listOf("webp", "png")

    @Synchronized override fun byteCount(bitmap: Bitmap) = infos.getValue(bitmap).bytes

    @Synchronized override fun extensionFor(bitmap: Bitmap) = if (infos.getValue(bitmap).alpha) "png" else "webp"

    /** Runs inside [encode] before writing. */
    @Volatile var beforeEncode: () -> Unit = {}

    override fun encode(bitmap: Bitmap, extension: String, out: OutputStream): Boolean {
        beforeEncode()
        val info = synchronized(this) { infos.getValue(bitmap) }
        val head = "FAKE${info.id}\n".toByteArray()
        out.write(head)
        out.write(ByteArray((info.diskBytes - DiskThumbCache.TRAILER_BYTES - head.size).coerceAtLeast(0)) { ' '.code.toByte() })
        return true
    }

    /** Runs inside [decode]; returning false makes the decode fail. */
    @Volatile var beforeDecode: (() -> Boolean)? = null

    override fun decode(bytes: ByteArray, length: Int, extension: String): Bitmap? {
        decodes.incrementAndGet()
        if (beforeDecode?.invoke() == false) return null
        val text = String(bytes, 0, length)
        if (!text.startsWith("FAKE")) return null
        return synchronized(this) { byId[text.removePrefix("FAKE").substringBefore('\n').toInt()] }
    }
}

/** Scriptable source that records every load start and cancellation. */
internal open class FakeSource(
    private val scope: String = ThumbKey.SCOPE_LOCAL,
    private val version: String? = null,
    private val accepts: (Entry) -> Boolean = { it.location is Location.Local },
    private val planOf: (Entry) -> SourcePlan = { SourcePlan.Try },
    var loader: suspend (Entry, Int) -> Bitmap? = { _, _ -> null },
) : ThumbnailSource {
    val planCalls = AtomicInteger()
    val started: MutableList<String> = Collections.synchronizedList(ArrayList())
    val cancelled: MutableList<String> = Collections.synchronizedList(ArrayList())

    override fun plan(entry: Entry): SourcePlan {
        planCalls.incrementAndGet()
        return if (accepts(entry)) planOf(entry) else SourcePlan.NotMine
    }

    override fun keyOf(entry: Entry, px: Int) = ThumbKey(scope, entry.location.display, null, null, version, 0)

    override suspend fun load(entry: Entry, px: Int): Bitmap? {
        started += entry.name
        try {
            return loader(entry, px)
        } catch (e: CancellationException) {
            cancelled += entry.name
            throw e
        }
    }
}

internal class SelfLimitingFakeSource(loader: suspend (Entry, Int) -> Bitmap?) :
    FakeSource(loader = loader), SelfLimitingThumbnailSource

internal fun localFile(name: String, size: Long? = 100, modified: Long? = 1_000, type: EntryType = EntryType.FILE) =
    Entry(Location.Local("/sdcard/DCIM/$name"), name, type, size = size, modified = modified)

internal fun remoteFile(connection: String, name: String, size: Long? = 100) =
    Entry(Location.Remote(connection, "/photos/$name"), name, EntryType.FILE, size = size, modified = 1_000)

internal fun key(identity: String, scope: String = ThumbKey.SCOPE_LOCAL, size: Long? = 1, px: Int = 96) =
    ThumbKey(scope, identity, size, 5, null, px)
