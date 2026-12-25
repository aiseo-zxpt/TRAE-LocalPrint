package com.localprint.render

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import com.localprint.core.Zjs
import com.localprint.print.PrintException
import com.localprint.util.Diag
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 按手机内存友好的尺寸加载用户选择的图片，处理 EXIF 方向，
 * 并在开启"锐化/增强"时做去灰底（文档增强）。
 *
 * 这个 APP 的主场景是打印暗光下拍的作业照片：纸张底色偏灰，直接打印整页发灰。
 * 因此这里的处理目标是"把纸底压成纯白、只留字迹"，而不是摄影意义上的锐化。
 *
 * 与打印共用同一套像素，保证预览与出纸一致。
 */
object ImageLoader {

    /** 交给栅格器的位图长边（A4 约 500 dpi，兼顾清晰度与内存）。 */
    private const val TARGET_LONG = 4000

    /** 逐条带处理的像素行数：避免为整图再分配一份 IntArray（大图容易 OOM）。 */
    private const val BAND_ROWS = 128

    /** 超过这个像素数就跳过整图锐化，宁可少一点锐度也不能崩。 */
    private const val MAX_SHARPEN_PIXELS = 9_000_000L

    fun load(context: Context, uri: Uri, sharpen: Int, targetLong: Int = TARGET_LONG): Bitmap {
        val longLimit = targetLong.coerceIn(256, TARGET_LONG)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw PrintException("无法解码图片：$uri")
        }

