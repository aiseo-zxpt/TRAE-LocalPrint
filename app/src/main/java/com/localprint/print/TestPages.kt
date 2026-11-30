package com.localprint.print

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint

/**
 * 诊断用的内置测试页。
 *
 * 每页包含：超大页码（一眼认出是哪页）、10 格进度条（打到第几格就是打出了
 * 百分之几十，半页也能量化）。底部另有一片随机噪点区，由渲染器直接填进光栅，
 * 让每页压缩后的字节量接近真实图片——否则几行字压缩后只有几十 KB，
 * 根本压不出打印机缓冲区的问题。
 */
object TestPages {

    /** 光栅底部填充随机噪点的行数（按 256 行的渲染带对齐）。 */
    const val NOISE_ROWS = 768

    fun make(index: Int, total: Int, w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textAlign = Paint.Align.CENTER
        }
        paint.textSize = w * 0.26f
        c.drawText("第 ${index + 1} 页", w / 2f, h * 0.23f, paint)
        paint.textSize = w * 0.05f
        c.drawText("共 $total 页 · 断连诊断测试", w / 2f, h * 0.31f, paint)

        // 10 格进度条：第 1 格 = 10%，第 10 格 = 100%（整页）
        val top = h * 0.38f
        val barH = h * 0.032f
        val gap = h * 0.012f
        paint.textAlign = Paint.Align.LEFT
        paint.textSize = barH * 0.8f
        for (i in 1..10) {
            val y = top + (i - 1) * (barH + gap)
            c.drawRect(w * 0.08f, y, w * 0.72f, y + barH, paint)
            c.drawText("${i * 10}%", w * 0.75f, y + barH * 0.85f, paint)
        }
        return bmp
    }
}
