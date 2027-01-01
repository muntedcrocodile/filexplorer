// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import android.content.res.XmlResourceParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.lang.reflect.Proxy

class IconGuardTest {
    @Test fun densityTracksPxWithinLdpiToXxxhdpi() {
        assertEquals(320, IconGuard.density(96)) // 48 dp at xhdpi = 96 px
        assertEquals(480, IconGuard.density(144))
        assertEquals(640, IconGuard.density(192))
        assertEquals(640, IconGuard.density(256)) // capped at xxxhdpi
        assertEquals(120, IconGuard.density(1)) // floored at ldpi
        assertEquals(640, IconGuard.density(Int.MAX_VALUE))
        assertThrows(IllegalArgumentException::class.java) { IconGuard.density(0) }
    }

    @Test fun budgetHasAFloorAndGrowsWithPx() {
        assertEquals(IconGuard.PIXEL_FLOOR, IconGuard.budget(48))
        assertEquals(IconGuard.PIXEL_FLOOR, IconGuard.budget(256))
        assertEquals(Sampling.pixelBudget(512), IconGuard.budget(512))
    }

    /** A PNG of [chunks], each with 5 bytes of data and a checksum nobody checks. */
    private fun png(vararg chunks: String): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).run {
            write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            for (type in chunks) {
                writeInt(5)
                writeBytes(type)
                writeBytes("gdAT!") // in the data, so not a chunk type
                writeInt(0)
            }
        }
        return bytes.toByteArray()
    }

    @Test fun aGainMapInAPngIsFound() {
        assertFalse(IconGuard.hasGainMap(png("IHDR", "IDAT", "IDAT", "IEND").inputStream()))
        assertTrue(IconGuard.hasGainMap(png("IHDR", "gmAP", "gdAT", "IDAT", "IEND").inputStream()))
        assertTrue(IconGuard.hasGainMap(png("IHDR", "IDAT", "gdAT", "IEND").inputStream()))
    }

    @Test fun aPngThatCannotBeReadToItsEndIsAnError() {
        val whole = png("IHDR", "IDAT", "IEND")
        val noEnd = png("IHDR", "IDAT")
        val negativeLength = png("IHDR").also { it[8] = -1 }
        val endless = png(*Array(IconGuard.MAX_PNG_CHUNKS + 1) { "IDAT" })
        for (bad in listOf(ByteArray(0), whole.copyOf(20), noEnd, whole.drop(1).toByteArray(), negativeLength, endless)) {
            assertThrows(IOException::class.java) { IconGuard.hasGainMap(bad.inputStream()) }
        }
    }
}

/** The start of element [name], or any other event when that is null. [isEnd] marks the end of an element. */
private data class IconEvent(val name: String?, val attributes: List<IconAttribute> = emptyList(), val isEnd: Boolean = false)

/** [reference] is the resource an attribute points at, or 0. [isDrawable]: it is `android:drawable`. */
private data class IconAttribute(val reference: Int, val isDrawable: Boolean = false, val isNumber: Boolean = false)

/** The platform's parser over [events]; asking it for anything that the walk should not need is an error. */
private fun parser(events: List<IconEvent>, onClose: () -> Unit): XmlResourceParser {
    var at = -1
    return Proxy.newProxyInstance(IconEvent::class.java.classLoader, arrayOf(XmlResourceParser::class.java)) { _, method, args ->
        fun attribute() = events[at].attributes[args[0] as Int]
        when (method.name) {
            "next" -> when (val event = events.getOrNull(++at)) {
                null -> XmlPullParser.END_DOCUMENT
                else -> if (event.name != null) XmlPullParser.START_TAG else if (event.isEnd) XmlPullParser.END_TAG else XmlPullParser.TEXT
            }
            "getName" -> events[at].name
            "getAttributeCount" -> events[at].attributes.size
            "getAttributeResourceValue" -> attribute().reference
            "getAttributeNameResource" -> if (attribute().isDrawable) android.R.attr.drawable else 0
            "getAttributeIntValue" -> if (attribute().isNumber) 7 else args[1]
            "close" -> onClose()
            else -> error(method.name)
        }
    } as XmlResourceParser
}

/** The walk over an icon's resources, with the package behind [IconResources] faked. */
class IconWalkTest {
    private class FakeIcons : IconResources {
        private val values = mutableMapOf<Int, IconValue>()
        private val xmls = mutableMapOf<String, List<IconEvent>>()
        private val bitmaps = mutableMapOf<String, IconBitmap>()
        var measured = 0
        var closed = 0

