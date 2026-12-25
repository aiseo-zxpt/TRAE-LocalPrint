package com.localprint.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.RectF
import com.localprint.core.Frame
import com.localprint.core.SheetLayout
import com.localprint.core.Zjs
import kotlin.math.min

/** 拼版中的一格：某个数据源的某一页，附带该页缩放与栅格锐化强度（图片传 0）。 */
data class SheetCellPage(
    val source: PageSource,
    val index: Int,
    val scale: Float,
    val sharpen: Int,
    /** 条目内部横/竖产生的 0°/90° 偏转；用户手动旋转已在 source 内。 */
    val contentBias: Int = 0
)

/**
 * N-up 拼版渲染：把一张纸的若干格合成到目标位图的任意区域。
 *
 * 打印（PrintEngine 分条带）与首页预览（PreviewPanel 整纸）共用本类，
 * 两边只栅格分辨率不同，格子几何都来自 [SheetLayout]，保证预览即出纸。
 */
class SheetComposer(
    private val frame: Frame,
    private val nUp: Int,
    private val landscape: Boolean,
    private val columnFirst: Boolean,
    /** 调用方单次渲染块的最大高度：打印为条带高，预览为整纸高。 */
    maxBandHeight: Int
) {
    private val cells: List<SheetLayout.Cell> =
        (0 until SheetLayout.normalize(nUp)).map { slot ->
            SheetLayout.slotCell(nUp, landscape, columnFirst, slot, frame.rasterW, frame.rasterH)
        }

    private val scratchW = cells.maxOf { it.width }.coerceAtLeast(1)
    private val scratchH = min(maxBandHeight, cells.maxOf { it.height }).coerceAtLeast(1)
    private var scratch: Bitmap? = null
    private var scratchPixels: IntArray? = null

    /**
     * 将 [pages]（按版序，不足 nUp 时后面留空白）合成到 dest；
     * dest 的 (0,0) 对应整纸栅格的 ([left],[top])。
     */
    fun renderBand(pages: List<SheetCellPage>, dest: Bitmap, left: Int, top: Int) {
        val canvas = Canvas(dest)
        val bandBottom = top + dest.height
        pages.forEachIndexed { slot, page ->
            if (slot >= cells.size) return@forEachIndexed
            val c = cells[slot]
            val y0 = maxOf(c.top, top)
            val y1 = minOf(c.top + c.height, bandBottom)
            if (y1 <= y0) return@forEachIndexed
            val rows = y1 - y0
            val cellFrame = Frame(
                c.width, c.height, frame.dpiX, frame.dpiY,
                (SheetLayout.contentRotate(landscape) + page.contentBias) % 360
            )
            val buf = buffer()
            page.source.renderTile(page.index, buf, cellFrame, 0, y0 - c.top, page.scale)
            if (page.sharpen > 0) sharpen(buf, c.width, rows, page.sharpen)
            val dx = (c.left - left).toFloat()
            val dy = (y0 - top).toFloat()
            canvas.drawBitmap(
                buf,
                Rect(0, 0, c.width, rows),
                RectF(dx, dy, dx + c.width, dy + rows),
                null
            )
        }
    }

    private fun buffer(): Bitmap {
        var s = scratch
        if (s == null || s.isRecycled) {
            s = Bitmap.createBitmap(scratchW, scratchH, Bitmap.Config.ARGB_8888)
            scratch = s
        }
        return s
    }

    private fun sharpen(buf: Bitmap, width: Int, rows: Int, level: Int) {
        var px = scratchPixels
        if (px == null || px.size < width * rows) {
            px = IntArray(width * rows)
            scratchPixels = px
        }
        buf.getPixels(px, 0, width, 0, 0, width, rows)
        // 拼版里的文档格与单页 encodePage 保持同一套增强：色阶去灰底 + 锐化。
        ImageLoader.applyDocumentLevels(px, width * rows, level)
        Zjs.nativeSharpen(px, width, rows, level)
        buf.setPixels(px, 0, width, 0, 0, width, rows)
    }

    fun close() {
        scratch?.let { if (!it.isRecycled) it.recycle() }
        scratch = null
        scratchPixels = null
    }
}
