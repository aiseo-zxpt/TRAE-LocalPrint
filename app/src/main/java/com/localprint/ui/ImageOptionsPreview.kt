package com.localprint.ui

import android.graphics.Bitmap
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import android.widget.ImageView
import androidx.appcompat.app.AppCompatActivity
import com.localprint.core.FitMode
import com.localprint.core.Frame
import com.localprint.core.JobPageRef
import com.localprint.core.Orientation
import com.localprint.core.PageOrientation
import com.localprint.core.SheetLayout
import com.localprint.core.Zjs
import com.localprint.print.ItemPreviewOptions
import com.localprint.print.PrintItem
import com.localprint.print.PrintSettings
import com.localprint.render.BitmapPageSource
import com.localprint.render.ImageLoader
import com.localprint.render.PageSource
import com.localprint.render.SheetCellPage
import com.localprint.render.SheetPreviewRenderer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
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
    /** 第一层：条目内部内容横/竖，不改变第二层纸张方向。 */
    contentOrientation: Orientation = Orientation.AUTO,
    /** 由调用方按整份作业首页解析统一纸向；缺省时仅按当前页解析（独立预览/测试）。 */
    private val sheetLandscapeProvider: ((PageSource, Int, PrintSettings) -> Boolean)? = null,
    /** N-up 时提供整份作业和统一开源方法，让选项弹窗也显示当前项所在的整纸。 */
    private val targetItem: PrintItem? = null,
    private val jobPagesProvider: (() -> List<JobPageRef<PrintItem>>)? = null,
    private val jobSourceOpener: ((PrintItem, ItemPreviewOptions) -> PageSource)? = null,
    private val cellOptionsProvider: (PrintItem) -> ItemPreviewOptions = { ItemPreviewOptions.from(it) },
    private val onPageSelected: (JobPageRef<PrintItem>) -> Unit = {},
    private val onZoomChanged: (Float) -> Unit
) {

    private companion object {
        const val PREVIEW_W = 900
    }

    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    private var fitMode = fit
    private var rotateDeg = rotate
    private var contentOrientation = contentOrientation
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
    private val generation = AtomicInteger()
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
    private var hitCells: List<PreviewHitCell> = emptyList()
    private var swipeX = 0f
    private var swipeY = 0f
    private var gestureHadMultiplePointers = false

    private data class Rendered(val bitmap: Bitmap, val hitCells: List<PreviewHitCell>)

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
                override fun onDown(e: MotionEvent): Boolean {
                    swipeX = 0f
                    swipeY = 0f
                    return true
                }

                override fun onScroll(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    distanceX: Float,
                    distanceY: Float
                ): Boolean {
                    if (zoomValue <= 1f) {
                        // 未放大时横向位移累积成翻页手势，纵向仍交给外层 ScrollView。
                        swipeX -= distanceX
                        swipeY -= distanceY
                    } else {
                        swipeX = 0f
                        swipeY = 0f
                        panBy(distanceX, distanceY)
                    }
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

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    val ref = PreviewHitTest.pageAt(iv, e.x, e.y, hitCells) ?: return true
                    if (ref.item !== targetItem || ref.pageIndex != pageIndex) {
                        // 回调会释放并重建本预览，延迟到本次触摸处理结束后执行。
                        iv.post { if (!released) onPageSelected(ref) }
                    }
                    return true
                }
            }
        )
        iv.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    gestureHadMultiplePointers = false
                    swipeX = 0f
                    swipeY = 0f
                    iv.parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    gestureHadMultiplePointers = true
                    swipeX = 0f
                    swipeY = 0f
                    iv.parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
            pinch.onTouchEvent(event)
            if (!pinch.isInProgress) drag.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val horizontalSwipe = zoomValue <= 1f && !gestureHadMultiplePointers &&
                        abs(swipeX) > ViewConfiguration.get(host).scaledTouchSlop &&
                        abs(swipeX) > abs(swipeY)
                    iv.parent?.requestDisallowInterceptTouchEvent(
                        zoomValue > 1f || pinch.isInProgress ||
                            gestureHadMultiplePointers || horizontalSwipe
                    )
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (event.actionMasked == MotionEvent.ACTION_UP &&
                        !gestureHadMultiplePointers && zoomValue <= 1f
                    ) {
                        val threshold = 56f * host.resources.displayMetrics.density
                        if (abs(swipeX) >= threshold && abs(swipeX) > abs(swipeY) * 1.25f) {
                            stepPage(if (swipeX < 0f) 1 else -1)
                        }
                    }
                    swipeX = 0f
                    swipeY = 0f
                    iv.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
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

    /** 只改变纸内内容方向；纸张仍由首页设置统一决定。 */
    fun setContentOrientation(value: Orientation) {
        if (value == contentOrientation) return
        contentOrientation = value
        render()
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
        contentOrientation = Orientation.AUTO
        sharpenValue = 0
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
        generation.incrementAndGet()
        ui.removeCallbacks(renderLater)
        ui.removeCallbacks(commitLater)
        val old = source
        source = null
        iv.setImageDrawable(null)
        hitCells = emptyList()
        current?.let { if (!it.isRecycled) it.recycle() }
        current = null
        // 图片的 bitmap 由本弹窗独占解码；source 从未建立时它没人回收
        if (sourceFactory == null && old == null) runCatching { bitmap?.recycle() }
        // 关闭排到渲染线程，避免与正在进行的 renderTile 并发访问 PdfRenderer；
        // 图片增强缓存也在同一线程回收，杜绝与渲染并发读写。
        runCatching {
            io.execute {
                // 任务排队期间可能又有新的 source 创建；在线程内重读，确保全部关闭。
                val currentSource = source
                source = null
                runCatching { currentSource?.close() }
                if (old !== currentSource) runCatching { old?.close() }
                runCatching { enhancedCache?.recycle() }
                enhancedCache = null
            }
        }
        io.shutdown()
    }

    private fun rebuild() {
        if (released) return
        // 新数据源建立前先作废旧渲染，避免旧结果覆盖刚修改的参数。
        generation.incrementAndGet()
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
                // 快速连续 setFit/setRotate 时，前一个任务可能已创建 source，
                // 但 UI 尚未看见它；在线程内再取一次并关闭，避免 PdfRenderer 句柄泄漏。
                val previous = source
                source = null
                if (sourceFactory != null) {
                    runCatching { previous?.close() }
                    if (old != null && old !== previous) runCatching { old.close() }
                }
                if (released) return@execute
                val src = createSource(mode, rot) ?: return@execute
                if (released) {
                    runCatching { src.close() }
                    return@execute
                }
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
        val gen = generation.incrementAndGet()
        val k = zoomValue
        val px = panX
        val py = panY

        runCatching {
            io.execute {
                // 只在渲染线程读取 source，release() 的 close 也排在同一个线程
                val src = source ?: return@execute
                val rendered = try {
                    buildPreview(src, settings, k, px, py)
                } catch (t: Throwable) {
                    null
                }
                ui.post {
                    if (released) {
                        rendered?.bitmap?.recycle()
                        return@post
                    }
                    if (gen != generation.get()) {
                        rendered?.bitmap?.recycle()
                        return@post
                    }
                    if (rendered == null) return@post
                    val bmp = rendered.bitmap
                    val old = current
                    current = bmp
                    hitCells = rendered.hitCells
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
    ): Rendered {
        if (SheetLayout.normalize(settings.layoutPages) > 1) {
            buildComposedPreview(src, settings, scale)?.let { return it }
        }
        val landscape = sheetLandscapeProvider?.invoke(src, pageIndex, settings)
            ?: PageOrientation.sheetLandscape(settings.orientation, src.aspect(pageIndex))
        val sheet = Frame.of(settings.paper, settings.quality, landscape)
        val real = PageOrientation.itemFrame(sheet, contentOrientation, src.aspect(pageIndex))
        val physW = real.rasterW.toFloat() / real.dpiX
        val physH = real.rasterH.toFloat() / real.dpiY
        val pw = PREVIEW_W
        val ph = max(64, (pw * physH / physW).roundToInt())
        frameW = pw
        frameH = ph

        val frame = Frame(pw, ph, real.dpiY, real.dpiY, real.contentRotateDeg)
        val bmp = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
        val rasterPanX = if (landscape) -panY else panX
        val rasterPanY = if (landscape) panX else panY
        val left = rasterPanX.roundToInt()
        val top = rasterPanY.roundToInt()
        if (isImage) {
            // 图片：在解码分辨率先去灰底+锐化，再缩放到预览，与打印链路
            // （ImageLoader.load 先增强后缩放）顺序一致；滑杆改强度时按新值从原图重算。
            val enhanced = obtainEnhanced()
            if (enhanced != null) {
                BitmapPageSource(enhanced, fitMode, rotateDeg).renderTile(
                    pageIndex, bmp, frame, left, top, scale
                )
            } else {
                src.renderTile(pageIndex, bmp, frame, left, top, scale)
            }
        } else {
            src.renderTile(pageIndex, bmp, frame, left, top, scale)
            // 文档：与打印 encodePage 对齐，色阶去灰底 + native 锐化。
            if (sharpenValue > 0) ImageLoader.applyDocumentSharpen(bmp, sharpenValue)
        }

        val output = if (landscape) {
            val matrix = android.graphics.Matrix().apply { postRotate(-90f) }
            val rotated = Bitmap.createBitmap(bmp, 0, 0, pw, ph, matrix, true)
            if (rotated !== bmp) bmp.recycle()
            rotated
        } else {
            bmp
        }
        frameW = output.width
        frameH = output.height
        SheetPreviewRenderer.drawSelection(
            output,
            RectF(0f, 0f, output.width.toFloat(), output.height.toFloat())
        )
        SheetPreviewRenderer.drawSheetBorder(output)
        val ref = targetItem?.let { JobPageRef(it, pageIndex) }
        val hits = ref?.let {
            listOf(
                PreviewHitCell(
                    RectF(0f, 0f, output.width.toFloat(), output.height.toFloat()),
                    it
                )
            )
        } ?: emptyList()
        return Rendered(output, hits)
    }

    /** 当前项所在整纸；同一项的所有页共用临时方向/旋转，页缩放仍保留逐页设置。 */
    private fun buildComposedPreview(
        currentSource: PageSource,
        settings: PrintSettings,
        currentScale: Float
    ): Rendered? {
        val target = targetItem ?: return null
        val pages = jobPagesProvider?.invoke() ?: return null
        val opener = jobSourceOpener ?: return null
        if (pages.isEmpty()) return null
        val n = SheetLayout.normalize(settings.layoutPages)
        val targetPosition = pages.indexOfFirst { it.item === target && it.pageIndex == pageIndex }
            .let { if (it < 0) 0 else it }
        val sheetIndex = targetPosition / n
        val landscape = sheetLandscapeProvider?.invoke(currentSource, pageIndex, settings)
            ?: PageOrientation.sheetLandscape(settings.orientation, currentSource.aspect(pageIndex))
        val real = Frame.of(settings.paper, settings.quality, false)
        val temps = ArrayList<PageSource>()
        try {
            val cells = ArrayList<SheetCellPage>()
            val first = sheetIndex * n
            val last = min(pages.size, first + n)
            val sheetPages = pages.subList(first, last)
            for ((cellItem, cellIndex) in sheetPages) {
                val isCurrentItem = cellItem === target
                val isCurrentPage = isCurrentItem && cellIndex == pageIndex
                val options = cellOptionsProvider(cellItem)
                val src = when {
                    isCurrentItem && isImage -> {
                        // 图片仅一页；增强缓存由本弹窗统一回收，不能放进 temps 关闭。
                        BitmapPageSource(obtainEnhanced() ?: bitmap ?: return null, fitMode, rotateDeg)
                    }
                    isCurrentItem -> currentSource
                    else -> opener(cellItem, options).also { temps += it }
                }
                val scale = if (isCurrentPage) currentScale else options.scaleFor(cellIndex)
                val sharpen = when {
                    cellItem.kind == com.localprint.print.ItemKind.IMAGE -> 0
                    isCurrentItem -> sharpenValue
                    else -> options.sharpen
                }
                val orientation = if (isCurrentItem) contentOrientation else options.orientation
                cells += SheetCellPage(
                    src, cellIndex, scale, sharpen,
                    PageOrientation.contentBias(orientation, src.aspect(cellIndex))
                )
            }
            val highlighted = sheetPages.indices.filter { sheetPages[it].item === target }.toSet()
            val preview = SheetPreviewRenderer.render(
                real, n, landscape, settings.layoutColumnFirst, cells, PREVIEW_W,
                highlightedSlots = highlighted
            )
            val bmp = preview.bitmap
            frameW = bmp.width
            frameH = bmp.height
            SheetPreviewRenderer.drawSheetBorder(bmp)
            val hits = preview.cells.mapIndexed { slot, rect -> PreviewHitCell(rect, sheetPages[slot]) }
            return Rendered(bmp, hits)
        } finally {
            temps.forEach { runCatching { it.close() } }
        }
    }

    // -------------------------------------------------------------- paging

    /**
     * 未放大时的横向滑动翻页：单页模式逐页、拼版模式逐张，到达当前文件边界后
     * 继续进入上/下一个文件，由 [onPageSelected] 让弹窗切换到对应条目。
     */
    private fun stepPage(direction: Int) {
        if (released || zoomValue > 1f) return
        val target = targetItem ?: return
        val pages = jobPagesProvider?.invoke() ?: return
        if (pages.isEmpty()) return
        val position = pages.indexOfFirst { it.item === target && it.pageIndex == pageIndex }
        if (position < 0) return
        val n = SheetLayout.normalize(settingsProvider().layoutPages)
        val nextPosition = if (n > 1) {
            val nextSheet = position / n + direction
            if (nextSheet !in 0 until SheetLayout.sheetCount(pages.size, n)) return
            nextSheet * n
        } else {
            val next = position + direction
            if (next !in pages.indices) return
            next
        }
        val ref = pages[nextPosition]
        if (ref.item === target && ref.pageIndex == pageIndex) return
        // 回调会释放并重建本预览，延迟到本次触摸处理结束后执行。
        iv.post { if (!released) onPageSelected(ref) }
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
        iv.translationX = (s * renderedPanX - panX) * display
        iv.translationY = (s * renderedPanY - panY) * display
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
