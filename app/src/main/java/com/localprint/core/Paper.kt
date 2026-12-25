package com.localprint.core

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Paper codes come straight from the DEVMODE DMPAPER enum. */
enum class PaperSize(val label: String, val widthMm: Double, val heightMm: Double, val code: Int) {
    A4("A4  210×297 mm", 210.0, 297.0, 9),
    LETTER("Letter  216×279 mm", 215.9, 279.4, 1),
    A5("A5  148×210 mm", 148.0, 210.0, 11),
    B5("B5  176×250 mm", 176.0, 250.0, 13),
    LEGAL("Legal  216×356 mm", 215.9, 355.6, 5),
    A6("A6  105×148 mm", 105.0, 148.0, 70);

    companion object {
        fun ofCode(code: Int): PaperSize = values().firstOrNull { it.code == code } ?: A4
    }
}

enum class Orientation(val label: String) {
    AUTO("自动"),
    PORTRAIT("纵向"),
    LANDSCAPE("横向")
}

/**
 * Print quality. 1200×600 is foo2zjs' default for this engine family and
 * gives noticeably crisper text, at the cost of roughly 2× the data.
 */
enum class Quality(val label: String, val dpiX: Int, val dpiY: Int) {
    STANDARD("标准  600×600", 600, 600),
    HIGH("高精度  1200×600", 1200, 600);

    /** Video bits per pixel, exactly as foo2zjs computes it: Bpp = ResX/600. */
    val bpp: Int get() = dpiX / 600
}

/**
 * The printable area of one sheet, in raster dots.
 *
 * The P1106 is a host-based engine: the raster we send is mapped by the
 * printer onto its own printable window, so we must not include the
 * non-printable margin in the bitmap or content would be clipped.
 */
class Frame(
    val rasterW: Int,
    val rasterH: Int,
    val dpiX: Int,
    val dpiY: Int,
    /** 横版内容需要旋转进纵向栅格的角度；P1106 固件只接受纸型对应的纵向栅格。 */
    val contentRotateDeg: Int = 0
) {
    /** Page size in PostScript points (used when laying out Word/PDF content). */
    val widthPt: Float get() = rasterW * 72f / dpiX
    val heightPt: Float get() = rasterH * 72f / dpiY

    companion object {
        /** Non-printable margin of the LaserJet Pro engine, rounded up a little. */
        const val MARGIN_MM = 4.5

        fun of(paper: PaperSize, quality: Quality, landscape: Boolean): Frame {
            // ZJS 作业头只有 DMPAPER，没有方向字段；栅格必须始终保持纸型的纵向尺寸。
            // 横版通过 contentRotateDeg 把内容旋转 90° 后放进这张纵向栅格。
            val contentW = (paper.widthMm - 2 * MARGIN_MM).coerceAtLeast(20.0)
            val contentH = (paper.heightMm - 2 * MARGIN_MM).coerceAtLeast(20.0)
            var rw = (contentW / 25.4 * quality.dpiX).roundToInt()
            val rh = (contentH / 25.4 * quality.dpiY).roundToInt()
            if (quality.bpp > 1 && rw % 2 != 0) rw += 1
            return Frame(
                max(128, rw),
                max(128, rh),
                quality.dpiX,
                quality.dpiY,
                if (landscape) 90 else 0
            )
        }

        /**
         * Picks the sheet orientation the same way the print engine does, so a
         * preview is guaranteed to match what gets sent to the printer.
         */
        fun choose(paper: PaperSize, quality: Quality, orientation: Orientation, aspect: Float): Frame {
            val landscape = when (orientation) {
                Orientation.LANDSCAPE -> true
                Orientation.PORTRAIT -> false
                Orientation.AUTO -> aspect > 1.02f
            }
            return of(paper, quality, landscape)
        }
    }
}

