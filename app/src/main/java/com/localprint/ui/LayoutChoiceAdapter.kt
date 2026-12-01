package com.localprint.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.TextView
import com.localprint.core.SheetLayout
import kotlin.math.min

/** 页面布局选项里的整纸示意图：画出每格位置和页序，而不只显示“2/4/6/8”。 */
class LayoutGlyphView(context: Context) : View(context) {
    private var nUp = 1
    private var landscape = false
    private var columnFirst = false

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#64748B")
        style = Paint.Style.STROKE
        strokeWidth = 1.4f
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1F5FBF")
        textAlign = Paint.Align.CENTER
    }

    fun setLayout(n: Int, isLandscape: Boolean, isColumnFirst: Boolean) {
        nUp = SheetLayout.normalize(n)
        landscape = isLandscape
        columnFirst = isColumnFirst
        contentDescription = "${nUp}版" + if (landscape) "横向纸" else "纵向纸"
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        val paper: RectF
        if (landscape) {
            val pw = w * 0.88f
            val ph = min(h * 0.76f, pw / 1.414f)
            paper = RectF((w - pw) / 2f, (h - ph) / 2f, (w + pw) / 2f, (h + ph) / 2f)
        } else {
            val ph = h * 0.88f
            val pw = min(w * 0.76f, ph / 1.414f)
            paper = RectF((w - pw) / 2f, (h - ph) / 2f, (w + pw) / 2f, (h + ph) / 2f)
        }
        canvas.drawRoundRect(paper, 2f, 2f, fill)
        canvas.drawRoundRect(paper, 2f, 2f, stroke)

        val grid = SheetLayout.grid(nUp, landscape)
        val cw = paper.width() / grid.cols
        val ch = paper.height() / grid.rows
        text.textSize = min(cw, ch) * if (nUp == 1) 0.32f else 0.43f
        for (slot in 0 until nUp) {
            val col: Int
            val row: Int
            if (columnFirst) {
                col = slot / grid.rows
                row = slot % grid.rows
            } else {
                row = slot / grid.cols
                col = slot % grid.cols
            }
            val cell = RectF(
                paper.left + col * cw,
                paper.top + row * ch,
                paper.left + (col + 1) * cw,
                paper.top + (row + 1) * ch
            )
            canvas.drawRect(cell, stroke)
            val baseline = cell.centerY() - (text.descent() + text.ascent()) / 2f
            canvas.drawText((slot + 1).toString(), cell.centerX(), baseline, text)
        }
    }
}

/** Spinner 关闭时仍显示简短文字；展开后显示 A4 格线图和页序。 */
class LayoutChoiceAdapter(
    private val context: Context,
    private val labels: List<String>,
    private val landscapeProvider: () -> Boolean,
    private val columnFirstProvider: () -> Boolean
) : BaseAdapter() {
    override fun getCount(): Int = labels.size
    override fun getItem(position: Int): String = labels[position]
    override fun getItemId(position: Int): Long = position.toLong()
    override fun hasStableIds(): Boolean = true

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val tv = (convertView as? TextView) ?: TextView(context).apply {
            setTextColor(Color.parseColor("#243041"))
            textSize = 14f
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
        }
        tv.text = labels[position]
        return tv
    }

    override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
        val row = (convertView as? LinearLayout) ?: LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(6), dp(14), dp(6))
            minimumHeight = dp(76)
            val glyph = LayoutGlyphView(context)
            addView(glyph, LinearLayout.LayoutParams(dp(64), dp(64)))
            val label = TextView(context).apply {
                setTextColor(Color.parseColor("#243041"))
                textSize = 15f
                setPadding(dp(16), 0, 0, 0)
            }
            addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        val glyph = row.getChildAt(0) as LayoutGlyphView
        glyph.setLayout(
            SheetLayout.SUPPORTED[position],
            landscapeProvider(),
            columnFirstProvider()
        )
        (row.getChildAt(1) as TextView).text = labels[position]
        return row
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()
}
