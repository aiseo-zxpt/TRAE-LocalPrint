package com.localprint.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.localprint.R
import com.localprint.core.Frame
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
import com.localprint.render.SheetComposer
import java.util.concurrent.Executors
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
    private val settingsProvider: () -> PrintSettings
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
    /** 当前数据源是否为图片：图片在解码后即增强，预览渲染阶段不再重复处理。 */
    @Volatile
    private var sourceIsImage = false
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

    private val renderLater = Runnable { render() }
    private val commitLater = Runnable { commit() }

    val boundItem: PrintItem? get() = item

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
            }
        )
        iv.setOnTouchListener { _, event ->
            pinch.onTouchEvent(event)
            if (!pinch.isInProgress) drag.onTouchEvent(event)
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
    fun bind(target: PrintItem, scrollToPanel: Boolean? = true) {
        if (released) return
        val changed = item !== target
        item = target
        if (changed) {
            releaseSource()
            // 先解绑 ImageView 再回收，避免回收与一次绘制重叠
            iv.setImageBitmap(null)
            bitmap?.let { if (!it.isRecycled) it.recycle() }
            bitmap = null
            pb.visibility = View.VISIBLE
            page = target.selectedPages().firstOrNull() ?: 0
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
        if (sheetMode && changed) {
            sheetIndex = sheetIndexOf(target)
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
        if (item == null || panel.visibility != View.VISIBLE) return
        val sheet = SheetLayout.normalize(settingsProvider().layoutPages) > 1
        if (!sheet && source == null) {
            // 从拼版切回单张：数据源还没打开，走正常打开流程
            sheetMode = false
            openSource()
            return
        }
        sheetMode = sheet
        if (sheet) zoom = 1f
        render()
    }

    /** Re-opens the renderer, e.g. after the image fit / rotate changed. */
    fun reopen() {
        if (released) return
        val target = item ?: return
        item = null
        bind(target, scrollToPanel = null)
    }

    fun close() {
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
        runCatching {
            io.execute {
                if (released) return@execute
                val src = try {
                    openFor(target)
                } catch (t: Throwable) {
                    null
                }
                ui.post {
                    if (released || item !== target) {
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

    private fun openFor(target: PrintItem): PageSource {
        sourceIsImage = target.kind == ItemKind.IMAGE
        return openFreshFor(target)
    }

    /** 打开任一条目的数据源；拼版预览时用于临时打开同一张上的其它文件，用完即关。 */
    private fun openFreshFor(target: PrintItem): PageSource = when (target.kind) {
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
            val decoded = ImageLoader.loadSmall(host, target.uri, 1700)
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

    /** Persists the gesture result and re-renders it at full quality. */
    private fun commit() {
        ui.removeCallbacks(commitLater)
        val target = item ?: return
        // 拼版预览的缩放只是看整纸的手势，不写回单页缩放，避免污染打印参数
        if (!sheetMode) {
            target.pageScales[page] = zoom
            if (cbAll.isChecked) {
                for (jobItem in jobProvider()) {
                    for (p in 0 until jobItem.pageCount) jobItem.pageScales[p] = zoom
                }
            }
        }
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
                    buildPreview(src, settings, index, k, px, py, sharpen, orient)
                } catch (t: Throwable) {
                    null
                }
                ui.post {
                    pb.visibility = View.GONE
                    if (released || gen != generation) {
                        bmp?.recycle()
                        return@post
                    }
                    if (bmp == null) {
                        toast("预览渲染失败")
                        return@post
                    }
                    val old = bitmap
                    bitmap = bmp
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
    private fun jobPages(): List<Pair<PrintItem, Int>> {
        val out = ArrayList<Pair<PrintItem, Int>>()
        for (it in jobProvider()) for (p in it.selectedPages()) out += it to p
        return out
    }

    /** 绑定条目当前页所在的张号（0 基）。 */
    private fun sheetIndexOf(target: PrintItem): Int {
        val n = SheetLayout.normalize(settingsProvider().layoutPages)
        val pages = jobPages()
        val first = target.selectedPages().firstOrNull() ?: 0
        val pos = pages.indexOfFirst { it.first === target && it.second == first }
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
                var composer: SheetComposer? = null
                val bmp = try {
                    val landscape = settings.orientation == com.localprint.core.Orientation.LANDSCAPE
                    val real = Frame.of(settings.paper, settings.quality, false)
                    val physW = real.rasterW.toFloat() / real.dpiX
                    val physH = real.rasterH.toFloat() / real.dpiY
                    val pw = PREVIEW_W
                    val ph = max(64, (pw * physH / physW).roundToInt())
                    frameW = pw
                    frameH = ph
                    val frame = Frame(pw, ph, real.dpiY, real.dpiY, 0)
                    val cellPages = ArrayList<SheetCellPage>()
                    val first = sheet * n
                    val last = min(pages.size, first + n)
                    for (docIndex in first until last) {
                        val (cellItem, pageIndex) = pages[docIndex]
                        val src = openFreshFor(cellItem)
                        temps += src
                        cellPages += SheetCellPage(
                            src, pageIndex, cellItem.scaleFor(pageIndex),
                            if (cellItem.kind == ItemKind.IMAGE) 0 else cellItem.sharpen
                        )
                    }
                    val cmp = SheetComposer(frame, n, landscape, settings.layoutColumnFirst, ph)
                    composer = cmp
                    val base = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
                    base.eraseColor(Color.WHITE)
                    cmp.renderBand(cellPages, base, 0, 0)
                    val out = applyZoomPan(base, k, px, py)
                    val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = 2f
                        color = Color.parseColor("#C3CAD4")
                    }
                    Canvas(out).drawRect(1f, 1f, out.width - 1f, out.height - 1f, border)
                    out
                } catch (t: Throwable) {
                    null
                } finally {
                    composer?.close()
                    temps.forEach { runCatching { it.close() } }
                }
                ui.post {
                    pb.visibility = View.GONE
                    if (released || gen != generation) {
                        bmp?.recycle()
                        return@post
                    }
                    if (bmp == null) {
                        toast("预览渲染失败")
                        return@post
                    }
                    val old = bitmap
                    bitmap = bmp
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

    private fun buildPreview(
        src: PageSource,
        settings: PrintSettings,
        index: Int,
        scale: Float,
        panX: Float,
        panY: Float,
        sharpen: Int,
        orientation: com.localprint.core.Orientation?
    ): Bitmap {
        val real = Frame.choose(
            settings.paper, settings.quality,
            orientation ?: settings.orientation, src.aspect(index)
        )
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
        src.renderTile(index, bmp, frame, panX.roundToInt(), panY.roundToInt(), scale)
        when {
            // 图片已在 openFor 解码阶段完成去灰底+锐化（先增强后缩放），这里绝不再处理，
            // 否则等于在缩放后的小图上重复增强，与打印链路顺序相反。
            sourceIsImage -> Unit
            // 文档（PDF/Word）：与打印 encodePage 的 per-band nativeSharpen 对齐，
            // 只锐化、不去灰底，避免把文档里的灰阶一并拉白。
            sharpen > 0 -> com.localprint.render.ImageLoader.applySharpenOnly(bmp, sharpen)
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
        iv.translationX = -(panX - renderedPanX) * display * s
        iv.translationY = -(panY - renderedPanY) * display * s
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

    private fun step(delta: Int) {
        val target = item ?: return
        if (sheetMode) {
            val n = SheetLayout.normalize(settingsProvider().layoutPages)
            val total = SheetLayout.sheetCount(jobPages().size, n)
            val nextSheet = sheetIndex + delta
            if (nextSheet < 0 || nextSheet >= total) return
            sheetIndex = nextSheet
            zoom = 1f
        } else {
            val next = page + delta
            if (next < 0 || next >= target.pageCount) return
            page = next
            zoom = target.scaleFor(page)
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

    private fun updateNav() {
        val target = item ?: return
        if (sheetMode) {
            val n = SheetLayout.normalize(settingsProvider().layoutPages)
            val total = SheetLayout.sheetCount(jobPages().size, n)
            btnPrev.visibility = if (total > 1) View.VISIBLE else View.INVISIBLE
            btnNext.visibility = if (total > 1) View.VISIBLE else View.INVISIBLE
            tvPage.visibility = View.VISIBLE
            tvPage.text = "第 ${sheetIndex + 1} / $total 张 · ${n}版"
            btnPrev.isEnabled = sheetIndex > 0
            btnNext.isEnabled = sheetIndex < total - 1
            return
        }
        val multi = target.pageCount > 1
        btnPrev.visibility = if (multi) View.VISIBLE else View.INVISIBLE
        btnNext.visibility = if (multi) View.VISIBLE else View.INVISIBLE
        tvPage.visibility = View.VISIBLE
        tvPage.text = "第 ${page + 1} / ${target.pageCount} 页"
        btnPrev.isEnabled = page > 0
        btnNext.isEnabled = page < target.pageCount - 1
    }

    private fun toast(message: String) {
        Toast.makeText(host, message, Toast.LENGTH_LONG).show()
    }
}
