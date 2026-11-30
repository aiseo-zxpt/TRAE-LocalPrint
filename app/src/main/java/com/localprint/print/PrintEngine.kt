package com.localprint.print

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import com.localprint.core.FitMode
import com.localprint.core.Frame
import com.localprint.core.Orientation
import com.localprint.core.PaperSize
import com.localprint.core.Quality
import com.localprint.core.PrinterStatus
import com.localprint.core.SheetLayout
import com.localprint.core.UsbPrinter
import com.localprint.core.Zjs
import com.localprint.render.BitmapPageSource
import com.localprint.render.ImageLoader
import com.localprint.render.PageSource
import com.localprint.render.PdfPageSource
import com.localprint.render.SheetCellPage
import com.localprint.render.SheetComposer
import com.localprint.util.Diag
import kotlin.math.max
import kotlin.math.min

class PrintException(message: String) : Exception(message)

enum class ItemKind { IMAGE, PDF, WORD }

class PrintItem(
    val kind: ItemKind,
    val uri: Uri,
    val displayName: String,
    var pageCount: Int,
    /** Only used by WORD items: the intermediate PDF produced by DocxConverter. */
    var pdfFile: java.io.File? = null,
    var selection: IntArray? = null,
    var fit: FitMode = FitMode.FIT,
    var rotate: Int = 0,
    var sharpen: Int = 0,
    /** Per-item sheet orientation; null = follow the global setting. */
    var orientation: Orientation? = null
) {
    /** Page index (0-based) → zoom, 1 = fitted. Edited from the preview screen. */
    val pageScales = HashMap<Int, Float>()

    /** List thumbnail; cached so tapping a row does not re-decode it. */
    var thumb: android.graphics.Bitmap? = null

    fun scaleFor(index: Int): Float = pageScales[index] ?: 1f

    fun selectedPages(): List<Int> {
        val all = (0 until pageCount).toList()
        val sel = selection ?: return all
        return sel.map { it - 1 }.filter { it in all }.sorted()
    }
}

class PrintSettings(
    var paper: PaperSize = PaperSize.A4,
    var orientation: Orientation = Orientation.AUTO,
    var quality: Quality = Quality.HIGH,
    var density: Int = 3,
    var econoMode: Boolean = false,
    var copies: Int = 1,
    /** N-up 拼版：每张纸合成几页（1/2/4/6/8/9），1 = 单张。 */
    var layoutPages: Int = 1,
    /** 版序：false = 先横后竖（行优先），true = 先竖后横（列优先）。与纸张方向、内容旋转独立。 */
    var layoutColumnFirst: Boolean = false
)

/**
 * Drives the whole job: renders every selected page to a 1-bit raster,
 * compresses it with JBIG and streams the ZjStream over USB.
 */
