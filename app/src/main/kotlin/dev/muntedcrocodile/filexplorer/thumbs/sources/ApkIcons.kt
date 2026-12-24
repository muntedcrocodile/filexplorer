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
import java.io.Closeable
import kotlin.math.max

/**
 * Size guard for APK icons. `ApplicationInfo.loadIcon` decodes the icon's bitmaps at their full
 * size, so a hostile APK could ship a 30,000-pixel PNG. Before any inflation every bitmap the
 * icon references is header-checked, and their total is held to [budget]. Pure maths.
 */
object IconGuard {
    /**
     * Pixels one icon may always decode to, whatever px: the background, foreground and
     * monochrome layers of an adaptive icon at xxxhdpi (432 px each, 2.2 MB ARGB in total).
     */
    const val PIXEL_FLOOR = 3L * 432 * 432

    /** Most resources one icon may reference (layers, nested XML). */
    const val MAX_RESOURCES = 32

    /** Deepest XML nesting followed. */
    const val MAX_DEPTH = 6

    /** Most parser events read from one XML file. */
    const val MAX_XML_EVENTS = 10_000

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
}

/** The resources an icon is made of. Everything resolves at one density, chosen by the implementation. */
internal interface IconResources {
    /** What [id] resolves to, or null when it does not exist. */
    fun resolve(id: Int): IconValue?

    /** Opens a compiled XML file, or null when it cannot be read. */
    fun xml(file: IconValue.File): IconXml?

    /** Width and height from the image header (no pixels decoded), or null when unreadable. */
    fun bitmapSize(file: IconValue.File): Pair<Int, Int>?
}

internal sealed interface IconValue {
    /** A colour or another value without a file. */
    data object Inline : IconValue
    data class File(val cookie: Int, val path: String) : IconValue
}

internal interface IconXml : Closeable {
    /** Attributes of the element the next event starts, empty for any other event, null at the end. */
    fun next(): List<IconAttribute>?
}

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
 * nine-patches not at all), so no decode exceeds them. Single use.
 */
internal class IconWalk(private val resources: IconResources, private var pixels: Long) {
    private var visited = 0

    /** False as soon as anything is unreadable, too deep, or brings the total over the budget. */
    fun safe(id: Int, depth: Int = 0): Boolean {
        if (depth > IconGuard.MAX_DEPTH || ++visited > IconGuard.MAX_RESOURCES) return false
        return when (val value = resources.resolve(id)) {
            null -> false
            IconValue.Inline -> true
            is IconValue.File -> if (value.path.endsWith(".xml")) safeXml(value, depth) else safeBitmap(value)
        }
    }

    private fun safeXml(file: IconValue.File, depth: Int): Boolean {
        val xml = resources.xml(file) ?: return false
        return xml.use { safeElements(it, depth) }
    }

    private fun safeElements(xml: IconXml, depth: Int): Boolean {
        var events = 0
        while (true) {
            val attributes = xml.next() ?: return true
            if (++events > IconGuard.MAX_XML_EVENTS) return false
            for (a in attributes) {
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
        val (width, height) = resources.bitmapSize(file) ?: return false
        if (width <= 0 || height <= 0) return false
        pixels -= width.toLong() * height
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

    override fun bitmapSize(file: IconValue.File): Pair<Int, Int>? {
        // Image entries are stored uncompressed by the build tools; a compressed one cannot be
        // opened as a descriptor, so it gets no preview.
        val afd = try { res.assets.openNonAssetFd(file.cookie, file.path) } catch (_: Exception) { return null }
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            afd.createInputStream().use { BitmapFactory.decodeStream(it, null, opts) }
        } catch (_: Exception) {
            return null
        } finally {
            try { afd.close() } catch (_: Exception) { }
        }
        return opts.outWidth to opts.outHeight
    }
}

private class PackageIconXml(private val parser: XmlResourceParser) : IconXml {
    override fun next(): List<IconAttribute>? = when (parser.next()) {
        XmlPullParser.END_DOCUMENT -> null
        XmlPullParser.START_TAG -> List(parser.attributeCount) { i ->
            IconAttribute(
                reference = parser.getAttributeResourceValue(i, 0),
                isDrawable = parser.getAttributeNameResource(i) == android.R.attr.drawable,
                // Each call returns its default only when the value is not a compiled number or colour.
                isNumber = parser.getAttributeIntValue(i, 0) == parser.getAttributeIntValue(i, 1),
            )
        }
        else -> emptyList()
    }

    override fun close() = parser.close()
}