        var sample = 1
        // 直接采样到目标尺寸：手机照片动辄上亿像素，先解码到 2× 再缩放会多占 4 倍内存，
        // 很容易 OOM（预览“无法预览该文件”、打印直接失败都源于此）。
        while (max(bounds.outWidth, bounds.outHeight) / sample > longLimit) sample *= 2

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bmp = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, opts)
        } ?: throw PrintException("无法解码图片：$uri")

        bmp = applyExif(context, bmp, uri)

        val longSide = max(bmp.width, bmp.height)
        if (longSide > longLimit) {
            val s = longLimit.toFloat() / longSide
            val scaled = Bitmap.createScaledBitmap(
                bmp,
                max(1, (bmp.width * s).toInt()),
                max(1, (bmp.height * s).toInt()),
                true
            )
            if (scaled !== bmp) bmp.recycle()
            bmp = scaled
        }

        bmp = enhanced(bmp, sharpen)
        return bmp
    }

    /**
     * 图片增强的唯一入口：打印、主预览、列表缩略图、选项弹窗全部走这里，
     * 保证同一张图、同一个强度在任何窗口得到同一份像素。
     *
     * BitmapFactory 解码出的位图默认是"不可变"的，直接 setPixels 会抛
     * IllegalStateException；而增强失败只记日志、按原图继续，就会表现为
     * "弹窗里有锐化、打印和首页预览没锐化"。所以这里先确保拿到可变位图再增强。
     */
    fun enhanced(bmp: Bitmap, level: Int): Bitmap {
        if (level <= 0) return bmp
        if (bmp.isRecycled) return bmp
        val target = if (bmp.isMutable) bmp else bmp.copy(Bitmap.Config.ARGB_8888, true)
        if (target == null) {
            Diag.log("render", "位图转为可变失败，按原图处理")
            return bmp
        }
        if (target !== bmp && !bmp.isRecycled) bmp.recycle()
        applyDocumentEnhance(target, level)
        return target
    }

    /**
     * 去灰底 + 锐化，预览与打印共用，保证"预览看到的就是打出来的"。
     * 任何一步失败都只记录日志，绝不中断打印。
     *
     * 只用于图片：打印链路在解码全尺寸位图后调用（先增强后缩放），预览也必须在
     * 解码后、缩放到预览尺寸之前调用，顺序一致才能让所见即出纸。
     *
     * 注意：本方法原地修改位图，调用方应优先使用 [enhanced]，它会先确保位图可变。
     */
    fun applyDocumentEnhance(bmp: Bitmap, level: Int) {
        if (level <= 0) return
        val l = level.coerceIn(1, 100)
        runCatching { whitenBackground(bmp, l) }
            .onFailure { Diag.log("render", "去灰底失败，按原图打印：${it.message}") }
        runCatching { sharpenBitmap(bmp, l) }
            .onFailure { Diag.log("render", "锐化失败，按去灰底结果打印：${it.message}") }
    }

    /**
     * 文档（PDF/Word）增强：先做黑/白场拉伸去灰底，再做原生锐化。
     *
     * 只锐化对文字型 PDF 几乎看不出效果——纯黑/纯白像素的拉普拉斯增量会被截断，
     * 扫描件、拍照转文档的灰底必须先拉开色阶。预览与打印共用同一组 LUT，
     * 不使用图片的局部纸底估计，避免文档里的灰阶被整体拉白。
     */
    fun applyDocumentSharpen(bmp: Bitmap, level: Int) {
        if (level <= 0) return
        val l = level.coerceIn(1, 100)
        runCatching {
            val w = bmp.width
            val h = bmp.height
            if (w.toLong() * h > MAX_SHARPEN_PIXELS) {
                Diag.log("render", "预览 ${w}×$h 过大，跳过文档增强")
                return@runCatching
            }
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            applyDocumentLevels(px, px.size, l)
            Zjs.nativeSharpen(px, w, h, l)
            bmp.setPixels(px, 0, w, 0, 0, w, h)
        }.onFailure { Diag.log("render", "文档增强失败，按原图显示：${it.message}") }
    }

    /** 文档色阶 LUT：强度越高白场越低（灰底拉白）、黑场压得越黑。 */
    private fun documentLut(level: Int): IntArray {
        val l = level.coerceIn(1, 100)
        val black = l * 0.15f
        val white = 255f - l * 0.60f
        val range = (white - black).coerceAtLeast(1f)
        return IntArray(256) { i -> (((i - black) * 255f / range).roundToInt()).coerceIn(0, 255) }
    }

    /** 逐像素应用文档色阶；供打印的分条栅格与拼版格子复用，逐像素处理不会产生条带接缝。 */
    fun applyDocumentLevels(px: IntArray, count: Int, level: Int) {
        if (level <= 0) return
        val lut = documentLut(level)
        val n = min(count, px.size)
        for (i in 0 until n) {
            val c = px[i]
            val r = lut[(c ushr 16) and 0xff]
            val g = lut[(c ushr 8) and 0xff]
            val b = lut[c and 0xff]
            px[i] = (0xff000000.toInt() or (r shl 16) or (g shl 8) or b)
        }
    }

    /** Decodes a smaller bitmap purely for previewing. */
    fun loadSmall(context: Context, uri: Uri, maxSide: Int): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, bounds)
        }
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > maxSide) sample *= 2
        var bmp = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        }
        if (bmp != null) bmp = applyExif(context, bmp, uri)
        bmp
    } catch (t: Throwable) {
        null
    }

    /**
     * 去灰底：按局部区域估计纸张亮度，再逐像素做光照归一和对比拉伸。
     *
     * 与旧的全局 LUT 不同，局部纸底估计可以把阴影、四角变暗等不均光照一起拉平。
     * 两遍都按条带读写位图，背景面只有约 32 像素一格的小数组，不会为大图再分配
     * 第二份整图像素；任何失败仍由调用方降级为原图，不中断打印。
     */
    private fun whitenBackground(bmp: Bitmap, level: Int) {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return
        val enhancer = DocumentEnhancer(w, h, level)
        val work = IntArray(w * min(h, BAND_ROWS))

        // 第一遍只建立局部纸底亮度面，不修改原图。
        var y = 0
        while (y < h) {
            val rows = min(BAND_ROWS, h - y)
            bmp.getPixels(work, 0, w, 0, y, w, rows)
            enhancer.accumulateBand(work, rows, y)
            y += rows
        }
        enhancer.finish()

        // 第二遍逐条带归一：纸底趋近纯白，字迹按强度压黑。
        y = 0
        while (y < h) {
            val rows = min(BAND_ROWS, h - y)
            bmp.getPixels(work, 0, w, 0, y, w, rows)
            enhancer.enhanceBand(work, rows, y)
            bmp.setPixels(work, 0, w, 0, y, w, rows)
            y += rows
        }
        Diag.log(
            "render",
            "去灰底完成：局部纸底 ${enhancer.gridWidth}×${enhancer.gridHeight}，" +
                "黑场 ${enhancer.blackPoint}，白场 ${enhancer.whitePoint}，强度 $level"
        )
    }

    /** 原生锐化：整图一次调用，超大图直接跳过，避免再分配一份整图像素数组。 */
    private fun sharpenBitmap(bmp: Bitmap, level: Int) {
        val w = bmp.width
        val h = bmp.height
        if (w.toLong() * h > MAX_SHARPEN_PIXELS) {
            Diag.log("render", "图片 ${w}×$h 过大，跳过锐化以免内存不足")
            return
        }
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        Zjs.nativeSharpen(px, w, h, level)
        bmp.setPixels(px, 0, w, 0, 0, w, h)
    }

    /**
     * 按 EXIF 方向校正，包含镜像类方向（前置摄像头照片常带 FLIP / TRANSPOSE）。
     * 旧实现只认 90/180/270，镜像照片会被打反。
     */
    private fun applyExif(context: Context, bmp: Bitmap, uri: Uri): Bitmap {
        val orientation = try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (t: Throwable) {
            ExifInterface.ORIENTATION_NORMAL
        }
        if (orientation == ExifInterface.ORIENTATION_NORMAL ||
            orientation == ExifInterface.ORIENTATION_UNDEFINED
        ) {
            return bmp
        }
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
                m.setRotate(180f)
                m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                m.setRotate(90f)
                m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> m.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                m.setRotate(-90f)
                m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> m.setRotate(-90f)
            else -> return bmp
        }
        val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        if (rotated !== bmp) bmp.recycle()
        return rotated
    }
}

