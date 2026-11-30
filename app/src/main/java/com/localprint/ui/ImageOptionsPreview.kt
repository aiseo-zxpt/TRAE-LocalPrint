package com.localprint.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView
import androidx.appcompat.app.AppCompatActivity
import com.localprint.core.FitMode
import com.localprint.core.Frame
import com.localprint.core.Zjs
import com.localprint.print.PrintSettings
import com.localprint.render.BitmapPageSource
import com.localprint.render.ImageLoader
import com.localprint.render.PageSource
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Whole-sheet preview embedded in the item options dialog (images and, with a
 * [sourceFactory], PDF/Word pages).
 *
 * Renders what will actually be printed (fit mode + rotation), and supports
 * pinch zoom, one-finger panning and double-tap to reset. The zoom level is
 * exposed through [currentZoom] so the caller can store it per page.
 */
class ImageOptionsPreview(
    private val host: AppCompatActivity,
    private val iv: ImageView,
    private val bitmap: Bitmap?,
    private val settingsProvider: () -> PrintSettings,
    fit: FitMode,
    rotate: Int,
    zoom: Float,
    /** Documents open a fresh renderer per rebuild; images reuse [bitmap]. */
    private val sourceFactory: ((FitMode, Int) -> PageSource)? = null,
    private val sharpen: Int = 0,
    /** Page shown in the sheet preview (first selected page for documents). */
    private val pageIndex: Int = 0,
    private val onZoomChanged: (Float) -> Unit
) {

    private companion object {
        const val PREVIEW_W = 900
    }

    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    private var fitMode = fit
    private var rotateDeg = rotate
    @Volatile
    private var source: PageSource? = null
    private var sharpenValue = sharpen.coerceIn(0, 100)
    private var zoomValue = zoom.coerceIn(0.3f, 3f)
    private var panX = 0f
    private var panY = 0f
    @Volatile
    private var frameW = PREVIEW_W
    @Volatile
    private var frameH = PREVIEW_W
    private var generation = 0
    private var current: Bitmap? = null
    private var released = false
    /** 图片（sourceFactory == null）：按当前强度从原图重新增强后渲染，与打印先增强后缩放一致。 */
    private val isImage: Boolean get() = sourceFactory == null
    private var enhancedCache: Bitmap? = null
    private var cachedSharpen = -1

    // State of the bitmap that is currently on screen; gestures are shown as a
    // cheap View transform and only re-rendered once they settle.
    private var renderedZoom = 1f
    private var renderedPanX = 0f
    private var renderedPanY = 0f

    private val renderLater = Runnable { render() }
    private val commitLater = Runnable { commit() }

    val currentZoom: Float get() = zoomValue

    init {
        val pinch = ScaleGestureDetector(
            host,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    applyZoom(zoomValue * detector.scaleFactor)
                    liveTransform()
                    scheduleCommit()
                    return true
                }
            }
        )
        val drag = GestureDetector(
            host,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onScroll(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    distanceX: Float,
                    distanceY: Float
                ): Boolean {
                    panBy(distanceX, distanceY)
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    zoomValue = 1f
                    panX = 0f
                    panY = 0f
                    onZoomChanged(zoomValue)
                    liveTransform()
                    commit()
                    return true
                }
            }
        )
        iv.setOnTouchListener { _, event ->
            pinch.onTouchEvent(event)
            if (!pinch.isInProgress) drag.onTouchEvent(event)
            true
        }
        onZoomChanged(zoomValue)
        rebuild()
    }

    // --------------------------------------------------------------- options

    fun setFit(mode: FitMode) {
        if (mode == fitMode) return
        fitMode = mode
        rebuild()
    }

    /** Slider driven zoom (kept alongside pinch). */
    fun setZoom(value: Float) {
        applyZoom(value)
        liveTransform()
        scheduleCommit()
    }

    fun setRotate(degrees: Int) {
        val d = ((degrees % 360) + 360) % 360
        if (d == rotateDeg) return
        rotateDeg = d
        rebuild()
    }

    /** Re-renders the sheet, e.g. after the dialog's orientation changed. */
    fun refresh() {
        render()
    }

    /** Live sharpen preview while the slider moves. */
    fun setSharpen(value: Int) {
        val v = value.coerceIn(0, 100)
        if (v == sharpenValue) return
        sharpenValue = v
        ui.removeCallbacks(renderLater)
        ui.postDelayed(renderLater, 150)
    }

    fun reset() {
        fitMode = FitMode.FIT
        rotateDeg = 0
        zoomValue = 1f
        panX = 0f
        panY = 0f
        onZoomChanged(zoomValue)
        rebuild()
    }

    private fun createSource(mode: FitMode, rot: Int): PageSource? = try {
        sourceFactory?.invoke(mode, rot) ?: BitmapPageSource(bitmap!!, mode, rot)
    } catch (t: Throwable) {
        // 文件已失效或 PDF 损坏时不能把异常抛回 UI 线程
        null
    }

    fun release() {
        if (released) return
        released = true
        generation++
        ui.removeCallbacks(renderLater)
        ui.removeCallbacks(commitLater)
        val old = source
        source = null
        iv.setImageDrawable(null)
        // 图片的 bitmap 由本弹窗独占解码；source 从未建立时它没人回收
        if (sourceFactory == null && old == null) runCatching { bitmap?.recycle() }
        // 关闭排到渲染线程，避免与正在进行的 renderTile 并发访问 PdfRenderer；
        // 图片增强缓存也在同一线程回收，杜绝与渲染并发读写。
        runCatching {
            io.execute {
                runCatching { old?.close() }
                runCatching { enhancedCache?.recycle() }
                enhancedCache = null
            }
        }
        io.shutdown()
    }

    private fun rebuild() {
        if (released) return
        val old = source
        source = null
        val mode = fitMode
        val rot = rotateDeg
        clampPan()
        ui.removeCallbacks(commitLater)
        renderedZoom = zoomValue
        renderedPanX = panX
        renderedPanY = panY
        iv.scaleX = 1f
        iv.scaleY = 1f
        iv.translationX = 0f
        iv.translationY = 0f
        // 单线程串行执行：等上一次渲染跑完再关旧 source，避免 PdfRenderer 被并发 close。
        runCatching {
            io.execute {
                // 图片共用一个 bitmap，旧 source 不能关闭（close 会 recycle 它）
                if (old != null && sourceFactory != null) runCatching { old.close() }
                if (released) return@execute
                val src = createSource(mode, rot) ?: return@execute
                source = src
                render()
            }
        }
    }

    // ------------------------------------------------------------- rendering

    private fun scheduleCommit() {
        ui.removeCallbacks(commitLater)
        ui.postDelayed(commitLater, 120)
    }

    private fun commit() {
        ui.removeCallbacks(commitLater)
        render()
    }

    private fun render() {
        if (released) return
        val settings = settingsProvider()
        val gen = ++generation
        val k = zoomValue
        val px = panX
        val py = panY

        runCatching {
            io.execute {
                // 只在渲染线程读取 source，release() 的 close 也排在同一个线程
                val src = source ?: return@execute
                val bmp = try {
                    buildPreview(src, settings, k, px, py)
                } catch (t: Throwable) {
                    null
                }
                ui.post {
                    if (released) {
                        bmp?.recycle()
                        return@post
                    }
                    if (gen != generation) {
                        bmp?.recycle()
                        return@post
                    }
                    if (bmp == null) return@post
                    val old = current
                    current = bmp
                    iv.setImageBitmap(bmp)
                    iv.scaleX = 1f
                    iv.scaleY = 1f
                    iv.translationX = 0f
                    iv.translationY = 0f
                    renderedZoom = k
                    renderedPanX = px
                    renderedPanY = py
                    if (old != null && old !== bmp && !old.isRecycled) old.recycle()
                }
            }
        }
    }

    /**
     * 按当前 [sharpenValue] 从原图复制一份并做去灰底+锐化；强度未变时复用缓存，
     * 避免滑杆拖动时每帧都重新分配整张解码图。仅图片使用。
     * 解码位图可能不可变，必须先 copy 成可变副本（与 ImageLoader.enhanced 同理），
     * 否则增强会被静默跳过。
     */
    private fun obtainEnhanced(): Bitmap? {
        val orig = bitmap ?: return null
        val cached = enhancedCache
        if (cached != null && !cached.isRecycled && cachedSharpen == sharpenValue) return cached
        if (cached != null && !cached.isRecycled) runCatching { cached.recycle() }
        val copy = runCatching { orig.copy(Bitmap.Config.ARGB_8888, true) }.getOrNull()
        if (copy != null && sharpenValue > 0) {
            ImageLoader.applyDocumentEnhance(copy, sharpenValue)
        }
        enhancedCache = copy
        cachedSharpen = sharpenValue
        return copy
    }

    private fun buildPreview(
        src: PageSource,
        settings: PrintSettings,
        scale: Float,
        panX: Float,
        panY: Float
    ): Bitmap {
        val real = Frame.choose(settings.paper, settings.quality, settings.orientation, src.aspect(pageIndex))
        val physW = real.rasterW.toFloat() / real.dpiX
        val physH = real.rasterH.toFloat() / real.dpiY
        val pw = PREVIEW_W
        val ph = max(64, (pw * physH / physW).roundToInt())
        frameW = pw
        frameH = ph

        val frame = Frame(pw, ph, real.dpiY, real.dpiY, real.contentRotateDeg)
        val bmp = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
        if (isImage) {
            // 图片：在解码分辨率先去灰底+锐化，再缩放到预览，与打印链路
            // （ImageLoader.load 先增强后缩放）顺序一致；滑杆改强度时按新值从原图重算。
            val enhanced = obtainEnhanced()
            if (enhanced != null) {
                BitmapPageSource(enhanced, fitMode, rotateDeg).renderTile(
                    pageIndex, bmp, frame, panX.roundToInt(), panY.roundToInt(), scale
                )
            } else {
                src.renderTile(pageIndex, bmp, frame, panX.roundToInt(), panY.roundToInt(), scale)
            }
        } else {
            src.renderTile(pageIndex, bmp, frame, panX.roundToInt(), panY.roundToInt(), scale)
            // 文档：与打印 encodePage 对齐，只做 native 锐化，不去灰底。
            if (sharpenValue > 0) ImageLoader.applySharpenOnly(bmp, sharpenValue)
        }

        val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.parseColor("#C3CAD4")
        }
        Canvas(bmp).drawRect(1f, 1f, pw - 1f, ph - 1f, border)
        return bmp
    }

    // ------------------------------------------------------------------ zoom

    private fun applyZoom(value: Float) {
        zoomValue = value.coerceIn(0.3f, 3f)
        if (zoomValue <= 1f) {
            panX = 0f
            panY = 0f
        }
        clampPan()
        onZoomChanged(zoomValue)
    }

    private fun panBy(dx: Float, dy: Float) {
        if (zoomValue <= 1f || frameW <= 0) return
        val display = min(
            iv.width.toFloat() / frameW,
            iv.height.toFloat() / frameH
        ).coerceAtLeast(0.0001f)
        panX += dx / display
        panY += dy / display
        clampPan()
        liveTransform()
        scheduleCommit()
    }

    /** Instant, cheap feedback for a gesture: scale/offset the bitmap on screen. */
    private fun liveTransform() {
        if (frameW <= 0) return
        val display = min(
            iv.width.toFloat() / frameW,
            iv.height.toFloat() / frameH
        ).coerceAtLeast(0.0001f)
        val s = (zoomValue / renderedZoom).coerceIn(0.2f, 6f)
        iv.scaleX = s
        iv.scaleY = s
        iv.translationX = -(panX - renderedPanX) * display * s
        iv.translationY = -(panY - renderedPanY) * display * s
    }

    private fun clampPan() {
        // Same guard as PreviewPanel: avoid an empty coerceIn range when the
        // content is smaller than the viewport.
        val maxX = max(0f, frameW * (zoomValue - 1f) / 2f)
        val maxY = max(0f, frameH * (zoomValue - 1f) / 2f)
        panX = panX.coerceIn(-maxX, maxX)
        panY = panY.coerceIn(-maxY, maxY)
    }
}
