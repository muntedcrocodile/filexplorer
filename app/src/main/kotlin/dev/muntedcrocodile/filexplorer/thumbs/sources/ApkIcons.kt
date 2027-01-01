// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.content.res.XmlResourceParser
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.util.TypedValue
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.math.max

/**
 * Size guard for APK icons. `ApplicationInfo.loadIcon` decodes the icon's bitmaps at their full
 * size, so a hostile APK could ship a 30,000-pixel PNG. Before any inflation every bitmap the
 * icon references is header-checked, and their total is held to [budget]. Uses no Android types.
 */
object IconGuard {
    /**
     * Pixels one icon may always decode to, whatever px: the background, foreground and
     * monochrome layers of an adaptive icon at xxxhdpi (432 px each, 2.2 MB ARGB in total).
     */
    const val PIXEL_FLOOR = 3L * 432 * 432

    /** Most resources one icon may reference (layers, nested XML). */
    const val MAX_RESOURCES = 32

    /**
     * Most vector drawables one icon may hold: an adaptive icon's three layers and one to spare.
     * Each caches a bitmap of its bounds, up to 2048 × 2048, which the pixel budget cannot see.
     */
    const val MAX_VECTORS = 4

    /** Deepest chain of references followed from one file to another. */
    const val MAX_DEPTH = 6

    /** Deepest nesting of elements in one XML file. The framework inflates and draws each level in a call of its own. */
    const val MAX_NESTING = 50

    /** Most parser events read from one XML file. */
    const val MAX_XML_EVENTS = 10_000

    /** Most chunks read from one PNG. */
    const val MAX_PNG_CHUNKS = 10_000

    /**
     * Bitmap types an icon may use. JPEG, HEIF and AVIF can carry a gain map, a second image that
     * the framework decodes too and the size in the header says nothing about.
     */
    val BITMAP_TYPES = setOf("image/png", "image/webp", "image/gif")

    private const val DENSITY_MDPI = 160
    private const val DENSITY_MIN = 120
    private const val DENSITY_MAX = 640
    private const val ICON_DP = 48

    /** Density at which a 48 dp launcher icon is about [px] pixels, within ldpi..xxxhdpi. */
    fun density(px: Int): Int {
        require(px > 0) { "px must be positive" }
        return (px.toLong() * DENSITY_MDPI / ICON_DP).coerceIn(DENSITY_MIN.toLong(), DENSITY_MAX.toLong()).toInt()
    }

    /** Pixel budget for all of one icon's bitmaps together at [px]. */
    fun budget(px: Int): Long = max(Sampling.pixelBudget(px), PIXEL_FLOOR)

    /** Whether [png] carries a gain map (a `gdAT` chunk). Throws [IOException] when it is not a whole PNG. */
    fun hasGainMap(png: InputStream): Boolean {
        val data = DataInputStream(BufferedInputStream(png))
        if (data.readLong() != PNG_SIGNATURE) throw IOException("Not a PNG")
        repeat(MAX_PNG_CHUNKS) {
            val length = data.readInt()
            if (length < 0) throw IOException("Bad PNG chunk length")
            when (data.readInt()) {
                GDAT -> return true
                IEND -> return false
            }
            data.skipNBytes(length + 4L) // the chunk's data and its checksum
        }
        throw IOException("Too many PNG chunks")
    }

    private const val PNG_SIGNATURE = -0x76afb1b8f2f5e5f6L // 89 50 4E 47 0D 0A 1A 0A
    private const val GDAT = 0x67644154
    private const val IEND = 0x49454E44
}

/** The resources an icon is made of. Everything resolves at one density, chosen by the implementation. */
internal interface IconResources {
    /** What [id] resolves to, or null when it does not exist. */
    fun resolve(id: Int): IconValue?

    /** Opens a compiled XML file, or null when it cannot be read. */
    fun xml(file: IconValue.File): IconXml?

    /** What the image's headers say (no pixels decoded), or null when unreadable. */
    fun bitmap(file: IconValue.File): IconBitmap?
}

/** [mimeType] is the type the decoder recognised, whatever the file is called. */
internal data class IconBitmap(val width: Int, val height: Int, val mimeType: String?, val hasGainMap: Boolean = false)

internal sealed interface IconValue {
    /** A colour or another value without a file. */
    data object Inline : IconValue
    data class File(val cookie: Int, val path: String) : IconValue
}

internal interface IconXml : Closeable {
    /** The next event, or null at the end. */
    fun next(): IconEvent?
}

/** The start of element [name], or any other event when that is null. [isEnd] marks the end of an element. */
internal data class IconEvent(
    val name: String?,
    val attributes: List<IconAttribute> = emptyList(),
    val isEnd: Boolean = false,
)

/** [reference] is the resource an attribute points at, or 0. */
internal data class IconAttribute(
    val reference: Int,
    /** `android:drawable`, whose value the framework loads as a drawable. */
    val isDrawable: Boolean = false,
    /** The value is a compiled colour or number, not a string. */
    val isNumber: Boolean = false,
)

/**
 * Walks an icon and everything it references before it is inflated, adding up the pixels of all
 * its bitmaps. Raw sizes are counted: the framework only ever scales resource bitmaps down (and
 * nine-patches not at all), so no decode exceeds them.
 *
 * Drawing an `<adaptive-icon>` allocates a bitmap of its bounds. As the icon's own root those are
 * the requested size, but anything around it (an `<inset>` with negative insets, a `<layer-list>`)
 * can enlarge them without limit, so it is refused everywhere else: nested in a file, or as the
 * root of a file that another drawable refers to. Single use.
 */
internal class IconWalk(private val resources: IconResources, private var pixels: Long) {
    private var visited = 0
    private var vectors = 0

