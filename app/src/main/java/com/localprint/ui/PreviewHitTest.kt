package com.localprint.ui

import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.widget.ImageView
import com.localprint.core.JobPageRef
import com.localprint.print.PrintItem

/** 一个已显示格子及其对应的作业页，坐标位于当前 ImageView 位图内。 */
data class PreviewHitCell(val rect: RectF, val page: JobPageRef<PrintItem>)

/** fitCenter 与 ImageView 实时缩放/平移统一由 imageMatrix 的逆矩阵处理。 */
object PreviewHitTest {
    fun pageAt(
        imageView: ImageView,
        x: Float,
        y: Float,
        cells: List<PreviewHitCell>
    ): JobPageRef<PrintItem>? {
        val p = bitmapPoint(imageView, x, y) ?: return null
        return cells.firstOrNull { it.rect.contains(p.x, p.y) }?.page
    }

    /**
     * 纸张空白区域：返回离触点最近的页格，让"图片没铺满 A4"时
     * 点空白也能选中/打开对应内容。没有可用页格时返回 null。
     */
    fun nearestPageAt(
        imageView: ImageView,
        x: Float,
        y: Float,
        cells: List<PreviewHitCell>
    ): JobPageRef<PrintItem>? {
        val p = bitmapPoint(imageView, x, y) ?: return null
        return cells.minByOrNull {
            val dx = p.x - it.rect.centerX()
            val dy = p.y - it.rect.centerY()
            dx * dx + dy * dy
        }?.page
    }

    /** 触点 → 位图像素坐标；超出位图范围（例如 letterbox 黑边）返回 null。 */
    private fun bitmapPoint(imageView: ImageView, x: Float, y: Float): PointF? {
        val drawable = imageView.drawable as? BitmapDrawable ?: return null
        val bitmap = drawable.bitmap ?: return null
        if (bitmap.isRecycled || drawable.intrinsicWidth <= 0 || drawable.intrinsicHeight <= 0) {
            return null
        }
        val inverse = Matrix()
        if (!imageView.imageMatrix.invert(inverse)) return null
        val point = floatArrayOf(x, y)
        inverse.mapPoints(point)
        // imageMatrix 的逆矩阵得到 drawable 坐标；高密度 BitmapDrawable 的
        // intrinsic size 可能小于实际 bitmap 像素，必须再换算到位图坐标。
        point[0] *= bitmap.width.toFloat() / drawable.intrinsicWidth
        point[1] *= bitmap.height.toFloat() / drawable.intrinsicHeight
        if (point[0] < 0f || point[1] < 0f ||
            point[0] >= bitmap.width || point[1] >= bitmap.height
        ) return null
        return PointF(point[0], point[1])
    }
}