/**
 * 两层方向模型：首页设置只决定纸张；条目设置只决定纸内内容。
 *
 * [sheetLandscape] 对整份作业只解析一次（AUTO 使用第一页原始长宽比），
 * [contentBias] 再把条目要求的横/竖转换成 0° 或 90° 的内容偏转。
 * 用户手动旋转保存在 PageSource 中，最后叠加，绝不参与纸张方向判断。
 */
object PageOrientation {
    fun sheetLandscape(orientation: Orientation, firstPageAspect: Float): Boolean = when (orientation) {
        Orientation.LANDSCAPE -> true
        Orientation.PORTRAIT -> false
        Orientation.AUTO -> firstPageAspect > 1.02f
    }

    fun contentBias(orientation: Orientation?, rawAspect: Float): Int = when (orientation) {
        Orientation.PORTRAIT -> if (rawAspect > 1.02f) 90 else 0
        Orientation.LANDSCAPE -> if (rawAspect < 1f / 1.02f) 90 else 0
        else -> 0
    }

    fun itemFrame(sheet: Frame, orientation: Orientation?, rawAspect: Float): Frame = Frame(
        sheet.rasterW,
        sheet.rasterH,
        sheet.dpiX,
        sheet.dpiY,
        (sheet.contentRotateDeg + contentBias(orientation, rawAspect)) % 360
    )
}

/** How a still image is placed on the sheet. */
enum class FitMode(val label: String) {
    FIT("适应页面"),
    FILL("铺满裁切"),
    STRETCH("拉伸铺满")
}

/** Parses strings such as "1-3, 5, 8-" into 1-based page numbers. */
object PageRange {

    /**
     * 支持 "1-3, 5, 8-"、"1 3 5-8"、"1 - 3" 等写法。
     * [strict] 为 true 时任何一个片段非法（非数字、页码越界）都返回 null，
     * 供"指定页面"输入校验；默认保持旧的宽松行为，非法片段直接忽略。
     */
    fun parse(text: String, pageCount: Int, strict: Boolean = false): IntArray? {
        val t = text.trim()
        if (t.isEmpty() || t == "*") return null
        // 先去掉连字符两侧的空白，再按逗号/分号/空白拆分
        val normalized = t.replace(Regex("\\s*([-~－])\\s*"), "$1")
        val out = sortedSetOf<Int>()
        for (part in normalized.split(Regex("[,，;；\\s]+"))) {
            val p = part.trim()
            if (p.isEmpty()) continue
            val dash = p.indexOfFirst { it == '-' || it == '~' || it == '－' }
            if (dash < 0) {
                val n = p.toIntOrNull()
                if (n == null) {
                    if (strict) return null else continue
                }
                if (n in 1..pageCount) out.add(n) else if (strict) return null
            } else {
                val aText = p.substring(0, dash).trim()
                val bText = p.substring(dash + 1).trim()
                val a = aText.toIntOrNull()
                val b = bText.toIntOrNull()
                if (strict) {
                    if (aText.isEmpty() && bText.isEmpty()) return null
                    if ((aText.isNotEmpty() && a == null) || (bText.isNotEmpty() && b == null)) return null
                    if ((a != null && a !in 1..pageCount) || (b != null && b !in 1..pageCount)) return null
                }
                val lo = min(a ?: 1, b ?: pageCount).coerceAtLeast(1)
                val hi = max(a ?: 1, b ?: pageCount).coerceAtMost(pageCount)
                for (n in lo..hi) out.add(n)
            }
        }
        return if (out.isEmpty()) null else out.toIntArray()
    }

    fun describe(selection: IntArray?, pageCount: Int): String {
        if (selection == null || selection.isEmpty()) return "全部 $pageCount 页"
        val sorted = selection.sorted()
        if (sorted.size == 1) return "第 ${sorted[0]} 页（共 $pageCount 页）"
        val contiguous = sorted.indices.all { i -> i == 0 || sorted[i] == sorted[i - 1] + 1 }
        if (contiguous) return "第 ${sorted.first()}–${sorted.last()} 页（共 $pageCount 页）"
        return "已选 ${sorted.size} 页（共 $pageCount 页）"
    }
}
