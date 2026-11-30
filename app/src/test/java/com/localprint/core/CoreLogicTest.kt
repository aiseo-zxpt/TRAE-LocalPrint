package com.localprint.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM tests for the pure logic that drives raster size, page ranges and status. */
class CoreLogicTest {

    // -------------------------------------------------------------- paper

    @Test
    fun qualityBppMatchesFoo2zjsRule() {
        assertEquals(1, Quality.STANDARD.bpp)
        assertEquals(2, Quality.HIGH.bpp)
    }

    @Test
    fun paperCodeFallsBackToA4() {
        assertEquals(PaperSize.A4, PaperSize.ofCode(9))
        assertEquals(PaperSize.LETTER, PaperSize.ofCode(1))
        assertEquals(PaperSize.A4, PaperSize.ofCode(999))
    }

    @Test
    fun a4HighPortraitMatchesPhysicalSize() {
        val f = Frame.of(PaperSize.A4, Quality.HIGH, landscape = false)
        // 210-9 = 201 mm at 1200 dpi; 297-9 = 288 mm at 600 dpi
        assertEquals(9496, f.rasterW)
        assertEquals(6803, f.rasterH)
        assertEquals(1200, f.dpiX)
        assertEquals(600, f.dpiY)
    }

    @Test
    fun a4HighRasterWidthIsEvenForTwoBytePixels() {
        for (paper in PaperSize.values()) {
            for (landscape in listOf(false, true)) {
                val f = Frame.of(paper, Quality.HIGH, landscape)
                assertEquals("$paper landscape=$landscape", 0, f.rasterW % 2)
            }
        }
    }

    @Test
    fun a4StandardLandscapeKeepsPortraitRasterAndRotatesContent() {
        val f = Frame.of(PaperSize.A4, Quality.STANDARD, landscape = true)
        assertEquals(4748, f.rasterW)
        assertEquals(6803, f.rasterH)
        assertEquals(600, f.dpiX)
        assertEquals(90, f.contentRotateDeg)
    }

    @Test
    fun autoOrientationUsesAspectRatio() {
        val wide = Frame.choose(PaperSize.A4, Quality.HIGH, Orientation.AUTO, 1.5f)
        val tall = Frame.choose(PaperSize.A4, Quality.HIGH, Orientation.AUTO, 0.5f)
        val square = Frame.choose(PaperSize.A4, Quality.HIGH, Orientation.AUTO, 1.0f)
        assertFrame(Frame.of(PaperSize.A4, Quality.HIGH, true), wide)
        assertFrame(Frame.of(PaperSize.A4, Quality.HIGH, false), tall)
        assertFrame(Frame.of(PaperSize.A4, Quality.HIGH, false), square)
        assertEquals(90, wide.contentRotateDeg)
        assertEquals(0, tall.contentRotateDeg)
        assertTrue(wide.rasterW.toFloat() / wide.dpiX < wide.rasterH.toFloat() / wide.dpiY)
    }

    @Test
    fun explicitOrientationOverridesImageAspect() {
        val forced = Frame.choose(PaperSize.A4, Quality.HIGH, Orientation.LANDSCAPE, 0.2f)
        assertFrame(Frame.of(PaperSize.A4, Quality.HIGH, true), forced)
        assertEquals(90, forced.contentRotateDeg)
        assertTrue(forced.rasterW.toFloat() / forced.dpiX < forced.rasterH.toFloat() / forced.dpiY)
    }

    private fun assertFrame(expected: Frame, actual: Frame) {
        assertEquals("rasterW", expected.rasterW, actual.rasterW)
        assertEquals("rasterH", expected.rasterH, actual.rasterH)
        assertEquals("dpiX", expected.dpiX, actual.dpiX)
        assertEquals("dpiY", expected.dpiY, actual.dpiY)
        assertEquals("contentRotateDeg", expected.contentRotateDeg, actual.contentRotateDeg)
    }

    // --------------------------------------------------------- page range

    @Test
    fun pageRangeSupportsMixedSyntax() {
        assertArrayEquals(
            intArrayOf(1, 2, 3, 5, 8, 9, 10),
            PageRange.parse("1-3, 5, 8-", 10)
        )
        assertArrayEquals(intArrayOf(1, 3), PageRange.parse("3;1", 10))
        assertArrayEquals(intArrayOf(2), PageRange.parse("2，2", 10))
    }

    @Test
    fun pageRangeNormalisesReversedRanges() {
        assertArrayEquals(intArrayOf(3, 4, 5), PageRange.parse("5-3", 10))
    }

    @Test
    fun pageRangeClampsToDocumentSize() {
        // "0-99" is clamped to the whole document; single out-of-range pages are dropped.
        assertArrayEquals(IntArray(10) { it + 1 }, PageRange.parse("0-99", 10))
        assertNull(PageRange.parse("0,99", 10))
    }

    @Test
    fun pageRangeTreatsEmptyAndStarAsAllPages() {
        assertNull(PageRange.parse("", 10))
        assertNull(PageRange.parse("*", 10))
    }

    @Test
    fun pageRangeDescription() {
        assertEquals("全部 5 页", PageRange.describe(null, 5))
        assertEquals("第 2 页（共 5 页）", PageRange.describe(intArrayOf(2), 5))
        assertEquals("第 2–3 页（共 5 页）", PageRange.describe(intArrayOf(2, 3), 5))
        assertEquals("已选 2 页（共 5 页）", PageRange.describe(intArrayOf(1, 3), 5))
    }

    // ------------------------------------------------------ printer status

    @Test
    fun healthyPrinterReportsReady() {
        assertEquals("有纸 · 联机 · 正常", PrinterStatus.describe(0x18))
    }

    @Test
    fun paperEmptyKeepsOtherBitsIntact() {
        assertEquals("缺纸 · 联机 · 正常", PrinterStatus.describe(0x38))
    }

    @Test
    fun offlineAndErrorAreReportedSeparately() {
        assertEquals("有纸 · 联机 · 故障", PrinterStatus.describe(0x10))
        assertEquals("有纸 · 脱机 · 故障", PrinterStatus.describe(0x00))
    }

    @Test
    fun onlyPaperEmptyBlocksAJob() {
        // 联机/故障位各机型不一致，不作为拦截条件；缺纸才拦截
        assertTrue(PrinterStatus.hasPaper(0x18))
        assertTrue(PrinterStatus.hasPaper(0x10))
        assertTrue(PrinterStatus.hasPaper(0x00))
        assertFalse(PrinterStatus.hasPaper(0x38))
        assertFalse(PrinterStatus.hasPaper(0x20))
    }
}