class PrintEngine(
    private val context: Context,
    private val usb: UsbPrinter,
    private val items: List<PrintItem>,
    private val settings: PrintSettings,
    private val onProgress: (done: Int, total: Int, label: String) -> Unit,
    private val cancelled: () -> Boolean,
    /** 断连重连成功后回调（在打印线程调用），用于刷新顶栏连接状态。 */
    private val onReconnected: (() -> Unit)? = null
) {

    companion object {
        private const val TILE_W = 4096
        private const val TILE_H = 512
        /** 打印中断连后，等待设备回来并重连的最长时间；超时视为用户已拔线离开。 */
        private const val RECONNECT_TIMEOUT_MS = 120_000L
    }

    private var tile: Bitmap? = null
    private var band: IntArray? = null
    private var bandKey = ""
    /** 每张纸合成的文档页数（N-up）；1 = 单张。 */
    private val nUp = SheetLayout.normalize(settings.layoutPages)
    /** 当前打开的数据源；拼版跨文件时随格子顺序切换。 */
    private var source: PageSource? = null
    private var sourceItem: PrintItem? = null

    private fun ensureSource(item: PrintItem): PageSource {
        if (sourceItem !== item || source == null) {
            source?.close()
            source = openSource(item)
            sourceItem = item
        }
        return source ?: throw PrintException("页面数据源未就绪")
    }
    /** 当前作业总页数 / 已完成页数，断连恢复等待时用于保持进度条不动。 */
    private var jobTotal = 0
    private var jobDone = 0
    /** 作业头字节。 */
    private var beginJobBytes = ByteArray(0)

    /**
     * 页发送器：每页是一个自包含的 PJL 作业，断开后以“页”为单位恢复。
     *
     * 物理拔线会让打印机复位，固件丢弃解析状态与未完成的半页光栅；此时从半页
     * 中间续写的字节会被当垃圾丢掉（1.0.24 实测：第一页半截空白、后续全不出纸）。
     * 因此断开后从当前页第 0 字节整页重发，已完成出纸的页不回退。详见 [JobSender]。
     */
    private val sender by lazy {
        JobSender(
            UsbTransport(usb),
            RECONNECT_TIMEOUT_MS,
            onWaiting = { label, sec ->
                onProgress(jobDone, jobTotal, "$label  连接中断，正在自动恢复… ${sec}s")
            },
            onRestarting = { label ->
                // 旧作业的 PAGE / END 已由恢复协调器处理，不能计入续打的新作业。
                currentJobAcks = 0
                currentJobEnds = 0
                currentJobMaxPage = 0
                statusPending.setLength(0)
                Diag.log("job", "断连恢复：发起普通新作业，从剩余页继续")
                onProgress(jobDone, jobTotal, "$label  连接已恢复，全新作业只打剩余页…")
            },
            onReconnected = { runCatching { onReconnected?.invoke() } }
        )
    }

    /** 一页在整份作业里的位置：哪个文件、第几页、第几份。 */
    private data class PageRef(val item: PrintItem, val index: Int, val copy: Int)

    /** 本作业展开后的总页数（份 × 文件 × 页）；失败后用于计算剩余页。 */
    val totalPages: Int get() = jobTotal

    /** 最近一次断连恢复算出的续打起点（0 基全局）；失败后供“重打剩余页”作保守下限。 */
    val resumeStartPage: Int get() = lastResumeStartPage

    fun run() {
        if (!usb.isOpen) throw PrintException("打印机未连接")

        // 平铺成一份作业内的页序列：份 → 文件 → 页。复制份数在这里展开，
        // 保证“4 份”也只是同一份作业里的 4 页，而不是 4 份独立作业——
        // 后者每页开头都带 UEL，打印机上一页没处理完时会把排队作业丢掉。
        val work = ArrayList<PageRef>()
        for (copy in 1..settings.copies) {
            for (item in items) {
                for (idx in item.selectedPages()) work += PageRef(item, idx, copy)
            }
        }
        // N-up 拼版后，作业页数 = 纸张数；断连恢复的页号、进度都以"张"为单位。
        jobTotal = SheetLayout.sheetCount(work.size, nUp)
        if (jobTotal <= 0) throw PrintException("没有可打印的页面")
        jobDone = 0
        jobEnds = 0
        pageAcks = 0
        currentJobAcks = 0
        currentJobEnds = 0
        currentJobMaxPage = 0
        currentJobFirstPage = 0
        lastResumeStartPage = 0
        statusPending.setLength(0)

        // 丢掉上一条作业遗留的回传文本，避免把旧作业的“作业结束”计入本作业。
        runCatching { usb.drainStatus(0) }

        onProgress(0, jobTotal, "正在初始化…")
        // 这里不能发 class-specific SOFT_RESET：P1106 收到后会重置端点，而 Android 侧
        // 不会同步数据翻转，之后所有 bulk 写都会超时——这正是 0/312 卡死的直接原因。
        // 清残留作业靠作业头里的 UEL，不靠软复位。
        val st = runCatching { usb.portStatus() }.getOrNull()
        Diag.log(
            "usb",
            if (st == null) "状态读取失败" else "状态 0x%02X %s".format(st, usb.describeStatus(st))
        )
        val id = runCatching { usb.deviceId() }.getOrNull()
        if (id != null) Diag.log("usb", "设备标识 ${id.replace('\n', ' ').take(160)}")
        if (st != null && !PrinterStatus.hasPaper(st)) {
            // 缺纸时打印机不会读取光栅，继续发只会白白等到超时
            throw PrintException(
                "打印机缺纸（状态 0x%02X %s）\n".format(st, usb.describeStatus(st)) +
                    "请装好纸张后重试。"
            )
        }
        Diag.log(
            "job",
            "开始 ${items.size} 项 / $jobTotal 页 · ${settings.paper.label} ${settings.quality.label}" +
                " · 浓度${settings.density} · 经济${settings.econoMode} · ${settings.copies}份"
        )

        beginJobBytes = Zjs.nativeBeginJob(settings.density, if (settings.econoMode) 1 else 0, 0)
        val endJob = Zjs.nativeEndJob()

        // 断连重发会再次请求同一页，缓存上一页编码结果，避免重复渲染与编码。
        var cachedIndex = -1
        var cachedBytes: ByteArray? = null
        var finished = false
        try {
            sender.sendDocument(
                pageCount = jobTotal,
                begin = {
                    // P1106 会取消带 START=n 的作业；首次与断连恢复都只用普通作业头。
                    beginJobBytes
                },
                end = { endJob },
                page = { i ->
                    if (cachedIndex != i || cachedBytes == null) {
                        val label = sheetLabel(work, i)
                        onProgress(jobDone, jobTotal, label)
                        val tEncode = SystemClock.elapsedRealtime()
                        val bytes = if (nUp == 1) {
                            encodeSingle(work, i, label)
                        } else {
                            encodeComposed(work, i, label)
                        }
                        cachedBytes = bytes
                        cachedIndex = i
                        Diag.log(
                            "page",
                            "$label 编码完成 ${bytes.size} 字节，" +
                                "耗时 ${SystemClock.elapsedRealtime() - tEncode}ms"
                        )
                    }
                    cachedBytes ?: throw PrintException("页面编码结果丢失")
                },
                label = { i -> sheetLabel(work, i) },
                cancelled = { cancelled() },
                onPageDone = { i ->
                    jobDone++
                    onProgress(jobDone, jobTotal, "${sheetLabel(work, i)} · 数据已写入 USB")
                    // 非阻塞排空回执：出纸速度由 Bulk OUT 的 NAK 背压自然限制，
                    // 这里再固定等半秒只会拖慢整批发送。
                    readStatus(0)
                },
                settleInterruptedJob = { interruptedPage ->
                    awaitOldJobReleased(interruptedPage)
                }
            )
            finished = true
        } finally {
            source?.close()
            if (!finished) {
                Diag.log("job", if (cancelled()) "已取消" else "异常中止")
                // 取消或恢复超时也要尽力结束作业，避免打印机一直等本作业剩余页数据。
                // 必须限时：线已断时不能在这里阻塞几十秒，否则用户点了取消还要干等。
                if (usb.isOpen) {
                    runCatching { usb.write(endJob, cancelled = { false }, stallLimitMs = 2_000) }
                }
            }
        }

        Diag.log("job", "结束，共发送 $jobTotal 页，打印机回报作业结束 $jobEnds 次 / 分页 $pageAcks 次")
        onProgress(jobTotal, jobTotal, resultLabel())
    }

    /** 页标签：文件名 + 第几页 + （多份时）第几份。 */
    private fun labelOf(ref: PageRef): String = buildString {
        append(ref.item.displayName)
        append("  第 ")
        append(ref.index + 1)
        append('/')
        append(ref.item.pageCount)
        append(" 页")
        if (settings.copies > 1) {
            append("  (第 ")
            append(ref.copy)
            append(" 份)")
        }
    }

    /** 张标签：单张时沿用"文件名 第x页"，拼版时注明几页合成。 */
    private fun sheetLabel(work: List<PageRef>, sheet: Int): String {
        if (nUp == 1) return labelOf(work[sheet])
        val first = sheet * nUp
        val last = min(work.size, first + nUp)
        return "拼版 第 ${sheet + 1}/$jobTotal 张 · ${last - first} 页合成"
    }

    /** 单张（N=1）：保持原有的内容方向自动旋转路径。 */
    private fun encodeSingle(work: List<PageRef>, i: Int, label: String): ByteArray {
        val ref = work[i]
        val src = ensureSource(ref.item)
        val frame = Frame.choose(
            settings.paper, settings.quality,
            ref.item.orientation ?: settings.orientation, src.aspect(ref.index)
        )
        ensureBuffers(frame)
        // 图片的去灰底/锐化在 ImageLoader 解码阶段完成，栅格阶段再传 0 避免重复
        val rasterSharpen = if (ref.item.kind == ItemKind.IMAGE) 0 else ref.item.sharpen
        Diag.log(
            "page",
            "$label 纸张 ${frame.rasterW}×${frame.rasterH} 纵向栅格" +
                (if (frame.contentRotateDeg != 0)
                    "（内容已旋转 ${frame.contentRotateDeg}° 进纵向栅格）" else "") +
                " 增强${ref.item.sharpen}"
        )
        return encodePage(src, ref.index, frame, ref.item.scaleFor(ref.index), rasterSharpen, label)
    }

    /**
     * N-up 拼版：整份作业按页序跨文件合成；格内内容不再按长宽比自动旋转，
     * 纸张方向只由全局"方向"设置决定（横向 = 整纸旋转 90°），与版序独立。
     */
    private fun encodeComposed(work: List<PageRef>, sheet: Int, label: String): ByteArray {
        val landscape = settings.orientation == Orientation.LANDSCAPE
        val frame = Frame.of(settings.paper, settings.quality, false)
        ensureBuffers(frame)
        val first = sheet * nUp
        val last = min(work.size, first + nUp)
        val cellPages = ArrayList<SheetCellPage>(last - first)
        for (docIndex in first until last) {
            val ref = work[docIndex]
            val src = ensureSource(ref.item)
            cellPages += SheetCellPage(
                src, ref.index, ref.item.scaleFor(ref.index),
                if (ref.item.kind == ItemKind.IMAGE) 0 else ref.item.sharpen
            )
        }
        Diag.log(
            "page",
            "$label ${nUp}版" + (if (landscape) " 横向纸" else " 纵向纸") +
                " 栅格 ${frame.rasterW}×${frame.rasterH}"
        )
        val composer = SheetComposer(frame, nUp, landscape, settings.layoutColumnFirst, TILE_H)
        try {
            return encodeSheet(composer, cellPages, frame, label)
        } finally {
            composer.close()
        }
    }

    /** 拼版的分条带编码：与单张 encodePage 同构，只是内容来自 SheetComposer。 */
    private fun encodeSheet(
        composer: SheetComposer,
        cellPages: List<SheetCellPage>,
        frame: Frame,
        label: String
    ): ByteArray {
        val t = tile ?: throw PrintException("渲染缓冲未初始化")
        val b = band ?: throw PrintException("渲染缓冲未初始化")
        val h = Zjs.nativePageCreate(frame.rasterW, frame.rasterH)
        if (h == 0L) throw PrintException("内存不足，无法创建 ${frame.rasterW}×${frame.rasterH} 页面")
        try {
            var bandTop = 0
            while (bandTop < frame.rasterH) {
                if (cancelled()) throw InterruptedException()
                onProgress(jobDone, jobTotal, "$label 渲染 $bandTop/${frame.rasterH}")
                val rows = min(t.height, frame.rasterH - bandTop)
                var x = 0
                while (x < frame.rasterW) {
                    val cols = min(t.width, frame.rasterW - x)
                    t.eraseColor(Color.WHITE)
                    composer.renderBand(cellPages, t, x, bandTop)
                    t.getPixels(b, x, frame.rasterW, 0, 0, cols, rows)
                    x += cols
                }
                Zjs.nativePageBlit(h, b, bandTop, rows, 0, 128)
                bandTop += rows
            }
            Diag.log("render", "$label 拼版渲染完成，开始 JBIG 编码")
            return Zjs.nativePageEncode(
                h,
                settings.quality.bpp,
                settings.paper.code,
                7,      // DMBIN_AUTO
                1,      // DMMEDIA_STANDARD
                1,      // copies are expanded by the engine, one page per pass
                if (settings.econoMode) 1 else 0
            )
        } finally {
            Zjs.nativePageFree(h)
        }
    }

    /** 回传解析缓冲：跨读取边界拼接，避免 “@PJL USTATUS JOB / END” 被切断。 */    private val statusPending = StringBuilder()
    /** 打印机回报的“作业结束”次数。整份作业只会回报一次。 */
    private var jobEnds = 0
    /** 打印机回报的 USTATUS PAGE 次数（固件支持分页回报时才非零）。 */
    private var pageAcks = 0
    /** 当前这份 PJL 作业的回执；续打重开作业时清零，避免把旧 END 当成新 END。 */
    private var currentJobAcks = 0
    private var currentJobEnds = 0
    /** 当前作业回执里出现过的最大页号；固件漏报时用它做“已出纸”的下限判断。 */
    private var currentJobMaxPage = 0
    /** 当前普通作业的第一页在原文档中的 0 起始索引；多次断连时用于换算全局页号。 */
    private var currentJobFirstPage = 0
    /** 最近一次恢复算出的续打起点（0 基全局）；失败后供"重打剩余页"作保守下限。 */
    private var lastResumeStartPage = 0

    /** 读一次回传，解析出“作业结束”事件（PJL 用 START / END 标记作业起止）。 */
    private fun readStatus(maxMs: Int) {
        val text = runCatching { usb.drainStatus(maxMs) }.getOrDefault("")
        if (text.isEmpty()) return
        Diag.log("usb", "回传 " + text.replace('\r', ' ').replace('\n', ' ').take(240))
        if (PjlStatus.isUserCanceled(text)) {
            Diag.log("job", "卡死判定触发：固件回 USER_CANCELED")
            throw PrintException(
                "打印机卡死：固件拒绝接收本作业（USER_CANCELED）。\n" +
                    "请重启打印机电源，然后重打剩余页。\n" +
                    "已出纸的页面可能需要人工核对。"
            )
        }
        statusPending.append(text)
        val ends = PjlStatus.consumeEnds(statusPending)
        jobEnds += ends
        currentJobEnds += ends
        // 解析 "@PJL USTATUS PAGE n"：固件会漏报，但页号单调递增，
        // 所以用最大页号判断"至少打到了第几页"，比数条数可靠。
        var i = text.indexOf("@PJL USTATUS PAGE")
        while (i >= 0) {
            pageAcks++
            currentJobAcks++
            var p = i + 17
            while (p < text.length && text[p].isWhitespace()) p++
            var n = 0
            var digits = 0
            while (p < text.length && text[p].isDigit() && digits < 6) {
                n = n * 10 + (text[p] - '0')
                p++
                digits++
            }
            if (digits > 0 && n > currentJobMaxPage) currentJobMaxPage = n
            i = text.indexOf("@PJL USTATUS PAGE", i + 17)
        }
    }

    /** 恢复协调器：只负责等旧 JOB END；PAGE 缺失或长时间无回执都不判卡死。 */
    private val recovery by lazy {
        P1106JobRecovery(
            readStatus = ::readStatus,
            nowMs = SystemClock::elapsedRealtime,
            onStage = { onProgress(jobDone, jobTotal, it) },
            log = { Diag.log("job", it) }
        )
    }

    /**
     * 重连后先等旧作业释放；45 秒无 JOB END 就提示再次拔插并等重连。
     * 返回全新普通作业应发送的第一页索引。PAGE 最大页号是已出纸下限；
     * 当前作业没有任何 PAGE 时从中断页重发，宁重不漏。
     */
    private fun awaitOldJobReleased(interruptedPage: Int): Int {
        val generationAtReconnect = usb.detachGeneration()
        val released = recovery.waitOldJobReleased(
            jobEnds = { currentJobEnds },
            cancelled = cancelled
        )
        if (!released) waitForSecondReconnect(generationAtReconnect)

        val nextPage = if (currentJobMaxPage > 0) {
            currentJobFirstPage + currentJobMaxPage
        } else {
            interruptedPage
        }.coerceIn(0, jobTotal)
        Diag.log(
            "job",
            "断连恢复：当前作业起始索引=$currentJobFirstPage，" +
                "PAGE 最大页号=$currentJobMaxPage，中断索引=$interruptedPage，" +
                "新作业起始索引=$nextPage"
        )
        lastResumeStartPage = nextPage
        currentJobFirstPage = nextPage
        jobDone = nextPage
        onProgress(
            jobDone, jobTotal,
            if (nextPage < jobTotal) "USB 已连接，将从第 ${nextPage + 1} 页继续…"
            else "打印机已确认全部页面"
        )
        return nextPage
    }

    /** 等一次新的物理断开代数，再通过既有稳定重连流程打开设备。 */
    private fun waitForSecondReconnect(generationAtReconnect: Long) {
        val started = SystemClock.elapsedRealtime()
        var lastSecond = -1
        while (usb.detachGeneration() == generationAtReconnect) {
            if (cancelled()) throw InterruptedException()
            val elapsedMs = SystemClock.elapsedRealtime() - started
            if (elapsedMs >= RECONNECT_TIMEOUT_MS) {
                throw PrintException(
                    "旧作业未释放，等待拔插超时。\n请重新插好 USB 线后重打剩余页。"
                )
            }
            val elapsedSec = (elapsedMs / 1000).toInt()
            if (elapsedSec != lastSecond) {
                lastSecond = elapsedSec
                onProgress(jobDone, jobTotal, "请拔下 USB 线再重新插好… ${elapsedSec}s")
            }
            Thread.sleep(200)
        }
        Diag.log("job", "断连恢复：检测到再次物理拔插，等待设备稳定重连")
        val ok = usb.waitAndReopen(RECONNECT_TIMEOUT_MS, cancelled) { sec ->
            onProgress(jobDone, jobTotal, "正在等待打印机重新连接… ${sec}s")
        }
        if (!ok) {
            if (cancelled()) throw InterruptedException()
            throw PrintException("等待打印机重新连接超时，请重打剩余页。")
        }
        runCatching { onReconnected?.invoke() }
    }

    /**
     * 结束语必须如实反映打印机回报：
     * 有逐页回报才敢说“全部页已确认”；只有作业结束则提示核对出纸；什么都没读到就只报发送完成。
     */
    private fun resultLabel(): String = when {
        currentJobMaxPage > 0 && currentJobFirstPage + currentJobMaxPage >= jobTotal ->
            "打印完成 · 打印机已确认全部 $jobTotal " + (if (nUp > 1) "张" else "页")
        currentJobEnds > 0 -> "数据传输完成，可以拔 USB 线了 · 请核对出纸页数"
        else -> "数据传输完成，可以拔 USB 线了"
    }

    // ------------------------------------------------------------ rendering

    private fun ensureBuffers(frame: Frame) {
        val key = "${frame.rasterW}x${frame.rasterH}"
        if (key == bandKey && tile != null && band != null) return
        tile?.recycle()
        val tw = min(TILE_W, frame.rasterW)
        val th = min(TILE_H, frame.rasterH)
        tile = Bitmap.createBitmap(max(1, tw), max(1, th), Bitmap.Config.ARGB_8888)
        band = IntArray(frame.rasterW * th)
        bandKey = key
    }

    private fun encodePage(
        src: PageSource,
        index: Int,
        frame: Frame,
        scale: Float,
        sharpen: Int,
        label: String
    ): ByteArray {
        val t = tile ?: throw PrintException("渲染缓冲未初始化")
        val b = band ?: throw PrintException("渲染缓冲未初始化")
        val h = Zjs.nativePageCreate(frame.rasterW, frame.rasterH)
        if (h == 0L) throw PrintException("内存不足，无法创建 ${frame.rasterW}×${frame.rasterH} 页面")

        try {
            var bandTop = 0
            while (bandTop < frame.rasterH) {
                if (cancelled()) throw InterruptedException()
                // 分段进度：PDF/Word 渲染卡顿时能看清卡在哪一条，而不是整页无声地卡 0
                onProgress(jobDone, jobTotal, "$label 渲染 $bandTop/${frame.rasterH}")
                Diag.log("render", "$label band $bandTop/${frame.rasterH}")
                val rows = min(t.height, frame.rasterH - bandTop)
                var x = 0
                while (x < frame.rasterW) {
                    val cols = min(t.width, frame.rasterW - x)
                    t.eraseColor(Color.WHITE)
                    src.renderTile(index, t, frame, x, bandTop, scale)
                    t.getPixels(b, x, frame.rasterW, 0, 0, cols, rows)
                    x += cols
                }
                // 文档（PDF/Word）没有在解码阶段锐化，这里对整条栅格带做一次；
                // 图片已在 ImageLoader 中锐化过，sharpen 传 0 避免重复。
                if (sharpen > 0) Zjs.nativeSharpen(b, frame.rasterW, rows, sharpen)
                Zjs.nativePageBlit(h, b, bandTop, rows, 0, 128)
                bandTop += rows
            }
            Diag.log("render", "$label 渲染完成，开始 JBIG 编码")
            return Zjs.nativePageEncode(
                h,
                settings.quality.bpp,
                settings.paper.code,
                7,      // DMBIN_AUTO
                1,      // DMMEDIA_STANDARD
                1,      // copies are expanded by the engine, one page per pass
                if (settings.econoMode) 1 else 0
            )
        } finally {
            Zjs.nativePageFree(h)
        }
    }

    // -------------------------------------------------------------- sources

    private fun openSource(item: PrintItem): PageSource {
        return when (item.kind) {
            ItemKind.PDF -> {
                val pfd = context.contentResolver.openFileDescriptor(item.uri, "r")
                    ?: throw PrintException("无法读取 PDF：${item.displayName}")
                PdfPageSource(pfd, item.fit, item.rotate)
            }
            ItemKind.WORD -> {
                val f = item.pdfFile ?: throw PrintException("Word 文档尚未转换：${item.displayName}")
                val pfd = android.os.ParcelFileDescriptor.open(
                    f, android.os.ParcelFileDescriptor.MODE_READ_ONLY
                )
                PdfPageSource(pfd, item.fit, item.rotate)
            }
            ItemKind.IMAGE -> {
                val bmp = ImageLoader.load(context, item.uri, item.sharpen)
                BitmapPageSource(bmp, item.fit, item.rotate)
            }
        }
    }
}
