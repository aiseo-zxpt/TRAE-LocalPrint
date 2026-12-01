package com.localprint.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import com.localprint.core.Frame
import com.localprint.core.SheetLayout
import kotlin.math.max
import kotlin.math.roundToInt

/** 整纸位图及页面格子在最终显示位图中的坐标，供两个预览共用高亮和命中测试。 */
data class SheetPreview(val bitmap: Bitmap, val cells: List<RectF>)

/** 首页与选项弹窗共用的整纸预览；打印仍使用同一个 SheetComposer，仅分辨率不同。 */
object SheetPreviewRenderer {
    private val selectionColor = Color.rgb(0, 174, 239)

    fun render(
        paperFrame: Frame,
        nUp: Int,
        landscape: Boolean,
        columnFirst: Boolean,
        pages: List<SheetCellPage>,
        previewWidth: Int = 600,
        highlightedSlots: Set<Int> = emptySet()
    ): SheetPreview {
        // SheetComposer 与打印一样输出纸型的纵向栅格。
        val physicalW = paperFrame.rasterW.toFloat() / paperFrame.dpiX
        val physicalH = paperFrame.rasterH.toFloat() / paperFrame.dpiY
        val pw = previewWidth
        val ph = max(64, (pw * physicalH / physicalW).roundToInt())
        val frame = Frame(pw, ph, paperFrame.dpiY, paperFrame.dpiY, 0)
        val composer = SheetComposer(frame, nUp, landscape, columnFirst, ph)
        val base = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
        try {
            base.eraseColor(Color.WHITE)
            composer.renderBand(pages, base, 0, 0)
        } finally {
            composer.close()
        }
        val output = if (landscape) {
            // 打印数据是纵向栅格；屏幕要旋回用户选择的横向整纸。
            val matrix = Matrix().apply { postRotate(-90f) }
            val rotated = Bitmap.createBitmap(base, 0, 0, pw, ph, matrix, true)
            if (rotated !== base) base.recycle()
            rotated
        } else {
            base
        }
        val cells = pages.indices.map { slot ->
            SheetLayout.previewCell(nUp, landscape, columnFirst, slot, pw, ph).let {
                RectF(
                    it.left.toFloat(), it.top.toFloat(),
                    (it.left + it.width).toFloat(), (it.top + it.height).toFloat()
                )
            }
        }
        for (slot in highlightedSlots) {
            cells.getOrNull(slot)?.let { drawSelection(output, it) }
        }
        return SheetPreview(output, cells)
    }

    fun drawSheetBorder(bitmap: Bitmap) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.parseColor("#C3CAD4")
        }
        Canvas(bitmap).drawRect(1f, 1f, bitmap.width - 1f, bitmap.height - 1f, paint)
    }

    /** 亮蓝色外框：只标记当前项，不改变格子内打印内容。 */
    fun drawSelection(bitmap: Bitmap, rect: RectF) {
        val canvas = Canvas(bitmap)
        val inset = 4f
        val target = RectF(
            rect.left + inset, rect.top + inset,
            rect.right - inset, rect.bottom - inset
        )
        if (target.width() <= 0f || target.height() <= 0f) return
        val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 8f
            color = Color.WHITE
        }
        val color = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4f
            this.color = selectionColor
        }
        canvas.drawRect(target, halo)
        canvas.drawRect(target, color)
    }
}
