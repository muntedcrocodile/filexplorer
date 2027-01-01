// SPDX-License-Identifier: AGPL-3.0-or-later
package dev.muntedcrocodile.filexplorer.thumbs.sources

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.os.ParcelFileDescriptor
import androidx.compose.ui.graphics.toArgb
import dev.muntedcrocodile.filexplorer.ui.Fx
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

/**
 * Platform decoders behind one seam so the sources' selection and bounds logic is JVM-testable.
 * Every decoder takes an already-opened, already-verified descriptor and never re-opens by path.
 * Return null for "no preview after all"; throw for a failed decode.
 */
interface ThumbDecoders {
    fun image(fd: FileDescriptor, px: Int): Bitmap?
    fun video(fd: FileDescriptor, px: Int): Bitmap?
    fun audioArt(fd: FileDescriptor, px: Int): Bitmap?
    fun pdf(fd: FileDescriptor, px: Int): Bitmap?
    fun apkIcon(fd: FileDescriptor, px: Int): Bitmap?

    /** Renders text-head lines as a [px] × [px] tile. */
    fun textTile(lines: List<String>, px: Int): Bitmap

    /** A tile of the text that starts with [head], or null when it is binary or blank. */
    fun textHead(head: ByteArray, px: Int): Bitmap? =
        TextHead.lines(head).takeUnless { lines -> lines.all { it.isBlank() } }?.let { textTile(it, px) }

    /** Bounds an already-decoded bitmap (e.g. a provider thumbnail) per [Sampling.plan]. */
    fun fit(bitmap: Bitmap, px: Int): Bitmap

    /** Dispatches a media / document kind (everything but [ThumbKind.TEXT]) to its decoder. */
    fun decode(kind: ThumbKind, fd: FileDescriptor, px: Int): Bitmap? = when (kind) {
        ThumbKind.IMAGE -> image(fd, px)
        ThumbKind.VIDEO -> video(fd, px)
        ThumbKind.AUDIO -> audioArt(fd, px)
        ThumbKind.PDF -> pdf(fd, px)
        ThumbKind.APK -> apkIcon(fd, px)
        ThumbKind.TEXT -> throw IllegalArgumentException("Text heads are read, not decoded")
    }
}

/** Android implementation of [ThumbDecoders]. */
class AndroidThumbDecoders(context: Context) : ThumbDecoders {
    private val pm: PackageManager = context.applicationContext.packageManager

    override fun image(fd: FileDescriptor, px: Int): Bitmap = Sampling.decode(fd, px)

    override fun video(fd: FileDescriptor, px: Int): Bitmap? = videoFrame(px) { it.setDataSource(fd) }

    override fun audioArt(fd: FileDescriptor, px: Int): Bitmap? = withRetriever({ it.setDataSource(fd) }) { r ->
        // The retriever extracts the picture whole; refuse to decode an absurd one.
        r.embeddedPicture?.takeIf { it.size <= MAX_EMBEDDED_PICTURE_BYTES }?.let { Sampling.decode(ByteBuffer.wrap(it), px) }
    }

    override fun pdf(fd: FileDescriptor, px: Int): Bitmap? {
        // PdfRenderer owns and closes its descriptor once constructed: hand it a dup, and close
        // the dup ourselves if construction fails (encrypted or corrupt PDF).
        val dup = ParcelFileDescriptor.dup(fd)
        val opened = try {
            closingOnFailure(dup) { PdfRenderer(dup) }
        } catch (_: SecurityException) {
            return null // password-protected: no preview, not a failure
        }
        opened.use { renderer ->
            if (renderer.pageCount < 1) return null
            renderer.openPage(0).use { page ->
                if (page.width <= 0 || page.height <= 0) return null
                val p = Sampling.plan(page.width, page.height, px, allowUpscale = true)
                val out = Bitmap.createBitmap(p.cropWidth, p.cropHeight, Bitmap.Config.ARGB_8888)
                out.eraseColor(Color.WHITE) // pages are transparent where nothing is drawn
                val m = Matrix().apply {
                    postScale(p.scaledWidth / page.width.toFloat(), p.scaledHeight / page.height.toFloat())
                    postTranslate(-p.cropLeft.toFloat(), -p.cropTop.toFloat())
                }
                page.render(out, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                return toOpaque565(out)
            }
        }
    }

    /**
     * Package-manager parsing needs a path, so it gets this process's magic link to the already
     * verified descriptor (`/proc/self/fd/N`): the file cannot be swapped for a FIFO, device or
     * symlink between the check and the parse. Icons keep alpha and are size-guarded ([IconGuard]).
     *
     * The platform caches an APK's resources process-wide by that path and reuses them while the
     * modification time matches. Descriptor numbers are reused at once, so each decode spells the
     * link differently ([fdLink]); otherwise an APK could get the icon of an earlier one.
     */
    override fun apkIcon(fd: FileDescriptor, px: Int): Bitmap? {
        ParcelFileDescriptor.dup(fd).use { pfd ->
            val path = fdLink(pfd.fd, apkLinks.getAndIncrement())
            val info = pm.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(0)) ?: return null
            val app = info.applicationInfo ?: return null
            app.sourceDir = path
            app.publicSourceDir = path
            // Not app.loadIcon(pm): that decodes the icon's bitmaps at full size. ApkIcons
            // header-checks every referenced bitmap first and inflates at a px-derived density.
            return ApkIcons.load(pm, app, px)
        }
    }

