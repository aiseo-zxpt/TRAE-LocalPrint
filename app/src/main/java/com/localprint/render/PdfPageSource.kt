package com.localprint.render

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.localprint.core.FitMode
import com.localprint.core.Frame
import kotlin.math.max
import kotlin.math.min

/**
 * Renders the pages of a PDF file through the platform PdfRenderer.
 *
 * Besides "fit to page" the source honours the same placement options as
 * images ([fit] and [rotate]), so PDF/Word pages can be cropped, stretched or
 * rotated per item exactly like a photo.
 */
class PdfPageSource(
    private val pfd: ParcelFileDescriptor,
    private val fit: FitMode = FitMode.FIT,
    private val rotateDeg: Int = 0
) : PageSource {

    private val renderer = PdfRenderer(pfd)

    private var pageIndex = -1
    private var page: PdfRenderer.Page? = null
    private var closed = false

    private val rot: Int get() = ((rotateDeg % 360) + 360) % 360

    override val pageCount: Int get() = renderer.pageCount

    @Synchronized
    private fun page(index: Int): PdfRenderer.Page {
        if (pageIndex != index) {
            page?.close()
            val p = renderer.openPage(index)
            page = p
            pageIndex = index
        }
        return page!!
    }

    @Synchronized
    override fun aspect(index: Int): Float {
        val p = page(index)
        if (p.height <= 0) return 0.707f
        val a = p.width.toFloat() / p.height.toFloat()
        // 原始页方向；用户 rotateDeg 只作用于纸内内容，不能反向改变纸张。
        return a
    }

    @Synchronized
    override fun renderTile(index: Int, dest: Bitmap, frame: Frame, left: Int, top: Int, scale: Float) {
        val p = page(index)
        val pw = p.width.toFloat().coerceAtLeast(1f)
        val ph = p.height.toFloat().coerceAtLeast(1f)

        val rw = frame.rasterW.toFloat()
        val rh = frame.rasterH.toFloat()
        val totalRot = ((rot + frame.contentRotateDeg) % 360 + 360) % 360
        val totalSwap = totalRot == 90 || totalRot == 270
        val physW = rw / frame.dpiX
        val physH = rh / frame.dpiY
        val effW = if (totalSwap) ph else pw
        val effH = if (totalSwap) pw else ph
        val k = scale.coerceIn(0.1f, 5f)

        // Outside the page (fit / fill / stretch margins) must be paper white,
        // otherwise the transparent pixels turn black once sharpened.
        dest.eraseColor(0xFFFFFFFF.toInt())

        // Page-axis pixel scales. When the page is turned by 90/270 degrees its
        // x axis lands on the vertical raster axis, which may sample at a
        // different dpi (1200x600), so dpiX / dpiY swap as well.
        val sxPage: Float
        val syPage: Float
        when (fit) {
            FitMode.FIT -> {
                val s = min(physW / effW, physH / effH) * k
                sxPage = s * (if (totalSwap) frame.dpiY else frame.dpiX)
                syPage = s * (if (totalSwap) frame.dpiX else frame.dpiY)
            }
            FitMode.FILL -> {
                val s = max(physW / effW, physH / effH) * k
                sxPage = s * (if (totalSwap) frame.dpiY else frame.dpiX)
                syPage = s * (if (totalSwap) frame.dpiX else frame.dpiY)
            }
            FitMode.STRETCH -> {
                if (totalSwap) {
                    sxPage = rh / pw * k
                    syPage = rw / ph * k
                } else {
                    sxPage = rw / pw * k
                    syPage = rh / ph * k
                }
            }
        }

        // Centre the (rotated) page inside the raster, then shift into the
        // tile's local coordinates.
        val m = Matrix()
        m.postTranslate(-pw / 2f, -ph / 2f)
        m.postScale(sxPage, syPage)
        m.postRotate(totalRot.toFloat())
        m.postTranslate(rw / 2f - left, rh / 2f - top)
        p.render(dest, null, m, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        runCatching { page?.close() }
        page = null
        pageIndex = -1
        runCatching { renderer.close() }
        runCatching { pfd.close() }
    }
}