/**
 * 可直接在 JVM 上测试的文档增强像素算法，不依赖 Android Bitmap。
 *
 * 每个 32×32 区域取较亮的 85 分位作为纸底，避免黑字把背景估计拉暗；
 * 相邻区域取中值抑制噪点，再双线性插值成连续光照面。归一后的像素在
 * [blackPoint] 以下为纯黑、[whitePoint] 以上为纯白，中间线性拉伸。
 */
internal class DocumentEnhancer(
    private val width: Int,
    private val height: Int,
    level: Int
) {
    internal companion object {
        private const val CELL = 32
        private const val SAMPLE_STEP = 2
    }

    internal val gridWidth = (width + CELL - 1) / CELL
    internal val gridHeight = (height + CELL - 1) / CELL
    private val l = level.coerceIn(1, 100)
    internal val blackPoint = (55 + l * 0.7f).toInt()
    internal val whitePoint = (235 - l * 0.2f).toInt().coerceAtLeast(blackPoint + 32)

    private val counts = IntArray(gridWidth * gridHeight)
    private val histograms = IntArray(gridWidth * gridHeight * 256)
    private val rawBackground = IntArray(gridWidth * gridHeight)
    private val background = IntArray(gridWidth * gridHeight)
    private val x0 = IntArray(width)
    private val x1 = IntArray(width)
    private val fx = FloatArray(width)

    init {
        for (x in 0 until width) {
            val gx = ((x + 0.5f) / CELL - 0.5f).coerceIn(0f, (gridWidth - 1).toFloat())
            x0[x] = gx.toInt()
            x1[x] = min(gridWidth - 1, x0[x] + 1)
            fx[x] = gx - x0[x]
        }
    }

    /** 累积一条完整宽度的位图带；[pixels] 的第 0 行对应原图的 [top] 行。 */
    fun accumulateBand(pixels: IntArray, rows: Int, top: Int) {
        require(width > 0 && rows >= 0 && pixels.size >= width * rows)
        for (y in 0 until rows) {
            val gy = (top + y) / CELL
            val gridRow = gy * gridWidth
            val pixelRow = y * width
            var x = 0
            while (x < width) {
                val cell = gridRow + x / CELL
                val c = pixels[pixelRow + x]
                val lum = (((c shr 16) and 0xFF) * 77 +
                    ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
                histograms[cell * 256 + lum]++
                counts[cell]++
                x += SAMPLE_STEP
            }
        }
    }

    /** 在所有条带累积完成后调用一次，生成平滑的纸底亮度面。 */
    fun finish() {
        for (cell in counts.indices) {
            val count = counts[cell]
            if (count == 0) {
                rawBackground[cell] = 255
                continue
            }
            // 从暗到亮找 85 分位；正常作业中黑字占比远低于 85%，因此落在纸底。
            val target = (count * 85 + 99) / 100
            val offset = cell * 256
            var acc = 0
            var lum = 255
            for (v in 0..255) {
                acc += histograms[offset + v]
                if (acc >= target) {
                    lum = v
                    break
                }
            }
            rawBackground[cell] = lum.coerceAtLeast(16)
        }

        // 3×3 中值：去掉个别亮噪点或文字过密区域造成的异常，不把阴影边缘模糊成大灰块。
        val neighbours = IntArray(9)
        for (gy in 0 until gridHeight) {
            for (gx in 0 until gridWidth) {
                var n = 0
                for (dy in -1..1) {
                    val yy = (gy + dy).coerceIn(0, gridHeight - 1)
                    for (dx in -1..1) {
                        val xx = (gx + dx).coerceIn(0, gridWidth - 1)
                        neighbours[n++] = rawBackground[yy * gridWidth + xx]
                    }
                }
                for (i in 1 until n) {
                    val value = neighbours[i]
                    var j = i - 1
                    while (j >= 0 && neighbours[j] > value) {
                        neighbours[j + 1] = neighbours[j]
                        j--
                    }
                    neighbours[j + 1] = value
                }
                background[gy * gridWidth + gx] = neighbours[n / 2]
            }
        }
    }

    /** 原地增强一条完整宽度的位图带；调用前必须已完成 [finish]。 */
    fun enhanceBand(pixels: IntArray, rows: Int, top: Int) {
        require(width > 0 && rows >= 0 && pixels.size >= width * rows)
        val span = whitePoint - blackPoint
        for (y in 0 until rows) {
            val gy = ((top + y + 0.5f) / CELL - 0.5f)
                .coerceIn(0f, (gridHeight - 1).toFloat())
            val y0 = gy.toInt()
            val y1 = min(gridHeight - 1, y0 + 1)
            val fy = gy - y0
            val row0 = y0 * gridWidth
            val row1 = y1 * gridWidth
            val pixelRow = y * width
            for (x in 0 until width) {
                val i = pixelRow + x
                val c = pixels[i]
                val lum = (((c shr 16) and 0xFF) * 77 +
                    ((c shr 8) and 0xFF) * 150 + (c and 0xFF) * 29) shr 8
                val xx0 = x0[x]
                val xx1 = x1[x]
                val fxx = fx[x]
                val topBg = background[row0 + xx0] * (1f - fxx) + background[row0 + xx1] * fxx
                val bottomBg = background[row1 + xx0] * (1f - fxx) + background[row1 + xx1] * fxx
                val bg = (topBg * (1f - fy) + bottomBg * fy).toInt().coerceIn(16, 255)
                val normalized = lum * 255 / bg
                val value = when {
                    normalized <= blackPoint -> 0
                    normalized >= whitePoint -> 255
                    else -> (normalized - blackPoint) * 255 / span
                }
                pixels[i] = (c and 0xFF000000.toInt()) or (value shl 16) or (value shl 8) or value
            }
        }
    }
}
