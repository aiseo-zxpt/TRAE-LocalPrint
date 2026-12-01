package com.localprint.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.localprint.R
import com.localprint.core.Frame
import com.localprint.core.JobPageRef
import com.localprint.core.JobPages
import com.localprint.core.Orientation
import com.localprint.core.PageOrientation
import com.localprint.core.SheetLayout
import com.localprint.core.Zjs
import com.localprint.print.ItemKind
import com.localprint.print.PrintItem
import com.localprint.print.PrintSettings
import com.localprint.render.BitmapPageSource
import com.localprint.render.ImageLoader
import com.localprint.render.PageSource
import com.localprint.render.PdfPageSource
import com.localprint.render.SheetCellPage
import com.localprint.render.SheetPreviewRenderer
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Inline preview card living on the main screen (no separate activity).
 *
 * Shows exactly what will be printed for the selected item, supports pinch
 * zoom, one-finger panning, per-page navigation and "apply to whole job".
 * Zoom edits are written straight into [PrintItem.pageScales].
 */
class PreviewPanel(
    private val host: AppCompatActivity,
    root: View,
    private val jobProvider: () -> List<PrintItem>,
    private val settingsProvider: () -> PrintSettings,
    private val onSelectionChanged: (PrintItem) -> Unit = {},
    private val onOpenOptions: (PrintItem, Int) -> Unit = { _, _ -> }
) {

    private companion object {
        const val PREVIEW_W = 900
    }

    private val panel: View = root.findViewById(R.id.previewPanel)
    private val box: FrameLayout = root.findViewById(R.id.previewBox)
    private val iv: ImageView = root.findViewById(R.id.ivPreview)
    private val tvTitle: TextView = root.findViewById(R.id.tvPreviewTitle)
    private val tvPage: TextView = root.findViewById(R.id.tvPreviewPage)
    private val btnPrev: View = root.findViewById(R.id.btnPreviewPrev)
    private val btnNext: View = root.findViewById(R.id.btnPreviewNext)
    private val tvZoom: TextView = root.findViewById(R.id.tvZoomValue)
    private val sbZoom: SeekBar = root.findViewById(R.id.sbPreviewZoom)
    private val cbAll: CheckBox = root.findViewById(R.id.cbApplyAll)
    private val pb: android.widget.ProgressBar = root.findViewById(R.id.pbPreview)
    private val zoomRow: View = root.findViewById(R.id.zoomRow)

    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    private var item: PrintItem? = null
    @Volatile
    private var source: PageSource? = null
    private var page = 0
    /** N-up 拼版预览：显示整纸、按"张"翻页，与打印共用 SheetComposer。 */
    private var sheetMode = false
    private var sheetIndex = 0
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private var generation = 0
    private var bitmap: Bitmap? = null
    @Volatile
    private var frameW = PREVIEW_W
    @Volatile
    private var frameH = PREVIEW_W
    private var suppress = false
    private var released = false

    // State of the bitmap that is currently on screen; gestures are shown as a
    // cheap View transform and only re-rendered once they settle.
    private var renderedZoom = 1f
    private var renderedPanX = 0f
    private var renderedPanY = 0f
    private var hitCells: List<PreviewHitCell> = emptyList()
    private var swipeX = 0f
    private var swipeY = 0f
    private var gestureHadMultiplePointers = false

    private val renderLater = Runnable { render() }
    private val commitLater = Runnable { commit() }

    val boundItem: PrintItem? get() = item
    val boundPage: Int get() = page

    init {
        btnPrev.setOnClickListener { step(-1) }
        btnNext.setOnClickListener { step(+1) }
        root.findViewById<View>(R.id.btnClosePreview).setOnClickListener { close() }
        // 右上角百分数胶囊：点一下展开/收起缩放滑块，给预览图留出更多空间
        tvZoom.setOnClickListener {
            zoomRow.visibility =
                if (zoomRow.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        root.findViewById<View>(R.id.btnZoomReset).setOnClickListener {
            panX = 0f
            panY = 0f
            applyZoom(1f)
            liveTransform()
            commit()
        }

        sbZoom.max = 270
        sbZoom.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser || suppress) return
                applyZoom((progress + 30) / 100f)
                liveTransform()
                scheduleCommit()
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        val pinch = ScaleGestureDetector(
            host,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    applyZoom(zoom * detector.scaleFactor)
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
                    resetSwipe()
                    return true
                }

                override fun onScroll(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    distanceX: Float,
                    distanceY: Float
                ): Boolean {
                    if (zoom <= 1f) {
                        swipeX -= distanceX
                        swipeY -= distanceY
                    } else {
                        resetSwipe()
                        panBy(distanceX, distanceY)
                    }
                    return true
                }

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    pageAt(e)?.let { navigateTo(it) }
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    // 空白区域（图片未铺满整纸）也要能进入文档选项：
                    // 先精确命中，落空时取最近的页格，最后退回当前页。
                    val ref = pageAt(e)
                        ?: PreviewHitTest.nearestPageAt(iv, e.x, e.y, hitCells)
                        ?: currentPageRef()
                    if (ref != null) {
                        navigateTo(ref)
                        onOpenOptions(ref.item, ref.pageIndex)
                    }
                    return true
                }
            }
        )
        iv.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    gestureHadMultiplePointers = false
                    resetSwipe()
                    // 先接管 DOWN，待移动方向明确后；纵向未放大时再交还 ScrollView。
                    iv.parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    gestureHadMultiplePointers = true
                    resetSwipe()
                    iv.parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
            pinch.onTouchEvent(event)
            if (!pinch.isInProgress) drag.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    val horizontalSwipe = zoom <= 1f && !gestureHadMultiplePointers &&
                        abs(swipeX) > ViewConfiguration.get(host).scaledTouchSlop &&
                        abs(swipeX) > abs(swipeY)
                    iv.parent?.requestDisallowInterceptTouchEvent(
                        zoom > 1f || pinch.isInProgress || gestureHadMultiplePointers || horizontalSwipe
                    )
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (event.actionMasked == MotionEvent.ACTION_UP &&
                        !gestureHadMultiplePointers && zoom <= 1f
                    ) {
                        val threshold = 56f * host.resources.displayMetrics.density
                        if (abs(swipeX) >= threshold && abs(swipeX) > abs(swipeY) * 1.25f) {
                            step(if (swipeX < 0f) 1 else -1)
                        }
                    }
                    resetSwipe()
                    iv.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            true
        }
    }

    // ------------------------------------------------------------- lifecycle

    /**
     * Shows the panel for [target], opening its renderer if it changed.
     *
     * [scrollToPanel] picks the scroll position afterwards: true scrolls the
     * preview to the top, false scrolls back to the add-buttons row, null
     * leaves the current scroll alone.
     */
    fun bind(target: PrintItem, scrollToPanel: Boolean? = true, initialPage: Int? = null) {
        if (released) return
        val changed = item !== target
        val selectedPages = target.selectedPages()
        val targetPage = when {
            initialPage != null && initialPage in selectedPages -> initialPage
            changed -> selectedPages.firstOrNull() ?: 0
            else -> page
        }
        val pageChanged = targetPage != page
        if (changed || pageChanged) {
            // 翻页/换项前提交旧页缩放，并立即使旧的异步预览结果失效。
            persistZoom()
            generation++
            ui.removeCallbacks(commitLater)
        }
        item = target
        if (changed || pageChanged) {
            if (changed) {
                releaseSource()
                // 先解绑 ImageView 再回收，避免回收与一次绘制重叠
                iv.setImageBitmap(null)
                bitmap?.let { if (!it.isRecycled) it.recycle() }
                bitmap = null
                hitCells = emptyList()
                pb.visibility = View.VISIBLE
            }
            page = targetPage
            zoom = target.scaleFor(page)
            panX = 0f
            panY = 0f
            ui.removeCallbacks(commitLater)
            renderedZoom = zoom
            renderedPanX = 0f
            renderedPanY = 0f
            iv.scaleX = 1f
            iv.scaleY = 1f
            iv.translationX = 0f
            iv.translationY = 0f
        }
        panel.visibility = View.VISIBLE
        tvTitle.text = target.displayName
        sheetMode = SheetLayout.normalize(settingsProvider().layoutPages) > 1
        if (sheetMode && (changed || pageChanged)) {
            sheetIndex = sheetIndexOf(target, page)
            zoom = 1f
        }
        syncZoomUi()
        updateNav()
        if (changed && !sheetMode) {
            openSource()
        } else {
            render()
        }
        panel.post {
            val sv = host.findViewById<View>(R.id.mainScroll) as? android.widget.ScrollView
            when (scrollToPanel) {
                true -> sv?.smoothScrollTo(0, panel.top)
                false -> sv?.smoothScrollTo(0, 0)
                null -> {}
            }
        }
    }

    /** Re-renders after paper / orientation / quality / layout changed. */
    fun refresh() {
        if (released) return
        val target = item ?: return
        if (panel.visibility != View.VISIBLE) return
        persistZoom()
        val wasSheet = sheetMode
        val sheet = SheetLayout.normalize(settingsProvider().layoutPages) > 1
        sheetMode = sheet
        if (sheet) {
            if (!wasSheet) sheetIndex = sheetIndexOf(target, page)
            val total = SheetLayout.sheetCount(jobPages().size, settingsProvider().layoutPages)
            if (total > 0) sheetIndex = sheetIndex.coerceIn(0, total - 1)
            zoom = 1f
            panX = 0f
            panY = 0f
        } else {
            zoom = target.scaleFor(page)
        }
        syncZoomUi()
        updateNav()
        if (!sheet && source == null) {
            // 从拼版切回单张：数据源还没打开，走正常打开流程
            openSource()
            return
        }
        render()
    }

    /** Re-opens the renderer, e.g. after the image fit / rotate changed. */
    fun reopen() {
        if (released) return
        val target = item ?: return
        val currentPage = page
        item = null
        bind(target, scrollToPanel = null, initialPage = currentPage)
    }

    fun close() {
        if (panel.visibility == View.VISIBLE) persistZoom()
        generation++
        ui.removeCallbacks(renderLater)
        ui.removeCallbacks(commitLater)
        iv.scaleX = 1f
        iv.scaleY = 1f
        iv.translationX = 0f
        iv.translationY = 0f
        panel.visibility = View.GONE
        releaseSource()
        item = null
        pb.visibility = View.GONE
        zoomRow.visibility = View.GONE
        iv.setImageBitmap(null)
        bitmap?.let { if (!it.isRecycled) it.recycle() }
        bitmap = null
        hitCells = emptyList()
    }

    fun release() {
        released = true
        close()
        // 排队中的 source.close() 仍需执行完再退出线程
        io.shutdown()
    }

    private fun releaseSource() {
        val old = source
        source = null
        if (old == null) return
        // 关闭动作必须排在渲染线程里：close() 与 renderTile() 不能并发，
        // 否则 PdfRenderer 会在另一次渲染中被销毁。
        runCatching { io.execute { runCatching { old.close() } } }
    }

    // --------------------------------------------------------------- sources

    private fun openSource() {
        val target = item ?: return
        if (released) return
        val gen = generation
        runCatching {
            io.execute {
                if (released) return@execute
                val src = try {
                    openFor(target)
                } catch (t: Throwable) {
                    null
                }
                ui.post {
                    if (released || gen != generation || item !== target) {
                        runCatching { src?.close() }
                        return@post
                    }
                    if (src == null) {
                        pb.visibility = View.GONE
                        toast("无法预览该文件")
                        return@post
                    }
                    source = src
                    render()
                }
            }
        }
    }

    private fun openFor(target: PrintItem): PageSource = openFreshFor(target)

    /** 打开任一条目的数据源；拼版预览时用于临时打开同一张上的其它文件，用完即关。 */
    private fun openFreshFor(target: PrintItem, imageMaxSide: Int = 1700): PageSource = when (target.kind) {
        ItemKind.PDF -> {
            val pfd = host.contentResolver.openFileDescriptor(target.uri, "r")
                ?: throw IllegalStateException("pdf")
            PdfPageSource(pfd, target.fit, target.rotate)
        }
        ItemKind.WORD -> {
            val f = target.pdfFile ?: throw IllegalStateException("docx")
            PdfPageSource(
                ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY),
                target.fit,
                target.rotate
            )
        }
        // 预览只需要屏上尺寸；打印链路仍用全尺寸解码，避免这里一次分配几十 MB。
        // 图片必须在解码后、缩放到预览尺寸之前就做去灰底+锐化，与打印链路
        // （ImageLoader.load 先增强后缩放）顺序一致，否则预览与出纸不一致。
        // 统一走 ImageLoader.enhanced：它保证位图可变，避免不可变位图导致增强被静默跳过。
        ItemKind.IMAGE -> {
            val decoded = ImageLoader.loadSmall(host, target.uri, imageMaxSide)
                ?: throw IllegalStateException("image")
            val bmp = ImageLoader.enhanced(decoded, target.sharpen)
            BitmapPageSource(bmp, target.fit, target.rotate)
        }
    }

    // ------------------------------------------------------------- rendering

    private fun scheduleCommit() {
        ui.removeCallbacks(commitLater)
        ui.postDelayed(commitLater, 120)
    }

    /** Saves only the page that was displayed before a navigation/rebind. */
    private fun persistZoom() {
        val target = item ?: return
        // 拼版预览的缩放只是看整纸的手势，不写回单页缩放，避免污染打印参数
        if (sheetMode) return
        target.pageScales[page] = zoom
        if (cbAll.isChecked) {
            for (jobItem in jobProvider()) {
                for (p in 0 until jobItem.pageCount) jobItem.pageScales[p] = zoom
            }
        }
    }

    /** Persists the gesture result and re-renders it at full quality. */
    private fun commit() {
        ui.removeCallbacks(commitLater)
        persistZoom()
        render()
    }

    private fun render() {
        val target = item ?: return
        if (released) return
        val settings = settingsProvider()
        sheetMode = SheetLayout.normalize(settings.layoutPages) > 1
        if (sheetMode) {
            renderSheet(target, settings)
            return
        }
        val gen = ++generation
        val index = page
        val k = zoom
        val px = panX
        val py = panY
        // 缩略预览同样按条目设置补锐化，与打印结果保持一致
        val sharpen = target.sharpen
        val orient = target.orientation

        if (bitmap == null) pb.visibility = View.VISIBLE
        runCatching {
            io.execute {
                // source 只在渲染线程内读取，close() 也在同一线程排队，避免并发
                val src = source ?: return@execute
                val bmp = try {
                    buildPreview(src, target, settings, index, k, px, py, sharpen, orient)
                } catch (t: Throwable) {
                    null
                }
                ui.post {
                    if (released || gen != generation || item !== target || page != index) {
                        bmp?.recycle()
                        return@post
                    }
                    pb.visibility = View.GONE
                    if (bmp == null) {
                        toast("预览渲染失败")
                        return@post
                    }
                    val old = bitmap
                    bitmap = bmp
                    hitCells = listOf(
                        PreviewHitCell(
                            RectF(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat()),
                            JobPageRef(target, index)
                        )
                    )
                    iv.setImageBitmap(bmp)
                    iv.scaleX = 1f
                    iv.scaleY = 1f
                    iv.translationX = 0f
                    iv.translationY = 0f
                    renderedZoom = k
                    renderedPanX = px
                    renderedPanY = py
                    if (old != null && old !== bmp && !old.isRecycled) old.recycle()
                    tvTitle.text = target.displayName
                }
            }
        }
    }

    /** 整份作业的文档页序列（预览不计份数），与打印引擎同一展开顺序：文件 → 页。 */
    private fun jobPages(): List<JobPageRef<PrintItem>> =
        JobPages.of(jobProvider()) { it.selectedPages() }

    /**
     * 首页方向是整份作业唯一的纸张方向：AUTO 只看第一张的原始内容。
     * 当前页就是首页时直接复用已打开的 source，否则临时打开首页读取尺寸。
     */
    private fun resolveSheetLandscape(
        settings: PrintSettings,
        currentItem: PrintItem? = null,
        currentIndex: Int = 0,
        currentSource: PageSource? = null
    ): Boolean {
        if (settings.orientation != Orientation.AUTO) {
            return PageOrientation.sheetLandscape(settings.orientation, 0.75f)
        }
        val first = jobPages().firstOrNull()
            ?: return currentSource?.aspect(currentIndex)?.let { it > 1.02f } ?: false
        if (first.item === currentItem && first.pageIndex == currentIndex && currentSource != null) {
            return currentSource.aspect(currentIndex) > 1.02f
        }
        val temp = runCatching { openFreshFor(first.item) }.getOrNull()
            ?: return currentSource?.aspect(currentIndex)?.let { it > 1.02f } ?: false
        return try {
            temp.aspect(first.pageIndex) > 1.02f
        } finally {
            runCatching { temp.close() }
        }
    }

    /** 绑定条目当前页所在的张号（0 基）。 */
    private fun sheetIndexOf(target: PrintItem, pageIndex: Int): Int {
        val n = SheetLayout.normalize(settingsProvider().layoutPages)
        val pages = jobPages()
        val pos = pages.indexOfFirst { it.item === target && it.pageIndex == pageIndex }
            .let { if (it < 0) 0 else it }
        return pos / n
    }

    /** N-up 整纸预览：与打印共用 SheetComposer，只有栅格分辨率不同。 */
    private fun renderSheet(target: PrintItem, settings: PrintSettings) {
        val gen = ++generation
        val n = SheetLayout.normalize(settings.layoutPages)
        val pages = jobPages()
        val total = SheetLayout.sheetCount(pages.size, n)
        if (total <= 0) return
        val sheet = sheetIndex.coerceIn(0, total - 1)
        sheetIndex = sheet
        val k = zoom
        val px = panX
        val py = panY
        if (bitmap == null) pb.visibility = View.VISIBLE
        runCatching {
            io.execute {
                if (released) return@execute
                val temps = ArrayList<PageSource>()
                val rendered = try {
                    val landscape = resolveSheetLandscape(settings)
                    val real = Frame.of(settings.paper, settings.quality, false)
                    val cellPages = ArrayList<SheetCellPage>()
                    val first = sheet * n
                    val last = min(pages.size, first + n)
                    val sheetPages = pages.subList(first, last)
                    for ((cellItem, pageIndex) in sheetPages) {
                        val imageMax = when (n) {
                            2 -> 1600
                            4 -> 1200
                            6 -> 1000
                            8 -> 900
                            else -> 850
                        }
                        val src = openFreshFor(cellItem, imageMax)
                        temps += src
                        cellPages += SheetCellPage(
                            src, pageIndex, cellItem.scaleFor(pageIndex),
                            if (cellItem.kind == ItemKind.IMAGE) 0 else cellItem.sharpen,
                            PageOrientation.contentBias(cellItem.orientation, src.aspect(pageIndex))
                        )
                    }
                    val highlighted = sheetPages.indices.filter { sheetPages[it].item === target }.toSet()
                    val preview = SheetPreviewRenderer.render(
                        real, n, landscape, settings.layoutColumnFirst, cellPages, PREVIEW_W,
                        highlightedSlots = highlighted
                    )
                    val base = preview.bitmap
                    frameW = base.width
                    frameH = base.height
                    val cells = preview.cells.map { transformCell(it, base.width, base.height, k, px, py) }
                    val out = applyZoomPan(base, k, px, py)
                    SheetPreviewRenderer.drawSheetBorder(out)
                    val hits = cells.mapIndexed { slot, rect -> PreviewHitCell(rect, sheetPages[slot]) }
                    Pair(out, hits)
                } catch (t: Throwable) {
                    null
                } finally {
                    temps.forEach { runCatching { it.close() } }
                }
                ui.post {
                    if (released || gen != generation || item !== target || sheetIndex != sheet) {
                        rendered?.first?.recycle()
                        return@post
                    }
                    pb.visibility = View.GONE
                    if (rendered == null) {
                        toast("预览渲染失败")
                        return@post
                    }
                    val (bmp, hits) = rendered
                    val old = bitmap
                    bitmap = bmp
                    hitCells = hits
                    iv.setImageBitmap(bmp)
                    iv.scaleX = 1f
                    iv.scaleY = 1f
                    iv.translationX = 0f
                    iv.translationY = 0f
                    renderedZoom = k
                    renderedPanX = px
                    renderedPanY = py
                    if (old != null && old !== bmp && !old.isRecycled) old.recycle()
                    tvTitle.text = "${target.displayName} · ${n}版拼版"
                }
            }
        }
    }

    /** 整纸预览的手势缩放/平移；无变换时直接复用原图。 */
    private fun applyZoomPan(base: Bitmap, k: Float, px: Float, py: Float): Bitmap {
        if (k == 1f && px == 0f && py == 0f) return base
        val out = Bitmap.createBitmap(base.width, base.height, Bitmap.Config.ARGB_8888)
        out.eraseColor(Color.WHITE)
        val c = Canvas(out)
        c.translate(-px, -py)
        c.translate(base.width / 2f, base.height / 2f)
        c.scale(k, k)
        c.translate(-base.width / 2f, -base.height / 2f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = true }
        c.drawBitmap(base, 0f, 0f, paint)
        base.recycle()
        return out
    }

    private fun transformCell(
        rect: RectF,
        width: Int,
        height: Int,
        scale: Float,
        px: Float,
        py: Float
    ): RectF {
        fun x(value: Float): Float = (value - width / 2f) * scale + width / 2f - px
        fun y(value: Float): Float = (value - height / 2f) * scale + height / 2f - py
        return RectF(x(rect.left), y(rect.top), x(rect.right), y(rect.bottom))
    }

    private fun buildPreview(
        src: PageSource,
        target: PrintItem,
        settings: PrintSettings,
        index: Int,
        scale: Float,
        panX: Float,
        panY: Float,
        sharpen: Int,
        orientation: com.localprint.core.Orientation?
    ): Bitmap {
        val landscape = resolveSheetLandscape(settings, target, index, src)
        val sheet = Frame.of(settings.paper, settings.quality, landscape)
        val real = PageOrientation.itemFrame(sheet, orientation, src.aspect(index))
        // Square pixels so the preview looks like the paper: the 1200x600
        // raster carries twice as many horizontal samples per inch.
        val physW = real.rasterW.toFloat() / real.dpiX
        val physH = real.rasterH.toFloat() / real.dpiY
        val pw = PREVIEW_W
        val ph = max(64, (pw * physH / physW).roundToInt())
        frameW = pw
        frameH = ph

        val frame = Frame(pw, ph, real.dpiY, real.dpiY, real.contentRotateDeg)
        val bmp = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
        // pan 存在屏幕坐标中；横向纸的纵向栅格是屏幕顺时针 90°，故 (x,y)->(-y,x)。
        val rasterPanX = if (landscape) -panY else panX
        val rasterPanY = if (landscape) panX else panY
        src.renderTile(index, bmp, frame, rasterPanX.roundToInt(), rasterPanY.roundToInt(), scale)
        when {
            // 图片已在 openFor 解码阶段完成去灰底+锐化（先增强后缩放），这里绝不再处理，
            // 否则等于在缩放后的小图上重复增强，与打印链路顺序相反。
            target.kind == ItemKind.IMAGE -> Unit
            // 文档（PDF/Word）：与打印 encodePage 的 per-band nativeSharpen 对齐，
            // 只锐化、不去灰底，避免把文档里的灰阶一并拉白。
            sharpen > 0 -> com.localprint.render.ImageLoader.applySharpenOnly(bmp, sharpen)
        }

        val output = if (landscape) {
            // ZJS 始终是纵向打印栅格；屏幕显示横向纸时要整纸反旋，与总内容角度无关。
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
        return output
    }

    // ------------------------------------------------------------------ zoom

    private fun applyZoom(value: Float) {
        zoom = value.coerceIn(0.3f, 3f)
        if (zoom <= 1f) {
            panX = 0f
            panY = 0f
        }
        clampPan()
        syncZoomUi()
    }

    private fun syncZoomUi() {
        tvZoom.text = "${(zoom * 100).roundToInt()}%"
        suppress = true
        sbZoom.progress = ((zoom * 100) - 30).roundToInt().coerceIn(0, sbZoom.max)
        suppress = false
    }

    private fun panBy(dx: Float, dy: Float) {
        if (zoom <= 1f || frameW <= 0) return
        val display = min(
            box.width.toFloat() / frameW,
            box.height.toFloat() / frameH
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
            box.width.toFloat() / frameW,
            box.height.toFloat() / frameH
        ).coerceAtLeast(0.0001f)
        val s = (zoom / renderedZoom).coerceIn(0.2f, 6f)
        iv.scaleX = s
        iv.scaleY = s
        iv.translationX = (s * renderedPanX - panX) * display
        iv.translationY = (s * renderedPanY - panY) * display
    }

    private fun clampPan() {
        // When the content is not larger than the viewport (zoom <= 1) the
        // allowed offset would be negative, which makes coerceIn's range
        // empty and throws. Clamp against a non-negative limit instead.
        val maxX = max(0f, frameW * (zoom - 1f) / 2f)
        val maxY = max(0f, frameH * (zoom - 1f) / 2f)
        panX = panX.coerceIn(-maxX, maxX)
        panY = panY.coerceIn(-maxY, maxY)
    }

    // -------------------------------------------------------------- page nav

    private fun resetSwipe() {
        swipeX = 0f
        swipeY = 0f
    }

    private fun pageAt(event: MotionEvent): JobPageRef<PrintItem>? =
        PreviewHitTest.pageAt(iv, event.x, event.y, hitCells)

    private fun currentPageRef(): JobPageRef<PrintItem>? {
        val target = item ?: return null
        return jobPages().firstOrNull { it.item === target && it.pageIndex == page }
            ?: JobPageRef(target, page)
    }

    /** 预览内部导航的唯一入口；跨项时只回调选中变化，由本面板自行重绑数据源。 */
    private fun navigateTo(ref: JobPageRef<PrintItem>) {
        if (released) return
        onSelectionChanged(ref.item)
        if (item !== ref.item) {
            bind(ref.item, scrollToPanel = null, initialPage = ref.pageIndex)
            return
        }
        persistZoom()
        page = ref.pageIndex
        if (sheetMode) {
            val pages = jobPages()
            val position = pages.indexOfFirst { it.item === ref.item && it.pageIndex == ref.pageIndex }
            if (position >= 0) {
                sheetIndex = position / SheetLayout.normalize(settingsProvider().layoutPages)
            }
            zoom = 1f
        } else {
            zoom = ref.item.scaleFor(page)
        }
        panX = 0f
        panY = 0f
        ui.removeCallbacks(commitLater)
        renderedZoom = zoom
        renderedPanX = 0f
        renderedPanY = 0f
        iv.scaleX = 1f
        iv.scaleY = 1f
        iv.translationX = 0f
        iv.translationY = 0f
        syncZoomUi()
        updateNav()
        render()
    }

    private fun step(delta: Int) {
        val pages = jobPages()
        if (pages.isEmpty()) return
        if (sheetMode) {
            val n = SheetLayout.normalize(settingsProvider().layoutPages)
            val total = SheetLayout.sheetCount(pages.size, n)
            val nextSheet = sheetIndex + delta
            if (nextSheet < 0 || nextSheet >= total) return
            val first = nextSheet * n
            val last = min(pages.size, first + n)
            val sheetPages = pages.subList(first, last)
            // 文件跨多张纸时优先继续该文件；文件结束后选中下一张纸的首项。
            val ref = sheetPages.firstOrNull { it.item === item } ?: sheetPages.first()
            navigateTo(ref)
            return
        }
        val current = pages.indexOfFirst { it.item === item && it.pageIndex == page }
            .let { if (it < 0) 0 else it }
        val next = current + delta
        if (next < 0 || next >= pages.size) return
        navigateTo(pages[next])
    }

    private fun updateNav() {
        val target = item ?: return
        val pages = jobPages()
        if (sheetMode) {
            val n = SheetLayout.normalize(settingsProvider().layoutPages)
            val total = SheetLayout.sheetCount(pages.size, n)
            btnPrev.visibility = if (total > 1) View.VISIBLE else View.INVISIBLE
            btnNext.visibility = if (total > 1) View.VISIBLE else View.INVISIBLE
            tvPage.visibility = View.VISIBLE
            tvPage.text = "第 ${sheetIndex + 1} / $total 张 · ${n}版"
            btnPrev.isEnabled = sheetIndex > 0
            btnNext.isEnabled = sheetIndex < total - 1
            return
        }
        val position = pages.indexOfFirst { it.item === target && it.pageIndex == page }
            .let { if (it < 0) 0 else it }
        val multi = pages.size > 1
        btnPrev.visibility = if (multi) View.VISIBLE else View.INVISIBLE
        btnNext.visibility = if (multi) View.VISIBLE else View.INVISIBLE
        tvPage.visibility = View.VISIBLE
        tvPage.text = "第 ${page + 1} / ${target.pageCount} 页"
        btnPrev.isEnabled = position > 0
        btnNext.isEnabled = position < pages.lastIndex
    }

    private fun toast(message: String) {
        Toast.makeText(host, message, Toast.LENGTH_LONG).show()
    }
}