    /** False as soon as anything is unreadable, too deep, or brings the total over the budget. */
    fun safe(id: Int, depth: Int = 0): Boolean {
        if (depth > IconGuard.MAX_DEPTH || ++visited > IconGuard.MAX_RESOURCES) return false
        return when (val value = resources.resolve(id)) {
            null -> false
            IconValue.Inline -> true
            // An alias (a resource that is only a reference) has already been followed at this depth.
            is IconValue.File -> if (value.path.endsWith(".xml")) safeXml(value, depth) else safeBitmap(value)
        }
    }

    private fun safeXml(file: IconValue.File, depth: Int): Boolean {
        val xml = resources.xml(file) ?: return false
        return xml.use { safeElements(it, depth) }
    }

    private fun safeElements(xml: IconXml, depth: Int): Boolean {
        var events = 0
        var nesting = 0
        var atRoot = true
        while (true) {
            val event = xml.next() ?: return true
            if (++events > IconGuard.MAX_XML_EVENTS) return false
            if (event.isEnd) nesting--
            if (event.name != null) {
                if (++nesting > IconGuard.MAX_NESTING) return false
                if (event.name == "adaptive-icon" && !(atRoot && depth == 0)) return false
                // <drawable class="adaptive-icon"> is inflated as that element. Real icons don't use it.
                if (event.name == "drawable") return false
                // Any name the framework doesn't know is a class to inflate, which would hide a vector.
                if ('.' in event.name) return false
                if (event.name == "vector" && ++vectors > IconGuard.MAX_VECTORS) return false
                atRoot = false
            }
            for (a in event.attributes) {
                if (a.reference != 0) {
                    if (!safe(a.reference, depth + 1)) return false
                } else if (a.isDrawable && !a.isNumber) {
                    // A literal string here is opened as a file path, without any resource lookup.
                    return false
                }
            }
        }
    }

    private fun safeBitmap(file: IconValue.File): Boolean {
        val bitmap = resources.bitmap(file) ?: return false
        if (bitmap.mimeType !in IconGuard.BITMAP_TYPES || bitmap.hasGainMap) return false
        if (bitmap.width <= 0 || bitmap.height <= 0) return false
        pixels -= bitmap.width.toLong() * bitmap.height
        return pixels >= 0
    }
}

/** Loads APK icons through [IconWalk]: no preview rather than an unbounded decode. */
internal object ApkIcons {
    /** The icon of [app] (whose source dirs point at the APK) rasterised at [px] × [px], or null. */
    fun load(pm: PackageManager, app: ApplicationInfo, px: Int): Bitmap? {
        if (app.icon == 0) return null
        // The density is set on the Resources, not passed to getDrawableForDensity: <selector>,
        // <layer-list>, <inset> and similar inflate their children at the Resources' own density,
        // which must be the one the walk checked.
        val res = pm.getResourcesForApplication(app, Configuration().apply { densityDpi = IconGuard.density(px) })
        if (!IconWalk(PackageIconResources(res), IconGuard.budget(px)).safe(app.icon)) return null
        val icon = res.getDrawable(app.icon, null) ?: return null
        val out = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        icon.setBounds(0, 0, px, px)
        icon.draw(Canvas(out))
        return out
    }
}

/** [IconResources] over an APK's own [Resources], at that object's density. */
private class PackageIconResources(private val res: Resources) : IconResources {
    override fun resolve(id: Int): IconValue? {
        val v = TypedValue()
        try {
            res.getValue(id, v, true)
        } catch (_: Resources.NotFoundException) {
            return null
        }
        if (v.type != TypedValue.TYPE_STRING) return IconValue.Inline
        val path = v.string?.toString() ?: return IconValue.Inline
        return IconValue.File(v.assetCookie, path)
    }

    override fun xml(file: IconValue.File): IconXml? =
        try { PackageIconXml(res.assets.openXmlResourceParser(file.cookie, file.path)) } catch (_: Exception) { null }

    override fun bitmap(file: IconValue.File): IconBitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        read(file) { BitmapFactory.decodeStream(it, null, opts); true } ?: return null
        // A PNG whose chunks cannot be read may have a gain map.
        val gainMap = opts.outMimeType == "image/png" && read(file) { IconGuard.hasGainMap(it) } != false
        return IconBitmap(opts.outWidth, opts.outHeight, opts.outMimeType, gainMap)
    }

    /** Null when [file] cannot be opened or [block] fails. */
    private fun read(file: IconValue.File, block: (InputStream) -> Boolean): Boolean? {
        // Image entries are stored uncompressed by the build tools; a compressed one cannot be
        // opened as a descriptor, so it gets no preview.
        val afd = try { res.assets.openNonAssetFd(file.cookie, file.path) } catch (_: Exception) { return null }
        return try {
            afd.createInputStream().use(block)
        } catch (_: Exception) {
            null
        } finally {
            try { afd.close() } catch (_: Exception) { }
        }
    }
}

private class PackageIconXml(private val parser: XmlResourceParser) : IconXml {
    override fun next(): IconEvent? = when (parser.next()) {
        XmlPullParser.END_DOCUMENT -> null
        XmlPullParser.START_TAG -> IconEvent(parser.name, List(parser.attributeCount) { i ->
            IconAttribute(
                reference = parser.getAttributeResourceValue(i, 0),
                isDrawable = parser.getAttributeNameResource(i) == android.R.attr.drawable,
                // Each call returns its default only when the value is not a compiled number or colour.
                isNumber = parser.getAttributeIntValue(i, 0) == parser.getAttributeIntValue(i, 1),
            )
        })
        XmlPullParser.END_TAG -> IconEvent(null, isEnd = true)
        else -> IconEvent(null)
    }

    override fun close() = parser.close()
}