    override fun textTile(lines: List<String>, px: Int): Bitmap = renderTextTile(lines, px)

    override fun fit(bitmap: Bitmap, px: Int): Bitmap = Sampling.fit(bitmap, px)

    private fun toOpaque565(argb: Bitmap): Bitmap {
        val small = argb.copy(Bitmap.Config.RGB_565, false) ?: return argb
        argb.recycle()
        return small
    }

    companion object {
        /** A representative frame of the video that [open] attaches, or null when there is none to show. */
        inline fun videoFrame(px: Int, open: (MediaMetadataRetriever) -> Unit): Bitmap? = withRetriever(open) { r ->
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
            val box = videoBox(w, h, px)
            val params = MediaMetadataRetriever.BitmapParams().apply { preferredConfig = Bitmap.Config.RGB_565 }
            r.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, box, box, params)?.let { Sampling.fit(it, px) }
        }

        inline fun <T> withRetriever(open: (MediaMetadataRetriever) -> Unit, block: (MediaMetadataRetriever) -> T): T {
            val r = MediaMetadataRetriever()
            try {
                open(r)
                return block(r)
            } finally {
                runCatching { r.release() }
            }
        }

        /**
         * Bounding square for `getScaledFrameAtTime`. The planned longer edge, so the frame fits
         * whichever way it is rotated, but never more than sqrt([Sampling.pixelBudget]): the
         * container's width and height can lie about the real (bitstream) frame, and any
         * aspect-preserving fit into box × box has area ≤ box² ≤ budget whatever the frame is.
         */
        fun videoBox(width: Int?, height: Int?, px: Int): Int {
            val planned = if (width != null && height != null && width > 0 && height > 0) {
                Sampling.plan(width, height, px).let { max(it.scaledWidth, it.scaledHeight) }
            } else {
                px * 2
            }
            return min(planned, isqrt(Sampling.pixelBudget(px)))
        }

        private fun isqrt(n: Long): Int {
            var r = kotlin.math.sqrt(n.toDouble()).toLong()
            while (r * r > n) r--
            while ((r + 1) * (r + 1) <= n) r++
            return r.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }

        /** Shared by every instance, as the platform's cache is. */
        private val apkLinks = AtomicInteger()

        private const val LINK_BITS = 12

        /**
         * A path to this process's descriptor [fd], different for each of 2^[LINK_BITS] successive
         * [serial]s. Every bit adds a step that stays in the same folder, as text that
         * `java.io.File` keeps (it would collapse a repeated slash). The count is bounded, so the
         * cache keys left behind are too.
         */
        fun fdLink(fd: Int, serial: Int): String = buildString {
            append("/proc/self/fd/")
            for (bit in 0 until LINK_BITS) append(if (((serial ushr bit) and 1) == 0) "./" else "../fd/")
            append(fd)
        }

        /** Embedded cover art larger than this is not decoded. */
        const val MAX_EMBEDDED_PICTURE_BYTES = 16 * 1024 * 1024

        /** Monospace text tile on the Ledger panel. */
        fun renderTextTile(lines: List<String>, px: Int): Bitmap {
            val out = Bitmap.createBitmap(px, px, Bitmap.Config.RGB_565)
            val canvas = Canvas(out)
            canvas.drawColor(Fx.bg.toArgb())
            val margin = px * 0.06f
            val lineHeight = px * 0.076f
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.MONOSPACE
                textSize = px * 0.062f
                color = Fx.fg.toArgb()
                alpha = 0xD9
            }
            canvas.clipRect(margin, 0f, px - margin, px.toFloat())
            var baseline = margin - paint.ascent()
            for (line in lines) {
                if (baseline > px) break
                canvas.drawText(line, margin, baseline, paint)
                baseline += lineHeight
            }
            return out
        }
    }
}

/** Runs [make], which takes ownership of [resource] on success; closes [resource] if [make] throws. */
internal inline fun <T> closingOnFailure(resource: java.io.Closeable, make: () -> T): T = try {
    make()
} catch (t: Throwable) {
    try { resource.close() } catch (suppressed: Exception) { t.addSuppressed(suppressed) }
    throw t
}
