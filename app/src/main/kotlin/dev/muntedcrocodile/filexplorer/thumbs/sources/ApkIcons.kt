// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.BitmapFactory
import android.util.TypedValue
import org.xmlpull.v1.XmlPullParser
import kotlin.math.max

/**
 * Size guard for APK icons. `ApplicationInfo.loadIcon` decodes the icon's bitmaps at their full
 * (density-scaled) size, so a hostile APK could ship a 30,000-pixel PNG. Before any inflation
 * every bitmap the icon references is header-checked against these bounds. Pure maths.
 */
object IconGuard {
    /** Pixels any icon bitmap may decode to, whatever px: 1 Mpx (4 MB ARGB) fits a 432 px adaptive layer with room. */
    const val PIXEL_FLOOR = 1L shl 20

    /** Pixels a source bitmap may have before density scaling (bounds the decoder's intermediate). */
    const val RAW_PIXEL_CAP = 4096L * 4096

    /** Most resources one icon may reference (layers, nested XML). */
    const val MAX_RESOURCES = 32

    /** Deepest XML nesting followed. */
    const val MAX_DEPTH = 6

    private const val DENSITY_MDPI = 160
    private const val DENSITY_MIN = 120
    private const val DENSITY_MAX = 640
    private const val ICON_DP = 48

    /** Inflation density at which a 48 dp launcher icon is about [px] pixels, within ldpi..xxxhdpi. */
    fun density(px: Int): Int {
        require(px > 0) { "px must be positive" }
        return (px.toLong() * DENSITY_MDPI / ICON_DP).coerceIn(DENSITY_MIN.toLong(), DENSITY_MAX.toLong()).toInt()
    }

    /** Pixel budget for one icon bitmap at [px]. */
    fun budget(px: Int): Long = max(Sampling.pixelBudget(px), PIXEL_FLOOR)

    /**
     * Edge length after the framework's density scaling of a [resDensity] bitmap inflated at
     * [targetDensity] (`TypedValue.DENSITY_DEFAULT` = mdpi, `DENSITY_NONE` = never scaled).
     */
    fun scaledEdge(edge: Int, resDensity: Int, targetDensity: Int): Long {
        val source = when (resDensity) {
            TypedValue.DENSITY_NONE -> return edge.toLong()
            TypedValue.DENSITY_DEFAULT -> DENSITY_MDPI
            else -> resDensity
        }
        if (source == targetDensity) return edge.toLong()
        return (edge.toLong() * targetDensity + source / 2) / source
    }

    /** True when a [width] × [height] bitmap at [resDensity] is safe to inflate for a [px] icon. */
    fun fits(width: Int, height: Int, resDensity: Int, px: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        if (width.toLong() * height > RAW_PIXEL_CAP) return false
        val target = density(px)
        val w = scaledEdge(width, resDensity, target)
        val h = scaledEdge(height, resDensity, target)
        return w * h <= budget(px)
    }
}

/** Loads APK icons through [IconGuard]: no preview rather than an unbounded decode. */
internal object ApkIcons {
    /** The icon of [app] (whose source dirs point at the APK) rasterised at [px] × [px], or null. */
    fun load(pm: PackageManager, app: ApplicationInfo, px: Int): Bitmap? {
        if (app.icon == 0) return null
        val res = pm.getResourcesForApplication(app)
        val density = IconGuard.density(px)
        val budget = Budget()
        if (!safe(res, app.icon, density, px, 0, budget)) return null
        val icon = res.getDrawableForDensity(app.icon, density, null) ?: return null
        val out = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        icon.setBounds(0, 0, px, px)
        icon.draw(Canvas(out))
        return out
    }

    private class Budget(var resources: Int = 0)

    /** Walks [id] and everything it references; false as soon as anything is too large, unreadable or too deep. */
    private fun safe(res: Resources, id: Int, density: Int, px: Int, depth: Int, budget: Budget): Boolean {
        if (depth > IconGuard.MAX_DEPTH || ++budget.resources > IconGuard.MAX_RESOURCES) return false
        val v = TypedValue()
        try {
            res.getValueForDensity(id, density, v, true)
        } catch (_: Resources.NotFoundException) {
            return false
        }
        if (v.type != TypedValue.TYPE_STRING) return true // colours and other inline values
        val file = v.string?.toString() ?: return true
        return if (file.endsWith(".xml")) {
            safeXml(res, v.assetCookie, file, density, px, depth, budget)
        } else {
            safeBitmap(res, v.assetCookie, file, v.density, px)
        }
    }

    private fun safeXml(res: Resources, cookie: Int, file: String, density: Int, px: Int, depth: Int, budget: Budget): Boolean {
        val parser = try { res.assets.openXmlResourceParser(cookie, file) } catch (_: Exception) { return false }
        parser.use { p ->
            var events = 0
            while (true) {
                val event = p.next()
                if (event == XmlPullParser.END_DOCUMENT) return true
                if (++events > MAX_XML_EVENTS) return false
                if (event != XmlPullParser.START_TAG) continue
                for (i in 0 until p.attributeCount) {
                    val ref = p.getAttributeResourceValue(i, 0)
                    if (ref != 0 && !safe(res, ref, density, px, depth + 1, budget)) return false
                }
            }
        }
    }

    /** Reads only the image header (bounds-only decode, no pixels) and applies [IconGuard.fits]. */
    private fun safeBitmap(res: Resources, cookie: Int, file: String, resDensity: Int, px: Int): Boolean {
        // Image entries are stored uncompressed by the build tools; a compressed one cannot be
        // opened as a descriptor, so it gets no preview.
        val afd = try { res.assets.openNonAssetFd(cookie, file) } catch (_: Exception) { return false }
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            afd.createInputStream().use { BitmapFactory.decodeStream(it, null, opts) }
        } catch (_: Exception) {
            return false
        } finally {
            try { afd.close() } catch (_: Exception) { }
        }
        return IconGuard.fits(opts.outWidth, opts.outHeight, resDensity, px)
    }

    private const val MAX_XML_EVENTS = 10_000
}