        fun color(id: Int) { values[id] = IconValue.Inline }
        fun bitmap(id: Int, width: Int, height: Int, type: String? = "image/png", hasGainMap: Boolean = false) {
            file(id, "res/$id.png")
            bitmaps["res/$id.png"] = IconBitmap(width, height, type, hasGainMap)
        }
        fun xml(id: Int, vararg events: IconEvent) { file(id, "res/$id.xml"); xmls["res/$id.xml"] = events.toList() }
        /** A file with root element [root] and one `<item>` for each of [children]. */
        fun xmlOf(id: Int, vararg children: Int, root: String = "layer-list") =
            xml(id, IconEvent(root), *children.map { item(IconAttribute(it, isDrawable = true)) }.toTypedArray())
        fun item(vararg attributes: IconAttribute) = IconEvent("item", attributes.toList())
        fun file(id: Int, path: String) { values[id] = IconValue.File(1, path) }

        override fun resolve(id: Int) = values[id]
        override fun xml(file: IconValue.File) = xmls[file.path]?.let { parser(it) { closed++ } }
        override fun bitmap(file: IconValue.File): IconBitmap? { measured++; return bitmaps[file.path] }
    }

    private val icons = FakeIcons()
    private fun safe(id: Int, px: Int = 96) = IconWalk(icons, IconGuard.budget(px)).safe(id)

    @Test fun ordinaryIconsPass() {
        icons.bitmap(1, 192, 192) // legacy xxxhdpi launcher icon
        icons.bitmap(2, 512, 512) // nodpi store-size icon
        icons.bitmap(10, 432, 432)
        icons.bitmap(11, 432, 432)
        icons.bitmap(12, 432, 432)
        icons.xmlOf(3, 10, 11, 12, root = "adaptive-icon") // adaptive icon with three xxxhdpi bitmap layers
        icons.color(20)
        icons.xml(21, IconEvent("vector", listOf(IconAttribute(0))),
            IconEvent("path", listOf(IconAttribute(20), IconAttribute(0))), IconEvent(null)) // vector with a colour reference
        icons.xmlOf(4, 20, 21)
        for (px in listOf(48, 96, 256, 512)) for (id in 1..4) assertTrue("icon $id at $px", safe(id, px))
    }

    @Test fun aHugeBitmapIsRefused() {
        icons.bitmap(1, 30_000, 30_000)
        icons.bitmap(2, 4, 4_000_000) // extreme strip
        icons.bitmap(3, Int.MAX_VALUE, Int.MAX_VALUE) // no overflow
        for (id in 1..3) assertFalse(safe(id))
    }

    @Test fun theBudgetIsForAllBitmapsTogether() {
        // A hostile icon: 31 layers that each pass on their own.
        val layers = (100 until 131).toList().toIntArray()
        for (id in layers) icons.bitmap(id, 512, 512)
        icons.xmlOf(1, *layers)
        assertFalse(safe(1))
        assertEquals(3, icons.measured) // stopped at the first layer over the total
        // Spread over nested files the total still counts.
        icons.xmlOf(2, 100)
        icons.xmlOf(3, 101)
        icons.xmlOf(4, 102)
        icons.xmlOf(5, 2, 3, 4)
        assertFalse(safe(5))
        icons.xmlOf(6, 2, 3)
        assertTrue(safe(6))
    }

    @Test fun theTotalIsInclusive() {
        icons.bitmap(1, 432, 432 * 3)
        icons.bitmap(2, 1, 1)
        icons.xmlOf(3, 1, 2)
        assertTrue(safe(1))
        assertFalse(safe(3))
    }

    @Test fun nestedReferencesAreFollowedToTheDepthCap() {
        icons.bitmap(100, 30_000, 30_000)
        icons.xmlOf(1, 100)
        icons.xmlOf(2, 1) // <selector> or <inset> around a file around the bitmap
        assertFalse(safe(2))
        assertEquals(1, icons.measured)
        // A chain of files ending in a colour: depth 0..MAX_DEPTH passes, one more does not.
        icons.color(200)
        for (d in 1..IconGuard.MAX_DEPTH + 1) icons.xmlOf(200 + d, 199 + d)
        assertTrue(safe(200 + IconGuard.MAX_DEPTH))
        assertFalse(safe(201 + IconGuard.MAX_DEPTH))
        icons.xmlOf(300, 300) // refers to itself
        assertFalse(safe(300))
    }

    @Test fun theNumberOfResourcesIsCapped() {
        icons.color(1)
        icons.xmlOf(2, *IntArray(IconGuard.MAX_RESOURCES - 1) { 1 })
        icons.xmlOf(3, *IntArray(IconGuard.MAX_RESOURCES) { 1 })
        assertTrue(safe(2)) // the file itself counts too
        assertFalse(safe(3))
    }

    @Test fun theNumberOfXmlEventsIsCapped() {
        icons.xml(1, *Array(IconGuard.MAX_XML_EVENTS) { IconEvent(null) })
        icons.xml(2, *Array(IconGuard.MAX_XML_EVENTS + 1) { IconEvent(null) })
        assertTrue(safe(1))
        assertFalse(safe(2))
    }

