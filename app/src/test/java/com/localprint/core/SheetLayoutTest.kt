package com.localprint.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** N-up 拼版几何的 JVM 测试：网格、版序、横竖映射、张数与恢复换算。 */
class SheetLayoutTest {

    @Test
    fun sheetCountRoundsUp() {
        assertEquals(10, SheetLayout.sheetCount(10, 1))
        assertEquals(5, SheetLayout.sheetCount(10, 2))
        assertEquals(5, SheetLayout.sheetCount(9, 2))
        assertEquals(3, SheetLayout.sheetCount(10, 4))
        assertEquals(1, SheetLayout.sheetCount(7, 8))
        assertEquals(2, SheetLayout.sheetCount(10, 9))
        assertEquals(0, SheetLayout.sheetCount(0, 4))
    }

    @Test
    fun unsupportedLayoutFallsBackToSingle() {
        assertEquals(1, SheetLayout.normalize(3))
        assertEquals(1, SheetLayout.normalize(0))
        assertEquals(1, SheetLayout.normalize(-2))
        assertEquals(9, SheetLayout.normalize(9))
    }

    @Test
    fun gridFollowsPaperOrientation() {
        assertEquals(SheetLayout.Grid(1, 2), SheetLayout.grid(2, landscape = false))
        assertEquals(SheetLayout.Grid(2, 1), SheetLayout.grid(2, landscape = true))
        assertEquals(SheetLayout.Grid(2, 2), SheetLayout.grid(4, landscape = false))
        assertEquals(SheetLayout.Grid(2, 3), SheetLayout.grid(6, landscape = false))
        assertEquals(SheetLayout.Grid(3, 2), SheetLayout.grid(6, landscape = true))
        assertEquals(SheetLayout.Grid(2, 4), SheetLayout.grid(8, landscape = false))
        assertEquals(SheetLayout.Grid(4, 2), SheetLayout.grid(8, landscape = true))
        assertEquals(SheetLayout.Grid(3, 3), SheetLayout.grid(9, landscape = true))
    }

    @Test
    fun cellsTileWholeSheetWithoutOverlap() {
        val w = 901   // 故意用不能整除的尺寸，验证余数被最后一列/行吃掉
        val h = 701
        for (n in intArrayOf(2, 4, 6, 8, 9)) {
            for (landscape in listOf(false, true)) {
                for (columnFirst in listOf(false, true)) {
                    val cells = (0 until n).map { slot ->
                        SheetLayout.slotCell(n, landscape, columnFirst, slot, w, h)
                    }
                    val area = cells.sumOf { it.width.toLong() * it.height }
                    assertEquals(
                        "n=$n landscape=$landscape columnFirst=$columnFirst 面积必须铺满整纸",
                        w.toLong() * h, area
                    )
                    for (c in cells) {
                        assertTrue(c.left >= 0 && c.top >= 0)
                        assertTrue(c.width > 0 && c.height > 0)
                        assertTrue(c.left + c.width <= w)
                        assertTrue(c.top + c.height <= h)
                    }
                    for (i in cells.indices) {
                        for (j in i + 1 until cells.size) {
                            val a = cells[i]
                            val b = cells[j]
                            val overlap = a.left < b.left + b.width && b.left < a.left + a.width &&
                                a.top < b.top + b.height && b.top < a.top + a.height
                            assertTrue(
                                "n=$n landscape=$landscape columnFirst=$columnFirst 格子 $i/$j 重叠",
                                !overlap
                            )
                        }
                    }
                }
            }
        }
    }

    @Test
    fun copiesNeverShareOneComposedSheet() {
        // 单页 2 份、2 版：每份各自一张纸，而不是把第 1/2 份拼成同一张。
        assertEquals(2, SheetLayout.sheetCountForCopies(1, 2, 2))
        assertEquals(0, SheetLayout.docStartForSheet(0, 2, 2, 1))
        assertEquals(1, SheetLayout.docStartForSheet(1, 2, 2, 1))
        // 每份 3 页、2 版、3 份 => 每份 2 张，共 6 张。
        assertEquals(6, SheetLayout.sheetCountForCopies(3, 2, 3))
        assertEquals(0, SheetLayout.docStartForSheet(0, 2, 3, 3))
        assertEquals(2, SheetLayout.docStartForSheet(1, 2, 3, 3))
        assertEquals(3, SheetLayout.docStartForSheet(2, 2, 3, 3))
        assertEquals(5, SheetLayout.docStartForSheet(3, 2, 3, 3))
        assertEquals(6, SheetLayout.docStartForSheet(4, 2, 3, 3))
        assertEquals(8, SheetLayout.docStartForSheet(5, 2, 3, 3))
    }

    @Test
    fun portraitTwoUpStacksTopAndBottom() {
        val w = 800
        val h = 1000
        val first = SheetLayout.slotCell(2, false, false, 0, w, h)
        val second = SheetLayout.slotCell(2, false, false, 1, w, h)
        assertEquals(SheetLayout.Cell(0, 0, 800, 500), first)
        assertEquals(SheetLayout.Cell(0, 500, 800, 500), second)
        assertEquals(0, SheetLayout.contentRotate(false))
    }

    @Test
    fun landscapeTwoUpIsRotatedIntoPortraitRaster() {
        // 横向纸在 ZJS 里仍是纵向栅格：左右两格经 90° 映射后落在栅格的上下两半，
        // 格内内容旋转 90°，物理效果 = 横向纸左右拼版。
        val w = 800
        val h = 1000
        val first = SheetLayout.slotCell(2, true, false, 0, w, h)
        val second = SheetLayout.slotCell(2, true, false, 1, w, h)
        assertEquals(SheetLayout.Cell(0, 0, 800, 500), first)
        assertEquals(SheetLayout.Cell(0, 500, 800, 500), second)
        assertEquals(90, SheetLayout.contentRotate(true))
    }

    @Test
    fun slotOrderIsIndependentOfOrientation() {
        val w = 800
        val h = 1000
        // 2×2：行优先第 2 格在右上，列优先第 2 格在左下
        val rowFirst = SheetLayout.slotCell(4, false, false, 1, w, h)
        val columnFirst = SheetLayout.slotCell(4, false, true, 1, w, h)
        assertEquals(SheetLayout.Cell(400, 0, 400, 500), rowFirst)
        assertEquals(SheetLayout.Cell(0, 500, 400, 500), columnFirst)
    }

    @Test
    fun previewCellsFollowWholeSheetDisplayRotation() {
        val w = 800
        val h = 1000
        val first = SheetLayout.previewCell(2, true, false, 0, w, h)
        val second = SheetLayout.previewCell(2, true, false, 1, w, h)
        assertEquals(SheetLayout.Cell(0, 0, 500, 800), first)
        assertEquals(SheetLayout.Cell(500, 0, 500, 800), second)

        for (landscape in listOf(false, true)) {
            val displayW = if (landscape) h else w
            val displayH = if (landscape) w else h
            for (slot in 0 until 4) {
                val cell = SheetLayout.previewCell(4, landscape, false, slot, w, h)
                assertTrue(cell.left >= 0 && cell.top >= 0)
                assertTrue(cell.left + cell.width <= displayW)
                assertTrue(cell.top + cell.height <= displayH)
            }
        }
    }

    @Test
    fun resumeStartMapsSheetsBackToDocumentPages() {
        assertEquals(0, SheetLayout.docStartForSheet(0, 8))
        assertEquals(12, SheetLayout.docStartForSheet(3, 4))
        assertEquals(2, SheetLayout.docStartForSheet(2, 3)) // 非法版数按单张换算
    }
}
