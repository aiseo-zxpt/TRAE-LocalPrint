package com.localprint.core

/**
 * N-up 拼版（多张文档页合成一张纸）的纯几何算法，不依赖 Android，便于 JVM 测试。
 *
 * 主流做法（Word / WPS / FinePrint）：
 * - 版数可选 1/2/4/6/8/9；网格形状随纸张方向：纵向纸 2 版为上下两格，
 *   横向纸 2 版为左右两格；6 版纵 2×3 / 横 3×2；8 版纵 2×4 / 横 4×2；9 版恒 3×3。
 * - 版序（先横后竖 / 先竖后横）与纸张方向、与单页内容在纸内是否旋转完全独立。
 *
 * ZJS 栅格永远是纸型的纵向尺寸；横向纸 = 纵向栅格 + 整纸内容旋转 90°。
 * 因此横向拼版先在"虚拟横向纸"上排格，再把每格映射回纵向栅格，
 * 格内内容统一旋转 [contentRotate] = 90°，与既有单页横版路径一致。
 */
object SheetLayout {

    val SUPPORTED = intArrayOf(1, 2, 4, 6, 8, 9)

    fun normalize(n: Int): Int = if (SUPPORTED.contains(n)) n else 1

    /** 总页数按每张 n 版折合的纸张数。 */
    fun sheetCount(pageCount: Int, n: Int): Int {
        if (pageCount <= 0) return 0
        val per = normalize(n)
        return (pageCount + per - 1) / per
    }

    /** 多份各自独立拼版，绝不跨份合纸。 */
    fun sheetCountForCopies(pagesPerCopy: Int, n: Int, copies: Int): Int =
        sheetCount(pagesPerCopy, n) * copies.coerceAtLeast(0)

    /** 全局张号换算回“份→文件→页”展开序列的文档页起点。 */
    fun docStartForSheet(sheet: Int, n: Int, copies: Int, pagesPerCopy: Int): Int {
        var remaining = sheet.coerceAtLeast(0)
        val perCopy = pagesPerCopy.coerceAtLeast(0)
        val copyCount = copies.coerceAtLeast(0)
        val sheetsPerCopy = sheetCount(perCopy, n)
        if (sheetsPerCopy == 0) return 0
        val copy = (remaining / sheetsPerCopy).coerceAtMost(copyCount)
        remaining -= copy * sheetsPerCopy
        return (copy * perCopy + remaining * normalize(n)).coerceAtMost(copyCount * perCopy)
    }

    /** 断连恢复/重打剩余页：第 sheet 张（0 基）对应的全局文档页起点。 */
    fun docStartForSheet(sheet: Int, n: Int): Int = sheet * normalize(n)

    data class Grid(val cols: Int, val rows: Int)

    /** 网格形状：按"虚拟纸"的方向选择，与内容旋转无关。 */
    fun grid(n: Int, landscape: Boolean): Grid = when (normalize(n)) {
        2 -> if (landscape) Grid(2, 1) else Grid(1, 2)
        4 -> Grid(2, 2)
        6 -> if (landscape) Grid(3, 2) else Grid(2, 3)
        8 -> if (landscape) Grid(4, 2) else Grid(2, 4)
        9 -> Grid(3, 3)
        else -> Grid(1, 1)
    }

    /** 格内内容需要旋转的角度；横向纸整纸旋转 90°，与单页横版一致。 */
    fun contentRotate(landscape: Boolean): Int = if (landscape) 90 else 0

    /** 纵向栅格内的一个格子，坐标与尺寸均为栅格像素。 */
    data class Cell(val left: Int, val top: Int, val width: Int, val height: Int)

    /**
     * 计算第 [slot] 版（0 基，按页序依次填入）在纵向栅格中的位置。
     *
     * @param columnFirst 版序：false = 先横后竖（行优先，默认），true = 先竖后横（列优先）。
     * @param rasterW/rasterH 纵向栅格尺寸；横向纸时内部先按交换后的虚拟尺寸排格再旋转映射。
     */
    fun slotCell(
        n: Int,
        landscape: Boolean,
        columnFirst: Boolean,
        slot: Int,
        rasterW: Int,
        rasterH: Int
    ): Cell {
        val g = grid(n, landscape)
        // 虚拟纸尺寸：横向时把纵向栅格交换成横向来排格
        val vw = if (landscape) rasterH else rasterW
        val vh = if (landscape) rasterW else rasterH
        val cw = vw / g.cols
        val ch = vh / g.rows
        val s = slot.coerceIn(0, g.cols * g.rows - 1)
        val col: Int
        val row: Int
        if (columnFirst) {
            col = s / g.rows
            row = s % g.rows
        } else {
            row = s / g.cols
            col = s % g.cols
        }
        val left = col * cw
        val top = row * ch
        // 最后一列/行吃掉除法余数，保证整纸无缝铺满
        val width = if (col == g.cols - 1) vw - left else cw
        val height = if (row == g.rows - 1) vh - top else ch
        if (!landscape) return Cell(left, top, width, height)
        // 虚拟横向格 → 纵向栅格：顺时针 90° 的矩形映射（与 contentRotate=90 对应）
        return Cell(
            left = rasterW - top - height,
            top = left,
            width = height,
            height = width
        )
    }

    /** 整纸在屏幕上显示后的格子坐标；横向纸由纵向栅格逆时针旋回，输出尺寸为 rasterH×rasterW。 */
    fun previewCell(
        n: Int,
        landscape: Boolean,
        columnFirst: Boolean,
        slot: Int,
        rasterW: Int,
        rasterH: Int
    ): Cell {
        val cell = slotCell(n, landscape, columnFirst, slot, rasterW, rasterH)
        if (!landscape) return cell
        return Cell(
            left = cell.top,
            top = rasterW - cell.left - cell.width,
            width = cell.height,
            height = cell.width
        )
    }
}
