package com.localprint.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.min

/** 去灰底像素算法的 JVM 测试：验证均匀灰底、渐变光照和暗光照片。 */
class ImageLoaderEnhanceTest {

    @Test
    fun uniformGrayBackgroundBecomesWhiteAndInkStaysBlack() {
        val w = 128
        val h = 96
        val pixels = IntArray(w * h) { gray(140) }
        fillRect(pixels, w, 40, 25, 16, 40, 30)

        val out = enhance(pixels, w, h)

        assertEquals(255, luminance(out[10 * w + 10]))
        assertEquals(255, luminance(out[80 * w + 100]))
        assertTrue(luminance(out[40 * w + 45]) <= 60)
    }

    @Test
    fun unevenLightingIsNormalizedAtBothEnds() {
        val w = 256
        val h = 128
        val pixels = IntArray(w * h) { i ->
            val x = i % w
            gray(100 + x * 100 / (w - 1))
        }
        // 一条贯穿纸面的黑字笔划，不能影响附近区域的纸底估计。
        fillRect(pixels, w, 120, 0, 8, h, 30)

        val out = enhance(pixels, w, h)

        assertTrue("暗端应变白", luminance(out[5 * w + 5]) >= 250)
        assertTrue("亮端应变白", luminance(out[100 * w + 250]) >= 250)
        assertTrue("字迹应压黑", luminance(out[60 * w + 123]) <= 60)
    }

    @Test
    fun veryDarkPaperIsStillRecovered() {
        val w = 96
        val h = 96
        val pixels = IntArray(w * h) { gray(70) }
        fillRect(pixels, w, 30, 20, 12, 50, 20)

        val out = enhance(pixels, w, h)

        assertTrue(luminance(out[5 * w + 5]) >= 250)
        assertTrue(luminance(out[40 * w + 35]) <= 60)
    }

    @Test
    fun backgroundGridStaysSmallForLargePhotos() {
        val enhancer = DocumentEnhancer(4000, 4000, 50)
        assertEquals(125, enhancer.gridWidth)
        assertEquals(125, enhancer.gridHeight)
    }

    @Test
    fun twoPassBandReuseMatchesSingleBandReference() {
        val w = 1024
        val h = 300 // 大于条带高，触发多趟；验证有界缓冲复用不改变结果
        val bandRows = 128
        val pixels = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            gray(120 + ((x + y) % 60))
        }
        // 穿插黑字与亮噪点，覆盖直方图中值与归一插值路径
        fillRect(pixels, w, 200, 80, 120, 40, 25)
        fillRect(pixels, w, 600, 180, 8, 60, 250)

        val banded = pixels.copyOf().also { processReuseBuffer(it, w, h, bandRows) }
        val full = pixels.copyOf().also { processReuseBuffer(it, w, h, h) }

        // 背景估计在 finish() 聚合、归一逐像素插值，都与条带高度无关 → 必须逐像素一致。
        for (i in pixels.indices) assertEquals("pixel $i", full[i], banded[i])
    }

    @Test
    fun sameInputEnhancedTwiceIsPixelIdentical() {
        // 同一张图会在主预览、选项弹窗、打印链路分别解码并增强，
        // 算法必须无内部残留状态：同输入同强度，结果逐像素一致。
        val w = 192
        val h = 160
        val pixels = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            gray(90 + (x * y) % 80)
        }
        fillRect(pixels, w, 60, 40, 30, 60, 25)

        val first = enhance(pixels, w, h)
        val second = enhance(pixels, w, h)
        for (i in pixels.indices) assertEquals("pixel $i", first[i], second[i])
    }

    @Test
    fun everyLevelWhitensDarkPaper() {
        // 任意强度都要把暗纸底拉白，避免某些档位看起来"没生效"
        for (level in intArrayOf(1, 10, 30, 50, 70, 100)) {
            val w = 96
            val h = 96
            val pixels = IntArray(w * h) { gray(80) }
            fillRect(pixels, w, 30, 20, 12, 50, 20)

            val out = enhance(pixels, w, h, level)

            assertTrue("强度 $level 纸底应拉白", luminance(out[5 * w + 5]) >= 250)
            assertTrue("强度 $level 字迹应压黑", luminance(out[40 * w + 35]) <= 60)
        }
    }

    private fun processReuseBuffer(pixels: IntArray, w: Int, h: Int, bandRows: Int) {
        val enhancer = DocumentEnhancer(w, h, 50)
        // 有界缓冲：大小恒为 w*bandRows，两遍都复用同一块，模拟 whitenBackground。
        val work = IntArray(w * min(h, bandRows))
        var y = 0
        while (y < h) {
            val rows = min(bandRows, h - y)
            System.arraycopy(pixels, y * w, work, 0, w * rows)
            enhancer.accumulateBand(work, rows, y)
            y += rows
        }
        enhancer.finish()
        y = 0
        while (y < h) {
            val rows = min(bandRows, h - y)
            System.arraycopy(pixels, y * w, work, 0, w * rows)
            enhancer.enhanceBand(work, rows, y)
            System.arraycopy(work, 0, pixels, y * w, w * rows)
            y += rows
        }
    }

    private fun enhance(source: IntArray, w: Int, h: Int, level: Int = 50): IntArray {
        val out = source.copyOf()
        val enhancer = DocumentEnhancer(w, h, level)
        var top = 0
        while (top < h) {
            val rows = min(37, h - top)
            val band = out.copyOfRange(top * w, (top + rows) * w)
            enhancer.accumulateBand(band, rows, top)
            top += rows
        }
        enhancer.finish()
        top = 0
        while (top < h) {
            val rows = min(37, h - top)
            val band = out.copyOfRange(top * w, (top + rows) * w)
            enhancer.enhanceBand(band, rows, top)
            System.arraycopy(band, 0, out, top * w, band.size)
            top += rows
        }
        return out
    }

    private fun fillRect(
        pixels: IntArray,
        width: Int,
        left: Int,
        top: Int,
        rectWidth: Int,
        rectHeight: Int,
        lum: Int
    ) {
        for (y in top until top + rectHeight) {
            for (x in left until left + rectWidth) pixels[y * width + x] = gray(lum)
        }
    }

    private fun gray(v: Int): Int = 0xFF000000.toInt() or (v shl 16) or (v shl 8) or v

    private fun luminance(c: Int): Int =
        (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
}
