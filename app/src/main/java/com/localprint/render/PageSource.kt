package com.localprint.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import com.localprint.core.FitMode
import com.localprint.core.Frame
import java.io.Closeable
import kotlin.math.max
import kotlin.math.min

/**
 * A paginated document that can be rasterised band by band.
 *
 * Implementations draw straight into a small tile bitmap whose pixel
 * (0,0) corresponds to raster dot ([left], [top]) of the page, which keeps
 * peak memory low even at 1200×600 dpi.
 */
interface PageSource : Closeable {
    val pageCount: Int

    /** width / height of the given page, used to pick portrait vs landscape. */
    fun aspect(index: Int): Float

    /**
     * [scale] multiplies the fitted content around the centre of the sheet:
     * 1 = fitted, >1 enlarges (edges are cropped), <1 shrinks.
     */
    fun renderTile(index: Int, dest: Bitmap, frame: Frame, left: Int, top: Int, scale: Float = 1f)
}

/** A single still image (JPG/PNG/...) placed on the sheet. */
class BitmapPageSource(
    private val bitmap: Bitmap,
    private val fit: FitMode,
    private val rotateDeg: Int
) : PageSource {

    override val pageCount: Int = 1

    override fun aspect(index: Int): Float {
        val r = ((rotateDeg % 360) + 360) % 360
        return if (r == 90 || r == 270) {
            bitmap.height.toFloat() / bitmap.width
        } else {
            bitmap.width.toFloat() / bitmap.height
        }
    }

    override fun renderTile(index: Int, dest: Bitmap, frame: Frame, left: Int, top: Int, scale: Float) {
        val canvas = Canvas(dest)
        canvas.drawColor(Color.WHITE)

        val rot = ((rotateDeg + frame.contentRotateDeg) % 360 + 360) % 360
        val bw = bitmap.width.toFloat()
        val bh = bitmap.height.toFloat()
        val swap = rot == 90 || rot == 270
        val effW = if (swap) bh else bw
        val effH = if (swap) bw else bh

        val rw = frame.rasterW.toFloat()
        val rh = frame.rasterH.toFloat()

        // The 1200x600 raster has twice as many horizontal samples per inch as
        // vertical ones, so fitting must be done in physical units and then
        // converted back to pixels - otherwise the content is squeezed.
        val physW = rw / frame.dpiX
        val physH = rh / frame.dpiY

        val pxX: Float
        val pxY: Float
        when (fit) {
            FitMode.FIT -> {
                val s = min(physW / effW, physH / effH)
                pxX = s * frame.dpiX
                pxY = s * frame.dpiY
            }
            FitMode.FILL -> {
                val s = max(physW / effW, physH / effH)
                pxX = s * frame.dpiX
                pxY = s * frame.dpiY
            }
            FitMode.STRETCH -> {
                pxX = rw / effW
                pxY = rh / effH
            }
        }
        val k = scale.coerceIn(0.1f, 5f)

        // After a 90/270 rotation the image width runs along the raster's
        // vertical axis, so the per-axis scales have to be swapped.
        val sx = if (swap) pxY else pxX
        val sy = if (swap) pxX else pxY

        canvas.save()
        canvas.translate(-left.toFloat(), -top.toFloat())
        canvas.translate(rw / 2f, rh / 2f)
        canvas.rotate(rot.toFloat())
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            isFilterBitmap = true
            isDither = true
        }
        canvas.drawBitmap(
            bitmap,
            null,
            RectF(
                -bw * sx * k / 2f, -bh * sy * k / 2f,
                bw * sx * k / 2f, bh * sy * k / 2f
            ),
            paint
        )
        canvas.restore()
    }

    override fun close() {
        if (!bitmap.isRecycled) bitmap.recycle()
    }
}