    @Test fun theNestingOfElementsInOneFileIsCapped() {
        val max = IconGuard.MAX_NESTING
        val end = IconEvent(null, isEnd = true)
        fun nested(levels: Int) = List(levels) { IconEvent("inset") } + List(levels) { end }
        icons.xml(1, *nested(max).toTypedArray())
        icons.xml(2, *nested(max + 1).toTypedArray())
        // Elements beside each other are not nested.
        icons.xml(3, IconEvent("layer-list"), *List(max * 2) { listOf(IconEvent("item"), end) }.flatten().toTypedArray(), end)
        assertTrue(safe(1))
        assertFalse(safe(2))
        assertTrue(safe(3))
    }

    @Test fun missingOrUnreadableResourcesAreRefused() {
        assertFalse(safe(1)) // does not resolve
        icons.file(2, "res/compressed.png")
        assertFalse(safe(2))
        icons.file(3, "res/broken.xml")
        assertFalse(safe(3))
        icons.bitmap(4, -1, -1) // not an image
        icons.bitmap(5, 0, 100)
        assertFalse(safe(4))
        assertFalse(safe(5))
    }

    @Test fun aDrawableGivenAsALiteralPathIsRefused() {
        icons.xml(1, icons.item(IconAttribute(0, isDrawable = true))) // android:drawable="res/big.png" as a string
        assertFalse(safe(1))
        icons.xml(2, icons.item(IconAttribute(0, isDrawable = true, isNumber = true))) // android:drawable="#ff0000"
        assertTrue(safe(2))
    }

    @Test fun bitmapTypesThatCanHideASecondImageAreRefused() {
        for (type in listOf("image/png", "image/webp", "image/gif")) {
            icons.bitmap(1, 192, 192, type)
            assertTrue(type, safe(1))
        }
        for (type in listOf("image/jpeg", "image/heif", "image/heic", "image/avif", "image/x-adobe-dng", null)) {
            icons.bitmap(1, 192, 192, type) // still called .png
            assertFalse("$type", safe(1))
            icons.xmlOf(2, 1, root = "adaptive-icon")
            assertFalse("$type in a layer", safe(2))
        }
        icons.bitmap(1, 192, 192, "image/png", hasGainMap = true)
        assertFalse(safe(1))
    }

    @Test fun anAdaptiveIconIsOnlyAllowedAsTheIconsOwnRoot() {
        icons.color(100)
        icons.xmlOf(1, 100, root = "adaptive-icon")
        assertTrue(safe(1))
        // Inline inside another drawable, whose insets could enlarge it, also below an adaptive root.
        icons.xml(2, IconEvent("inset"), IconEvent("adaptive-icon"))
        icons.xml(3, IconEvent("adaptive-icon"), IconEvent("background"), IconEvent("inset"), IconEvent("adaptive-icon"))
        assertFalse(safe(2))
        assertFalse(safe(3))
        // A root of its own file, reached by reference from another drawable or from a layer.
        icons.xml(4, IconEvent("inset", listOf(IconAttribute(1, isDrawable = true))))
        icons.xmlOf(5, 1, root = "adaptive-icon")
        icons.xmlOf(6, 4)
        for (id in 4..6) assertFalse("icon $id", safe(id))
        // Events before the root element do not make it nested.
        icons.xml(7, IconEvent(null), IconEvent("adaptive-icon"), IconEvent(null))
        assertTrue(safe(7))
    }

    @Test fun theNumberOfVectorsIsCappedAcrossTheWholeIcon() {
        val max = IconGuard.MAX_VECTORS
        icons.xml(1, *Array(max) { IconEvent("vector") }) // inline in one file
        icons.xml(2, *Array(max + 1) { IconEvent("vector") })
        assertTrue(safe(1))
        assertFalse(safe(2))
        // One file referenced again and again makes a new drawable each time.
        icons.xml(10, IconEvent("vector"))
        icons.xmlOf(3, *IntArray(max) { 10 })
        icons.xmlOf(4, *IntArray(max + 1) { 10 })
        assertTrue(safe(3))
        assertFalse(safe(4))
    }

    /** `<drawable class="adaptive-icon">` inflates as an adaptive icon. */
    @Test fun aDrawableElementNamingItsClassIsRefused() {
        icons.xml(1, IconEvent("drawable"))
        icons.xml(2, IconEvent("inset"), IconEvent("drawable"))
        icons.xml(3, IconEvent("android.graphics.drawable.VectorDrawable"))
        icons.xml(4, IconEvent("layer-list"), IconEvent("item"), IconEvent("android.graphics.drawable.VectorDrawable"))
        for (id in 1..4) assertFalse("icon $id", safe(id))
    }

    @Test fun everyXmlFileIsClosed() {
        icons.bitmap(100, 30_000, 30_000)
        icons.color(101)
        icons.xmlOf(1, 100)
        icons.xmlOf(2, 101, 1)
        assertFalse(safe(2))
        assertEquals(2, icons.closed)
    }
}
