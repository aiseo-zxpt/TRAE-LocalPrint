package com.localprint

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.pdf.PdfRenderer
import android.hardware.usb.UsbDevice
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.localprint.core.FitMode
import com.localprint.core.JobPageRef
import com.localprint.core.JobPages
import com.localprint.core.Orientation
import com.localprint.core.PageOrientation
import com.localprint.core.PaperSize
import com.localprint.core.PageRange
import com.localprint.core.Quality
import com.localprint.core.UsbPrinter
import com.localprint.core.Zjs
import com.localprint.print.ItemKind
import com.localprint.print.ItemPreviewOptions
import com.localprint.print.PrintEngine
import com.localprint.print.PrintException
import com.localprint.print.PrintItem
import com.localprint.print.PrintSettings
import com.localprint.render.BitmapPageSource
import com.localprint.render.DocxConverter
import com.localprint.render.ImageLoader
import com.localprint.render.PageSource
import com.localprint.render.PdfPageSource
import com.localprint.core.Frame
import com.localprint.ui.ImageOptionsPreview
import com.localprint.ui.LayoutChoiceAdapter
import com.localprint.ui.PreviewPanel
import com.localprint.util.Diag
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var usb: UsbPrinter
    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    // 预览在后台线程取快照；CopyOnWrite 保证增删条目时不会迭代到一半。
    private val items = java.util.concurrent.CopyOnWriteArrayList<PrintItem>()
    private var device: UsbDevice? = null

    private lateinit var statusText: TextView
    private lateinit var statusDot: View
    private lateinit var statusDetail: TextView
    private lateinit var btnConnect: android.widget.Button
    private lateinit var itemsContainer: LinearLayout
    private lateinit var emptyHint: TextView
    private lateinit var emptyPlus: View
    private lateinit var emptyCard: View
    private lateinit var itemsCard: View
    private lateinit var spPaper: Spinner
    private lateinit var spOrientation: Spinner
    private lateinit var spQuality: Spinner
    private lateinit var spLayout: Spinner
    private lateinit var spLayoutOrder: Spinner
    private lateinit var layoutOrderRow: View
    private lateinit var sbDensity: SeekBar
    private lateinit var tvDensity: TextView
    private lateinit var tvCopies: TextView
    private lateinit var cbEcono: android.widget.CheckBox
    private lateinit var btnPrint: android.widget.Button
    private lateinit var tvSummaryPrimary: TextView
    private lateinit var tvSummarySecondary: TextView
    private lateinit var settingsView: View
    private lateinit var previewPanel: PreviewPanel

    private var settingsDialog: Dialog? = null
    private var selectedItem: PrintItem? = null
    private var printing = false

    /** 是否正在执行 connect/reconnect，避免重复发起与 UI 状态错乱。 */
    private var connecting = false
    /** 本次运行是否曾成功连接过，用于“线晃断后恢复即自动重连”的语义标记。 */
    private var hadConnection = false

    private var copies = 1

    private val prefs by lazy { getSharedPreferences("print", MODE_PRIVATE) }

    // ------------------------------------------------------------ pickers

    // SAF 多选：系统照片选择器不可用时的回退
    private val pickImages = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> uris.forEach { addItem(it, ItemKind.IMAGE) } }

    /**
     * 系统照片选择器：网格缩略图 + 右上角勾选圆圈 + 「完成」，一次可选多张，
     * 且不需要存储权限。Android 11+（多数机型）可用；不可用时走 pickImages。
     */
    private val pickPhotos = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(50)
    ) { uris -> uris.forEach { addItem(it, ItemKind.IMAGE) } }

    private fun launchImagePicker() {
        // 部分机型（老系统或精简 ROM）没有系统照片选择器：必须回退到 SAF，
        // 不能再次调用自己，否则会无限递归直接 StackOverflow 闪退。
        val available = runCatching {
            ActivityResultContracts.PickVisualMedia.isPhotoPickerAvailable()
        }.getOrDefault(false)
        if (available) {
            runCatching {
                pickPhotos.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
            }.onFailure {
                pickImages.launch(arrayOf("image/*"))
            }
        } else {
            pickImages.launch(arrayOf("image/*"))
        }
    }

    private val pickPdf = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { addItem(it, ItemKind.PDF) } }

    private val pickWord = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { addItem(it, ItemKind.WORD) } }

    // ----------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        // 供 USB 插入中转页判断：主界面还在时不要再拉起第二个实例
        com.localprint.core.UsbShared.mainAlive = true
        usb = UsbPrinter(this)
        com.localprint.core.UsbShared.printer = usb
        bindViews()
        setupSettings()
        cleanupStaleTempFiles()
        // 日志落盘并保留上一次运行的尾部，便于排查“必须重启 App 才恢复”的卡死
        Diag.init(this)
        refreshStatus()
        // 启动时若打印机已在线且已授权，无感自动连接（首次使用未授权则等用户点按钮）
        autoConnect()
        val filter = android.content.IntentFilter().apply {
            addAction(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbStateReceiver, filter, android.content.Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbStateReceiver, filter)
        }
        handleIncoming(intent)
        // 列表不持久化，启动时上一轮转换出的中间 PDF 已无人引用，先清掉避免缓存无限增长
        io.execute {
            cacheDir.listFiles { f -> f.name.startsWith("docx_") && f.name.endsWith(".pdf") }
                ?.forEach { runCatching { it.delete() } }
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.let { handleIncoming(it) }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        // 回到前台时若打印机已在线且尚未连接，无感自动连接（覆盖后台期间错过广播的情况）
        autoConnect()
        // 回到前台时重读一次状态字节，避免显示拔线/休眠前缓存的旧状态
        if (usb.isOpen) loadDeviceInfo()
        ui.removeCallbacks(keepAlive)
        ui.postDelayed(keepAlive, 20_000)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(keepAlive)
    }

    /**
     * 空闲时每 20 秒发一次 GET_PORT_STATUS。
     * P1106 长时间不通信会进入深度休眠，USB 仍枚举但 bulk 管道不再取数据，
     * 此时只能断电重启；保持少量控制传输可以显著降低休眠概率。
     */
    private val keepAlive = object : Runnable {
        override fun run() {
            if (usb.isOpen && !printing) {
                io.execute { runCatching { usb.portStatus() } }
            }
            ui.postDelayed(this, 20_000)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) com.localprint.core.UsbShared.mainAlive = false
        runCatching { unregisterReceiver(usbStateReceiver) }
        previewPanel.release()
        if (isFinishing) {
            settingsDialog?.dismiss()
            settingsDialog = null
            usb.close()
            io.shutdownNow()
        }
    }

    /**
     * 插拔事件：
     * - 拔出：关闭连接并记住“曾连接”，界面立即刷新为断开，避免一直显示“已连接”。
     * - 接入：刷新状态后无感自动连接（首次插入连上、中途晃断恢复也重连）。
     */
    private val usbStateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            when (intent?.action) {
                android.hardware.usb.UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    Diag.log("usb", "系统广播：设备已拔出")
                    val wasOpen = usb.isOpen
                    // 只置标志，不在这里 close：打印线程可能正卡在 bulkTransfer 里，
                    // 跨线程关连接会损坏内核 USB 状态，导致重连后写“成功”却没送出去。
                    // 打印线程读到标志后会自己 close + 重连。
                    usb.markDetached()
                    if (wasOpen) hadConnection = true
                    refreshStatus()
                    // 打印中断连不弹窗打扰：打印引擎会在后台自动等待重连、从断点页重发；
                    // 只有非打印态（用户只是在浏览）才提示“打印机已断开”。
                    if (!printing) toast("打印机已断开")
                }
                android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    Diag.log("usb", "系统广播：设备已接入")
                    usb.markAttached()
                    refreshStatus()
                    autoConnect()
                }
            }
        }
    }

    private fun bindViews() {
        statusText = findViewById(R.id.statusText)
        statusDot = findViewById(R.id.statusDot)
        statusDetail = findViewById(R.id.statusDetail)
        btnConnect = findViewById(R.id.btnConnect)
        itemsContainer = findViewById(R.id.itemsContainer)
        emptyHint = findViewById(R.id.emptyHint)
        emptyPlus = findViewById(R.id.emptyPlus)
        emptyCard = findViewById(R.id.emptyCard)
        itemsCard = findViewById(R.id.itemsCard)
        btnPrint = findViewById(R.id.btnPrint)
        tvSummaryPrimary = findViewById(R.id.tvSummaryPrimary)
        tvSummarySecondary = findViewById(R.id.tvSummarySecondary)

        // 设置项全部放在底部面板里，主界面只在底部条显示摘要
        settingsView = layoutInflater.inflate(R.layout.dialog_print_settings, null, false)
        spPaper = settingsView.findViewById(R.id.spPaper)
        spOrientation = settingsView.findViewById(R.id.spOrientation)
        spQuality = settingsView.findViewById(R.id.spQuality)
        spLayout = settingsView.findViewById(R.id.spLayout)
        spLayoutOrder = settingsView.findViewById(R.id.spLayoutOrder)
        layoutOrderRow = settingsView.findViewById(R.id.layoutOrderRow)
        sbDensity = settingsView.findViewById(R.id.sbDensity)
        tvDensity = settingsView.findViewById(R.id.tvDensity)
        tvCopies = settingsView.findViewById(R.id.tvCopies)
        cbEcono = settingsView.findViewById(R.id.cbEcono)

        previewPanel = PreviewPanel(
            this,
            findViewById<View>(R.id.mainScroll).rootView,
            { items.toList() },
            { currentSettings() },
            onSelectionChanged = { target ->
                if (selectedItem !== target) {
                    selectedItem = target
                    renderItems()
                }
            },
            onOpenOptions = { target, pageIndex -> showItemOptions(target, pageIndex) }
        )

        btnConnect.setOnClickListener { connect() }
        findViewById<View>(R.id.btnAddImage).setOnClickListener { launchImagePicker() }
        findViewById<View>(R.id.btnAddPdf).setOnClickListener { pickPdf.launch(arrayOf("application/pdf")) }
        findViewById<View>(R.id.btnAddWord).setOnClickListener { pickWord.launch(arrayOf("*/*")) }
        findViewById<View>(R.id.btnAddMore).setOnClickListener { anchor ->
            showAddMenu(anchor)
        }
        findViewById<View>(R.id.btnSettings).setOnClickListener { showSettings() }
        btnPrint.setOnClickListener { startPrint() }
        settingsView.findViewById<View>(R.id.btnSettingsDone).setOnClickListener {
            settingsDialog?.dismiss()
        }
        settingsView.findViewById<View>(R.id.btnCopiesPlus).setOnClickListener {
            setCopies(copies + 1)
        }
        settingsView.findViewById<View>(R.id.btnCopiesMinus).setOnClickListener {
            setCopies(copies - 1)
        }
        tvCopies.setOnClickListener { showCopiesDialog() }
        findViewById<View>(R.id.btnTopMore).setOnClickListener { showTopMenu(it) }
    }

    /** 启动时清掉上次失败/取消遗留的 Word 中间 PDF，避免缓存目录无限增长。 */
    private fun cleanupStaleTempFiles() {
        runCatching {
            cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name.startsWith("docx_") && f.name.endsWith(".pdf")) {
                    f.delete()
                }
            }
        }
    }

    private fun setupSettings() {        // 每次重新打开 APP 都恢复默认参数：纸张/方向/质量/浓度/省墨/份数/布局。
        // 只重置这些打印参数键，不整文件 clear，避免误清以后新增的其它设置。
        prefs.edit()
            .remove("paper").remove("orient").remove("quality")
            .remove("density").remove("econo").remove("copies")
            .remove("layout").remove("layoutOrder")
            .apply()
        spPaper.adapter = adapter(PaperSize.values().map { it.label })
        spOrientation.adapter = adapter(Orientation.values().map { it.label })
        spQuality.adapter = adapter(Quality.values().map { it.label })
        // 展开时用整纸格线和页序数字展示布局；收起后仍显示“2 版/张”等摘要。
        spLayout.adapter = LayoutChoiceAdapter(
            this,
            listOf("单张", "2 版/张", "4 版/张", "6 版/张", "8 版/张", "9 版/张"),
            { layoutIconLandscape() },
            { spLayoutOrder.selectedItemPosition == 1 }
        )
        spLayoutOrder.adapter = adapter(listOf("先横后竖", "先竖后横"))

        spPaper.setSelection(prefs.getInt("paper", 0).coerceIn(0, PaperSize.values().size - 1))
        spOrientation.setSelection(prefs.getInt("orient", 0).coerceIn(0, 2))
        spQuality.setSelection(prefs.getInt("quality", Quality.HIGH.ordinal).coerceIn(0, 1))

        val density = prefs.getInt("density", 3).coerceIn(1, 5)
        sbDensity.progress = density - 1
        tvDensity.text = density.toString()
        sbDensity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                tvDensity.text = (p + 1).toString()
                if (fromUser) updateSummary()
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        cbEcono.isChecked = prefs.getBoolean("econo", false)
        cbEcono.setOnCheckedChangeListener { _, _ -> updateSummary() }
        setCopies(prefs.getInt("copies", 1))

        val onChange = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long
            ) {
                previewPanel.refresh()
                updateSummary()
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        spPaper.onItemSelectedListener = onChange
        spOrientation.onItemSelectedListener = onChange
        spQuality.onItemSelectedListener = onChange
        spLayout.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long
            ) {
                // 版序只在拼版时有意义
                layoutOrderRow.visibility = if (position > 0) View.VISIBLE else View.GONE
                previewPanel.refresh()
                updateSummary()
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        spLayoutOrder.onItemSelectedListener = onChange
        updateSummary()
    }

    private fun adapter(labels: List<String>): ArrayAdapter<String> =
        ArrayAdapter(this, R.layout.spinner_value, labels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

    private fun setCopies(v: Int) {
        copies = v.coerceIn(1, 99)
        tvCopies.text = copies.toString()
        prefs.edit().putInt("copies", copies).apply()
        updateSummary()
    }

    /** 点击份数数字直接输入，和 +/- 按钮写入同一个 copies。 */
    private fun showCopiesDialog() {
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(copies.toString())
            setSelection(text.length)
            hint = "1-99"
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("打印份数")
            .setView(input)
            .setPositiveButton("确定", null)
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val v = input.text.toString().trim().toIntOrNull()
                if (v == null || v !in 1..99) {
                    toast("请输入 1 到 99 之间的份数")
                    return@setOnClickListener
                }
                setCopies(v)
                dlg.dismiss()
            }
        }
        dlg.show()
        input.requestFocus()
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    }

    /** 布局示意图也跟随整批纸向；AUTO 用首页原始缩略图的方向，不看条目旋转。 */
    private fun layoutIconLandscape(): Boolean {
        val orientation = Orientation.values()[spOrientation.selectedItemPosition.coerceIn(0, 2)]
        if (orientation != Orientation.AUTO) return orientation == Orientation.LANDSCAPE
        val first = items.firstOrNull { it.selectedPages().isNotEmpty() } ?: return false
        val thumb = first.thumb ?: return false
        return !thumb.isRecycled && thumb.width.toFloat() / thumb.height.toFloat() > 1.02f
    }

    /** 当前布局版数（1=单张）。 */
    private fun layoutPages(): Int =
        com.localprint.core.SheetLayout.SUPPORTED[
            spLayout.selectedItemPosition.coerceIn(0, com.localprint.core.SheetLayout.SUPPORTED.size - 1)
        ]

    /** 底部操作条上的两行设置摘要。 */
    private fun updateSummary() {
        (spLayout.adapter as? LayoutChoiceAdapter)?.notifyDataSetChanged()
        val paper = PaperSize.values()[spPaper.selectedItemPosition.coerceIn(0, PaperSize.values().size - 1)]
        val orient = Orientation.values()[spOrientation.selectedItemPosition.coerceIn(0, 2)]
        val quality = Quality.values()[spQuality.selectedItemPosition.coerceIn(0, 1)]
        val n = layoutPages()
        tvSummaryPrimary.text = "${paper.name} · ${orient.label} · ${quality.label.substringBefore(" ")}" +
            if (n > 1) " · ${n}版/张" else ""
        tvSummarySecondary.text = "浓度 ${sbDensity.progress + 1} · $copies 份" +
            if (cbEcono.isChecked) " · 省墨" else " · 点此设置"
    }

    /** 打印按钮三态：未添加 / 未连接 / 可打印 / 打印中。 */
    private fun updatePrintButton() {
        if (printing) {
            btnPrint.isEnabled = false
            btnPrint.alpha = 0.7f
            btnPrint.text = "打印中…"
            return
        }
        if (items.isEmpty()) {
            btnPrint.isEnabled = false
            btnPrint.alpha = 0.45f
            btnPrint.text = "打印"
            return
        }
        btnPrint.isEnabled = true
        btnPrint.alpha = 1f
        btnPrint.text = if (usb.isOpen) "打印" else "连接打印机"
    }

    private fun showSettings() {
        updateSummary()
        val dlg = settingsDialog ?: Dialog(this).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(settingsView)
            setCanceledOnTouchOutside(true)
            window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                setGravity(Gravity.BOTTOM)
                setWindowAnimations(R.style.SheetAnimation)
                setLayout(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT
                )
            }
            setOnShowListener {
                window?.apply {
                    setGravity(Gravity.BOTTOM)
                    setLayout(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.WRAP_CONTENT
                    )
                }
            }
            settingsDialog = this
        }
        // 延迟一帧再弹，避免触发弹窗的那次点击被当成“点击外部”而立刻关闭
        ui.postDelayed({ dlg.show() }, 120)
    }

    private fun showAddMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, "添加图片")
            menu.add(0, 2, 1, "添加 PDF")
            menu.add(0, 3, 2, "添加 Word")
            setOnMenuItemClickListener { m ->
                when (m.itemId) {
                    1 -> launchImagePicker()
                    2 -> pickPdf.launch(arrayOf("application/pdf"))
                    3 -> pickWord.launch(arrayOf("*/*"))
                }
                true
            }
            show()
        }
    }

    // ------------------------------------------------------------- printer

    private fun refreshStatus() {
        val d = usb.preferredPrinter()
        device = d
        if (d == null) {
            // 线一直在但设备已不可见（休眠掉线/拔出）：必须主动关闭旧连接，否则界面会一直显示“已连接”。
            // 打印中不在这里关：可能与打印线程的 bulkTransfer 竞态，损坏内核 USB 状态。
            // 打印中的掉线由 markDetached 标志 + 打印引擎自行 close + 重连处理。
            if (usb.isOpen && !printing) {
                Diag.log("usb", "设备已不可见，关闭连接")
                usb.close()
            }
            statusText.text = getString(R.string.printer_disconnected)
            statusDot.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#9AA3AD"))
            statusDetail.visibility = View.GONE
            btnConnect.text = getString(R.string.connect)
            btnConnect.isEnabled = true
            updatePrintButton()
            return
        }
        if (usb.isOpen) {
            statusText.text = "HP P1106 · 已连接"
            statusDot.backgroundTintList = ColorStateList.valueOf(getColor(R.color.ok))
            statusDetail.visibility = View.GONE
            btnConnect.text = getString(R.string.reconnect)
        } else {
            statusText.text = "已发现打印机，等待连接"
            statusDot.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#E0A030"))
            statusDetail.visibility = View.VISIBLE
            statusDetail.text = "USB ${d.vendorId.toString(16)}:${d.productId.toString(16)} · ${d.deviceName}"
            btnConnect.text = getString(R.string.connect)
        }
        btnConnect.isEnabled = true
        updatePrintButton()
    }

    /**
     * 无感自动连接：检测到打印机且尚未连接时自动发起。
     * 仅有授权时才静默连接——未授权会弹系统授权框，那种情况留给用户点按钮，
     * 避免每次启动/每次插拔都弹窗打扰。
     */
    private fun autoConnect() {
        if (connecting || printing || isFinishing) return
        if (usb.isOpen) return
        val d = usb.preferredPrinter() ?: return
        if (!usb.hasPermission(d)) {
            // 未授权：界面显示“等待连接”，由用户点按钮触发授权
            refreshStatus()
            return
        }
        Diag.log("usb", if (hadConnection) "自动重连（设备恢复）" else "自动连接（设备接入）")
        connect()
    }

    private fun connect() {
        if (connecting || printing) return
        // 已连接时再点按钮 = 真正重连一次
        if (usb.isOpen) {
            reconnect()
            return
        }
        val d = usb.preferredPrinter()
        if (d == null) {
            toast("未检测到打印机，请检查 OTG 线与 USB 方口线")
            return
        }
        connecting = true
        btnConnect.isEnabled = false
        if (usb.hasPermission(d)) {
            openDevice(d)
        } else {
            usb.requestPermission(d) { granted ->
                ui.post {
                    if (granted) {
                        // openDevice 负责在结束时复位 connecting / 按钮状态
                        openDevice(d)
                    } else {
                        connecting = false
                        btnConnect.isEnabled = true
                        refreshStatus()
                        toast("USB 权限被拒绝")
                    }
                }
            }
        }
    }

    private fun openDevice(d: UsbDevice) {
        btnConnect.isEnabled = false
        io.execute {
            val err = usb.open(d)
            ui.post {
                connecting = false
                btnConnect.isEnabled = true
                if (err != null) {
                    toast(err)
                    refreshStatus()
                } else {
                    hadConnection = true
                    refreshStatus()
                    loadDeviceInfo()
                }
            }
        }
    }

    /**
     * 真正发起一次重连（顶栏“重新连接”按钮单击）：
     * 1) 清打印机异常状态——UsbPrinter.recover 先探测 bulk 管道，管道好就不动，
     *    只有管道已坏才发软复位 + SET_INTERFACE + 重开，绝不弄坏好管道；
     * 2) 复位 App 侧连接状态（close）；
     * 3) 重新打开设备、claim 接口，与打印机同步端点状态。
     */
    private fun reconnect() {
        if (connecting || printing) return
        connecting = true
        btnConnect.isEnabled = false
        statusText.text = "正在重连…"
        io.execute {
            if (usb.isOpen) {
                val report = runCatching { usb.recover() }
                    .getOrElse { "recover 异常：${it.message ?: it.javaClass.simpleName}" }
                Diag.log("reconnect", report.replace('\n', ' '))
            }
            usb.close()
            val d = usb.preferredPrinter()
            val err = if (d == null) "未检测到打印机，请检查 OTG 线与 USB 方口线" else usb.open(d)
            ui.post {
                connecting = false
                btnConnect.isEnabled = true
                refreshStatus()
                if (err != null) {
                    toast(err)
                } else {
                    hadConnection = true
                    loadDeviceInfo()
                    toast("已重新连接")
                }
            }
        }
    }

    private fun loadDeviceInfo() {
        io.execute {
            val id = usb.deviceId()
            val st = usb.portStatus()
            ui.post {
                if (id == null && st == null) {
                    Diag.log("usb", "状态读取失败")
                    statusDetail.visibility = View.VISIBLE
                    statusDetail.text = "HP LaserJet Pro P1106 · 状态未知（读取失败）"
                    return@post
                }
                statusDetail.visibility = View.VISIBLE
                val sb = StringBuilder()
                sb.append("HP LaserJet Pro P1106")
                if (st != null) sb.append(" · ").append(usb.describeStatus(st))
                if (!id.isNullOrBlank()) {
                    val model = Regex("MODEL:\\s*([^;]+)").find(id)?.groupValues?.getOrNull(1)
                    if (model != null) sb.append("\n").append(model.trim())
                }
                statusDetail.text = sb.toString()
            }
        }
    }

    // ----------------------------------------------------------- adding items

    private fun addItem(uri: Uri, kind: ItemKind) {
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val name = queryName(uri) ?: uri.lastPathSegment ?: "未命名"
        when (kind) {
            ItemKind.IMAGE -> {
                val item = PrintItem(ItemKind.IMAGE, uri, name, 1)
                items.add(item)
                openItem(item, scrollToPanel = false)
            }
            ItemKind.PDF -> {
                val count = pdfPageCount(uri)
                if (count <= 0) {
                    toast("无法打开 PDF：$name")
                    return
                }
                val item = PrintItem(ItemKind.PDF, uri, name, count)
                items.add(item)
                openItem(item, scrollToPanel = false)
            }
            ItemKind.WORD -> {
                if (name.endsWith(".doc", true) && !name.endsWith(".docx", true)) {
                    toast("不支持旧版 .doc，请另存为 .docx 后再试")
                    return
                }
                if (!name.endsWith(".docx", true) && !name.endsWith(".docm", true)) {
                    toast("请选择 .docx 文件")
                    return
                }
                convertWord(uri, name)
            }
        }
    }

    private fun convertWord(uri: Uri, name: String) {
        val dlg = progressDialog("正在解析 Word 文档…")
        dlg.show()
        io.execute {
            val out = File(cacheDir, "docx_${System.currentTimeMillis()}.pdf")
            try {
                val frame = Frame.of(PaperSize.A4, Quality.HIGH, false)
                val pages = DocxConverter.convert(this, uri, out, frame)
                val item = PrintItem(ItemKind.WORD, uri, name, pages, pdfFile = out)
                ui.post {
                    dlg.dismiss()
                    items.add(item)
                    openItem(item, scrollToPanel = false)
                }
            } catch (t: Throwable) {
                runCatching { out.delete() }
                ui.post {
                    dlg.dismiss()
                    toast("Word 解析失败：${t.message ?: t.javaClass.simpleName}")
                }
            }
        }
    }

    private fun pdfPageCount(uri: Uri): Int = try {
        contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            PdfRenderer(pfd).use { it.pageCount }
        } ?: 0
    } catch (t: Throwable) {
        0
    }

    private fun queryName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
    } catch (t: Throwable) {
        null
    }

    // ------------------------------------------------------------ thumbnails

    private fun loadThumb(item: PrintItem, target: ImageView) {
        target.tag = item
        item.thumb?.let {
            target.setImageBitmap(it)
            return
        }
        io.execute {
            val bmp = thumbOf(item)
            ui.post {
                if (target.tag !== item) {
                    bmp?.recycle()
                    return@post
                }
                if (bmp != null) {
                    item.thumb = bmp
                    target.setImageBitmap(bmp)
                }
            }
        }
    }

    /**
     * 列表缩略图与主预览/打印同源：图片走同一个 ImageLoader.enhanced，
     * 文档按 encodePage 的方式只补 native 锐化，避免"首页看的是原图、
     * 弹窗和打印是增强后的图"这种各窗口不一致。
     */
    private fun thumbOf(item: PrintItem): Bitmap? = try {
        when (item.kind) {
            ItemKind.IMAGE -> ImageLoader.loadSmall(this, item.uri, 320)
                ?.let { ImageLoader.enhanced(it, item.sharpen) }
            ItemKind.PDF -> contentResolver.openFileDescriptor(item.uri, "r")
                ?.let { pdfThumb(it) }
                ?.let { sharpenThumb(it, item.sharpen) }
            ItemKind.WORD -> item.pdfFile?.let {
                pdfThumb(android.os.ParcelFileDescriptor.open(
                    it, android.os.ParcelFileDescriptor.MODE_READ_ONLY))
            }?.let { sharpenThumb(it, item.sharpen) }
        }
    } catch (t: Throwable) {
        null
    }

    private fun sharpenThumb(bmp: Bitmap, sharpen: Int): Bitmap {
        if (sharpen > 0) ImageLoader.applyDocumentSharpen(bmp, sharpen)
        return bmp
    }

    private fun pdfThumb(pfd: android.os.ParcelFileDescriptor): Bitmap? = try {
        PdfRenderer(pfd).use { r ->
            if (r.pageCount <= 0) null else r.openPage(0).use { p ->
                val w = 160
                val h = (w * p.height.toFloat() / p.width).roundToInt().coerceAtLeast(1)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                Canvas(bmp).drawColor(Color.WHITE)
                val s = minOf(w.toFloat() / p.width, h.toFloat() / p.height)
                val m = android.graphics.Matrix().apply {
                    setScale(s, s)
                    postTranslate((w - p.width * s) / 2f, (h - p.height * s) / 2f)
                }
                p.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                bmp
            }
        }
    } catch (t: Throwable) {
        null
    } finally {
        // PdfRenderer 只销毁自己的渲染器，文件描述符仍由调用方负责关闭；
        // 缩略图会随列表反复重绘，漏关会耗尽 fd 上限。
        runCatching { pfd.close() }
    }

    // ------------------------------------------------------------ list view

    private fun renderItems() {
        val hasItems = items.isNotEmpty()
        // 添加入口常驻：有内容时收起大号「＋」与提示，只保留三个添加按钮
        emptyCard.visibility = View.VISIBLE
        emptyPlus.visibility = if (hasItems) View.GONE else View.VISIBLE
        emptyHint.visibility = if (hasItems) View.GONE else View.VISIBLE
        val density = resources.displayMetrics.density
        val padV = ((if (hasItems) 12 else 22) * density).toInt()
        emptyCard.setPadding((16 * density).toInt(), padV, (16 * density).toInt(), padV)
        itemsCard.visibility = if (hasItems) View.VISIBLE else View.GONE
        itemsContainer.removeAllViews()
        val inflater = LayoutInflater.from(this)
        items.forEach { item ->
            val row = inflater.inflate(R.layout.item_document, itemsContainer, false)
            val badge = row.findViewById<TextView>(R.id.tvBadge)
            val tvName = row.findViewById<TextView>(R.id.tvName)
            val tvMeta = row.findViewById<TextView>(R.id.tvMeta)
            val btnMore = row.findViewById<TextView>(R.id.btnMore)
            val thumbBox = row.findViewById<View>(R.id.thumbBox)
            val ivThumb = row.findViewById<ImageView>(R.id.ivThumb)
            val selBar = row.findViewById<View>(R.id.selBar)

            badge.text = when (item.kind) {
                ItemKind.PDF -> "PDF"
                ItemKind.WORD -> "DOC"
                ItemKind.IMAGE -> "IMG"
            }
            badge.backgroundTintList = ColorStateList.valueOf(
                when (item.kind) {
                    ItemKind.PDF -> Color.parseColor("#B3261E")
                    ItemKind.WORD -> Color.parseColor("#1F5FBF")
                    ItemKind.IMAGE -> Color.parseColor("#2E7D5B")
                }
            )
            tvName.text = item.displayName
            tvMeta.text = buildString {
                append(PageRange.describe(item.selection, item.pageCount))
                append(" · ").append(item.fit.label)
                if (item.rotate != 0) append(" · 旋转 ").append(item.rotate).append("°")
                if (item.sharpen > 0) append(" · 锐化 ").append(item.sharpen)
                item.orientation?.let {
                    if (it != Orientation.AUTO) append(" · ").append(it.label)
                }
                val zoomed = (0 until item.pageCount).map { item.scaleFor(it) }.filter { it != 1f }
                if (zoomed.isNotEmpty()) {
                    append(" · 缩放 ")
                    append(if (zoomed.size == item.pageCount) {
                        "${(zoomed.first() * 100).roundToInt()}%"
                    } else {
                        "${zoomed.size} 页已调整"
                    })
                }
            }

            val selected = item === selectedItem
            selBar.visibility = if (selected) View.VISIBLE else View.INVISIBLE
            if (selected) {
                row.setBackgroundResource(R.drawable.bg_row_selected)
                row.backgroundTintList = null
            } else {
                row.setBackgroundResource(R.drawable.bg_card)
                row.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#F7F9FC"))
            }

            // 单击 = 选中并预览；双击 = 进入该项的选项页
            thumbBox.setOnClickListener { onItemTap(item) }
            row.setOnClickListener { onItemTap(item) }
            btnMore.setOnClickListener { showItemMenu(it, item) }
            loadThumb(item, ivThumb)
            itemsContainer.addView(row)
        }
        updatePrintButton()
    }

    private var lastTapItem: PrintItem? = null
    private var lastTapAt = 0L

    /**
     * First tap selects the item and previews it; a second tap on the same row
     * within 350 ms opens its options sheet.
     */
    private fun onItemTap(item: PrintItem) {
        val now = android.os.SystemClock.uptimeMillis()
        val isDouble = item === lastTapItem && now - lastTapAt < 350
        lastTapItem = if (isDouble) null else item
        lastTapAt = now
        if (isDouble) showItemOptions(item) else openItem(item)
    }

    /**
     * Opens [item] in the main preview. Taps leave the scroll position alone so
     * a following tap of a double-tap still lands on the same row.
     */
    private fun openItem(item: PrintItem, scrollToPanel: Boolean? = null) {
        selectedItem = item
        renderItems()
        // 选中即主窗口预览；双击行或「⋯」进入选项页
        previewPanel.bind(item, scrollToPanel)
    }

    private fun showItemMenu(anchor: View, item: PrintItem) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, if (item.kind == ItemKind.IMAGE) "图片选项" else "文档选项")
            menu.add(0, 3, 2, "移除")
            setOnMenuItemClickListener { m ->
                when (m.itemId) {
                    1 -> showItemOptions(item)
                    3 -> confirmRemove(item)
                }
                true
            }
            show()
        }
    }

    private fun confirmRemove(item: PrintItem) {
        AlertDialog.Builder(this)
            .setTitle("移除内容")
            .setMessage("确定移除「${item.displayName}」吗？")
            .setPositiveButton("移除") { _, _ ->
                if (previewPanel.boundItem === item) previewPanel.close()
                if (selectedItem === item) selectedItem = null
                items.remove(item)
                // Word 的中间 PDF 只服务于这一个条目，移除时一并删除
                item.pdfFile?.let { runCatching { it.delete() } }
                renderItems()
                // 移除的即使不是当前绑定条目，也可能改变 AUTO 首页或 N-up 整纸内容。
                previewPanel.refresh()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private data class ItemOptionsDraft(
        var fit: FitMode,
        var rotate: Int,
        var sharpen: Int,
        var orientation: Orientation,
        val pageScales: MutableMap<Int, Float>,
        var selection: IntArray?,
        /** 打印范围三选一：R.id.rbAll / R.id.rbRange / R.id.rbPages，默认全部。 */
        var rangeMode: Int,
        var from: String,
        var to: String,
        var pages: String
    ) {
        fun toPreviewOptions(): ItemPreviewOptions = ItemPreviewOptions(
            fit = fit,
            rotate = rotate,
            sharpen = sharpen,
            orientation = orientation,
            pageScales = pageScales.toMap()
        )
    }

    private data class ItemOptionsSnapshot(
        val pages: List<JobPageRef<PrintItem>>,
        val options: Map<PrintItem, ItemPreviewOptions>
    )

    /**
     * Options sheet for every item kind. Images reuse the decoded bitmap,
     * PDF/Word render page 1 through PdfPageSource with the same fit / rotate /
     * sharpen controls. 多页文档的页码范围也在这里设置（原"⋯"菜单入口已并入）。
     */
    private fun showItemOptions(item: PrintItem, initialPage: Int? = null) {
        selectedItem = item
        renderItems()
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_image_options, null, false)
        val previewIv = view.findViewById<ImageView>(R.id.ivPreview)
        val tvOptZoom = view.findViewById<TextView>(R.id.tvOptZoom)
        val rgFit = view.findViewById<android.widget.RadioGroup>(R.id.rgFit)
        val rgOrient = view.findViewById<android.widget.RadioGroup>(R.id.rgOrient)
        val sbSharpen = view.findViewById<SeekBar>(R.id.sbSharpen)
        val tvSharpen = view.findViewById<TextView>(R.id.tvSharpen)
        val tvRotate = view.findViewById<TextView>(R.id.tvRotate)
        val btnRotate = view.findViewById<View>(R.id.btnRotate)
        val sbOptZoom = view.findViewById<SeekBar>(R.id.sbOptZoom)
        val rgMode = view.findViewById<android.widget.RadioGroup>(R.id.rgMode)
        val etFrom = view.findViewById<EditText>(R.id.etFrom)
        val etTo = view.findViewById<EditText>(R.id.etTo)
        val etPages = view.findViewById<EditText>(R.id.etPages)
        val rowRange = view.findViewById<View>(R.id.rowRange)
        val pageRangeSection = view.findViewById<View>(R.id.pageRangeSection)
        val tvRangeInfo = view.findViewById<TextView>(R.id.tvRangeInfo)

        val drafts = LinkedHashMap<PrintItem, ItemOptionsDraft>()
        val previewSnapshot = java.util.concurrent.atomic.AtomicReference(
            ItemOptionsSnapshot(emptyList(), emptyMap())
        )
        fun draftFor(target: PrintItem): ItemOptionsDraft = drafts.getOrPut(target) {
            val selection = target.selection?.copyOf()
            val sorted = selection?.distinct()?.sorted()
            // 连续段回到"范围"，非连续（如 1,3,5）回到"指定页面"，空选择回到"全部"。
            val contiguous = sorted != null && sorted.isNotEmpty() &&
                sorted.last() - sorted.first() + 1 == sorted.size
            val mode = when {
                sorted == null || sorted.isEmpty() -> R.id.rbAll
                contiguous -> R.id.rbRange
                else -> R.id.rbPages
            }
            ItemOptionsDraft(
                fit = target.fit,
                rotate = target.rotate,
                sharpen = target.sharpen,
                orientation = target.orientation ?: Orientation.AUTO,
                pageScales = target.pageScales.toMutableMap(),
                selection = selection,
                rangeMode = mode,
                from = sorted?.firstOrNull()?.toString().orEmpty(),
                to = sorted?.lastOrNull()?.toString().orEmpty(),
                pages = if (mode == R.id.rbPages) sorted!!.joinToString(",") else ""
            )
        }

        /** 草稿页序只由 UI 线程计算；无效输入沿用该草稿上一份有效范围。 */
        fun selectedPagesFor(target: PrintItem): List<Int> {
            val draft = drafts[target] ?: return target.selectedPages()
            if (target.pageCount <= 1) return if (target.pageCount == 1) listOf(0) else emptyList()
            when (draft.rangeMode) {
                R.id.rbAll -> return (0 until target.pageCount).toList()
                R.id.rbPages -> {
                    val parsed = PageRange.parse(draft.pages, target.pageCount, strict = true)
                        ?: return draft.selection?.map { it - 1 } ?: target.selectedPages()
                    draft.selection = parsed
                    return parsed.map { it - 1 }
                }
            }
            val fromText = draft.from.trim()
            val toText = draft.to.trim()
            val from = fromText.toIntOrNull()
            val to = toText.toIntOrNull()
            if ((fromText.isNotEmpty() && from == null) ||
                (toText.isNotEmpty() && to == null) || (from == null && to == null)
            ) {
                return draft.selection?.map { it - 1 } ?: target.selectedPages()
            }
            val a = (from ?: 1).coerceIn(1, target.pageCount)
            val b = (to ?: target.pageCount).coerceIn(1, target.pageCount)
            val selection = (minOf(a, b)..maxOf(a, b)).toList()
            draft.selection = selection.toIntArray()
            return selection.map { it - 1 }
        }

        /** 一次性冻结页序和全部参数，渲染线程不再访问可变草稿。 */
        fun refreshPreviewSnapshot() {
            val pages = JobPages.of(items.toList()) { selectedPagesFor(it) }
            val options = items.toList().associateWith { target ->
                drafts[target]?.toPreviewOptions() ?: ItemPreviewOptions.from(target)
            }
            previewSnapshot.set(ItemOptionsSnapshot(pages, options))
        }

        var activeItem: PrintItem? = null
        var activePage = 0
        var preview: ImageOptionsPreview? = null
        var previewGeneration = 0
        var syncingControls = false

        // 本面板使用独立的设置副本；条目横/竖只作用于内容，全局纸向保持不变
        val dlgSettings = currentSettings()
        val dlg = AlertDialog.Builder(this)
            .setTitle(if (item.kind == ItemKind.IMAGE) "图片打印选项" else "文档打印选项")
            .setView(view)
            .setPositiveButton("确定", null)
            .setNegativeButton("取消", null)
            .setNeutralButton("重置", null)
            .create()

        fun captureControls() {
            val target = activeItem ?: return
            val draft = drafts.getValue(target)
            preview?.let { draft.pageScales[activePage] = it.currentZoom }
            draft.rangeMode = rgMode.checkedRadioButtonId
            draft.from = etFrom.text.toString()
            draft.to = etTo.text.toString()
            draft.pages = etPages.text.toString()
        }

        fun syncControls(target: PrintItem, draft: ItemOptionsDraft) {
            syncingControls = true
            dlg.setTitle(if (target.kind == ItemKind.IMAGE) "图片打印选项" else "文档打印选项")
            when (draft.fit) {
                FitMode.FIT -> rgFit.check(R.id.rbFit)
                FitMode.FILL -> rgFit.check(R.id.rbFill)
                FitMode.STRETCH -> rgFit.check(R.id.rbStretch)
            }
            when (draft.orientation) {
                Orientation.PORTRAIT -> rgOrient.check(R.id.rbOrientPortrait)
                Orientation.LANDSCAPE -> rgOrient.check(R.id.rbOrientLandscape)
                else -> rgOrient.check(R.id.rbOrientAuto)
            }
            sbSharpen.progress = draft.sharpen
            tvSharpen.text = draft.sharpen.toString()
            tvRotate.text = "${draft.rotate}°"
            val zoom = draft.pageScales[activePage] ?: 1f
            sbOptZoom.progress = ((zoom * 100).roundToInt() - 30).coerceIn(0, 270)
            tvOptZoom.text = "${(zoom * 100).roundToInt()}%"

            val multiPage = target.pageCount > 1
            pageRangeSection.visibility = if (multiPage) View.VISIBLE else View.GONE
            tvRangeInfo.text = "共 ${target.pageCount} 页，默认打印全部"
            rgMode.check(draft.rangeMode)
            etFrom.setText(draft.from)
            etTo.setText(draft.to)
            etPages.setText(draft.pages)
            rowRange.visibility = if (draft.rangeMode == R.id.rbRange) View.VISIBLE else View.GONE
            etPages.visibility = if (draft.rangeMode == R.id.rbPages) View.VISIBLE else View.GONE
            syncingControls = false
        }

        fun activate(target: PrintItem, requestedPage: Int?) {
            captureControls()
            previewGeneration++
            preview?.release()
            preview = null

            activeItem = target
            val draft = draftFor(target)
            refreshPreviewSnapshot()
            val selectedPages = previewSnapshot.get().pages
                .filter { it.item === target }
                .map { it.pageIndex }
            activePage = requestedPage?.takeIf { it in selectedPages }
                ?: selectedPages.firstOrNull() ?: 0
            if (selectedItem !== target) {
                selectedItem = target
                renderItems()
            }
            syncControls(target, draft)
            val generation = previewGeneration
            val targetPage = activePage

            if (target.kind == ItemKind.IMAGE) {
                io.execute {
                    val bmp = ImageLoader.loadSmall(this, target.uri, 1600)
                    ui.post {
                        if (generation != previewGeneration || activeItem !== target || !dlg.isShowing) {
                            bmp?.recycle()
                            return@post
                        }
                        if (bmp == null) {
                            toast("无法读取该图片")
                            return@post
                        }
                        preview = ImageOptionsPreview(
                            this, previewIv, bmp, { dlgSettings },
                            draft.fit, draft.rotate, draft.pageScales[targetPage] ?: 1f,
                            sharpen = draft.sharpen,
                            contentOrientation = draft.orientation,
                            sheetLandscapeProvider = { src, index, settings ->
                                resolveSheetLandscape(
                                    settings, target, index, src,
                                    jobPages = previewSnapshot.get().pages
                                )
                            },
                            targetItem = target,
                            jobPagesProvider = { previewSnapshot.get().pages },
                            jobSourceOpener = { cellItem, options ->
                                openPreviewJobSource(cellItem, options)
                            },
                            cellOptionsProvider = { cellItem ->
                                previewSnapshot.get().options.getValue(cellItem)
                            },
                            onPageSelected = { ref ->
                                if (generation == previewGeneration && dlg.isShowing) {
                                    activate(ref.item, ref.pageIndex)
                                }
                            }
                        ) { z ->
                            if (generation == previewGeneration &&
                                activeItem === target && activePage == targetPage
                            ) {
                                tvOptZoom.text = "${(z * 100).roundToInt()}%"
                                draft.pageScales[targetPage] = z
                                refreshPreviewSnapshot()
                            }
                        }
                    }
                }
            } else {
                preview = ImageOptionsPreview(
                    this, previewIv, null, { dlgSettings },
                    draft.fit, draft.rotate, draft.pageScales[targetPage] ?: 1f,
                    sourceFactory = { f, r -> openItemSource(target, f, r) },
                    sharpen = draft.sharpen,
                    pageIndex = targetPage,
                    contentOrientation = draft.orientation,
                    sheetLandscapeProvider = { src, index, settings ->
                        resolveSheetLandscape(
                            settings, target, index, src,
                            jobPages = previewSnapshot.get().pages
                        )
                    },
                    targetItem = target,
                    jobPagesProvider = { previewSnapshot.get().pages },
                    jobSourceOpener = { cellItem, options ->
                        openPreviewJobSource(cellItem, options)
                    },
                    cellOptionsProvider = { cellItem ->
                        previewSnapshot.get().options.getValue(cellItem)
                    },
                    onPageSelected = { ref ->
                        if (generation == previewGeneration && dlg.isShowing) {
                            activate(ref.item, ref.pageIndex)
                        }
                    }
                ) { z ->
                    if (generation == previewGeneration &&
                        activeItem === target && activePage == targetPage
                    ) {
                        tvOptZoom.text = "${(z * 100).roundToInt()}%"
                        draft.pageScales[targetPage] = z
                        refreshPreviewSnapshot()
                    }
                }
            }
        }

        sbOptZoom.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) {
                if (!u || syncingControls) return
                val z = (p + 30) / 100f
                activeItem?.let { drafts.getValue(it).pageScales[activePage] = z }
                tvOptZoom.text = "${(z * 100).roundToInt()}%"
                preview?.setZoom(z)
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        rgFit.setOnCheckedChangeListener { _, id ->
            if (!syncingControls) {
                activeItem?.let { target ->
                    val draft = drafts.getValue(target)
                    draft.fit = when (id) {
                        R.id.rbFill -> FitMode.FILL
                        R.id.rbStretch -> FitMode.STRETCH
                        else -> FitMode.FIT
                    }
                    refreshPreviewSnapshot()
                    preview?.setFit(draft.fit)
                }
            }
        }
        rgOrient.setOnCheckedChangeListener { _, id ->
            if (!syncingControls) {
                activeItem?.let { target ->
                    val draft = drafts.getValue(target)
                    draft.orientation = when (id) {
                        R.id.rbOrientPortrait -> Orientation.PORTRAIT
                        R.id.rbOrientLandscape -> Orientation.LANDSCAPE
                        // 第一层只决定内容在自己的页面/格子里的横竖，不能改变整批纸张。
                        else -> Orientation.AUTO
                    }
                    refreshPreviewSnapshot()
                    preview?.setContentOrientation(draft.orientation)
                }
            }
        }
        sbSharpen.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) {
                if (syncingControls) return
                val target = activeItem ?: return
                val draft = drafts.getValue(target)
                draft.sharpen = p
                tvSharpen.text = p.toString()
                refreshPreviewSnapshot()
                if (u) preview?.setSharpen(p)
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        btnRotate.setOnClickListener {
            val target = activeItem ?: return@setOnClickListener
            val draft = drafts.getValue(target)
            draft.rotate = (draft.rotate + 90) % 360
            tvRotate.text = "${draft.rotate}°"
            refreshPreviewSnapshot()
            preview?.setRotate(draft.rotate)
        }
        rgMode.setOnCheckedChangeListener { _, _ ->
            if (syncingControls) return@setOnCheckedChangeListener
            val target = activeItem ?: return@setOnCheckedChangeListener
            captureControls()
            activate(target, activePage)
        }
        val rangeWatcher = object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (syncingControls) return
                val target = activeItem ?: return
                val draft = drafts.getValue(target)
                draft.rangeMode = rgMode.checkedRadioButtonId
                draft.from = etFrom.text.toString()
                draft.to = etTo.text.toString()
                draft.pages = etPages.text.toString()
                refreshPreviewSnapshot()
                val selectedPages = previewSnapshot.get().pages
                    .filter { it.item === target }
                    .map { it.pageIndex }
                if (activePage !in selectedPages) {
                    activate(target, selectedPages.firstOrNull())
                } else {
                    preview?.refresh()
                }
            }
        }
        etFrom.addTextChangedListener(rangeWatcher)
        etTo.addTextChangedListener(rangeWatcher)
        etPages.addTextChangedListener(rangeWatcher)

        dlg.setOnDismissListener {
            previewGeneration++
            preview?.release()
            preview = null
            val target = activeItem
            if (target != null && items.contains(target) &&
                (previewPanel.boundItem !== target || previewPanel.boundPage != activePage)
            ) {
                previewPanel.bind(target, scrollToPanel = null, initialPage = activePage)
            }
        }
        // 自己接管"确定"：先验证所有草稿，任何一项无效都不写回。
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val target = activeItem ?: return@setOnClickListener
                val draft = drafts.getValue(target)
                draft.fit = FitMode.FIT
                draft.rotate = 0
                draft.sharpen = 0
                draft.orientation = Orientation.AUTO
                draft.pageScales.clear()
                draft.selection = null
                draft.rangeMode = R.id.rbAll
                draft.from = ""
                draft.to = ""
                draft.pages = ""
                refreshPreviewSnapshot()
                syncControls(target, draft)
                preview?.reset()
            }
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                captureControls()
                val selections = HashMap<PrintItem, IntArray?>()
                for ((target, draft) in drafts) {
                    var newSelection: IntArray? = null
                    if (target.pageCount > 1 && draft.rangeMode == R.id.rbRange) {
                        val fromText = draft.from.trim()
                        val toText = draft.to.trim()
                        val from = fromText.toIntOrNull()
                        val to = toText.toIntOrNull()
                        if ((fromText.isNotEmpty() && from == null) ||
                            (toText.isNotEmpty() && to == null)
                        ) {
                            if (activeItem !== target) activate(target, null)
                            toast("页码必须是数字")
                            return@setOnClickListener
                        }
                        if (from == null && to == null) {
                            if (activeItem !== target) activate(target, null)
                            toast("请填写起始或结束页码")
                            return@setOnClickListener
                        }
                        val a = (from ?: 1).coerceIn(1, target.pageCount)
                        val b = (to ?: target.pageCount).coerceIn(1, target.pageCount)
                        newSelection = (minOf(a, b)..maxOf(a, b)).toList().toIntArray()
                    } else if (target.pageCount > 1 && draft.rangeMode == R.id.rbPages) {
                        val parsed = PageRange.parse(draft.pages, target.pageCount, strict = true)
                        if (parsed == null) {
                            if (activeItem !== target) activate(target, null)
                            toast("指定页面格式不正确，例如 1,3,5-8 或 1 3 5-8")
                            return@setOnClickListener
                        }
                        newSelection = parsed
                    }
                    selections[target] = newSelection
                }

                // 所有草稿均合法后才统一写回，取消或校验失败不会留下部分修改。
                for ((target, draft) in drafts) {
                    target.fit = draft.fit
                    target.rotate = draft.rotate
                    target.sharpen = draft.sharpen
                    target.orientation = draft.orientation
                    if (target.pageCount > 1) {
                        draft.selection = selections[target]?.copyOf()
                        target.selection = selections[target]
                    }
                    target.pageScales.clear()
                    target.pageScales.putAll(draft.pageScales)
                    // 选项已变：旧缩略图作废，首页按新设置重算，保证与预览/打印一致
                    target.thumb = null
                }
                renderItems()
                val bound = previewPanel.boundItem
                if (bound != null && drafts.containsKey(bound)) previewPanel.reopen()
                else previewPanel.refresh() // 非绑定条目也可能属于当前拼版，或是 AUTO 的首页
                dlg.dismiss()
            }
        }
        dlg.show()
        activate(item, initialPage)
    }

    /** Opens a fresh PDF renderer (Word items render their converted PDF). */
    private fun openItemSource(item: PrintItem, fit: FitMode, rotate: Int): PageSource {
        val pfd = when (item.kind) {
            ItemKind.PDF -> contentResolver.openFileDescriptor(item.uri, "r")
            else -> item.pdfFile?.let {
                ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY)
            }
        } ?: throw IllegalStateException("pfd")
        return try {
            PdfPageSource(pfd, fit, rotate)
        } catch (t: Throwable) {
            runCatching { pfd.close() }
            throw t
        }
    }

    /** 与打印 buildWork 相同的整份页序，供选项弹窗显示真实拼版。 */
    private fun previewJobPages(): List<JobPageRef<PrintItem>> =
        JobPages.of(items.toList()) { it.selectedPages() }

    /** 选项拼版中的其它条目：独立 source，由弹窗渲染结束后统一关闭。 */
    private fun openPreviewJobSource(item: PrintItem, options: ItemPreviewOptions): PageSource {
        if (item.kind == ItemKind.IMAGE) {
            val target = when (layoutPages()) {
                2 -> 1600
                4 -> 1200
                6 -> 1000
                8 -> 900
                else -> 850
            }
            val bmp = ImageLoader.loadSmall(this, item.uri, target)
                ?: throw IllegalStateException("无法解码图片")
            return BitmapPageSource(
                ImageLoader.enhanced(bmp, options.sharpen), options.fit, options.rotate
            )
        }
        return openItemSource(item, options.fit, options.rotate)
    }

    /**
     * 与打印/首页预览相同：AUTO 只看整份作业第一页的原始方向，后续页统一沿用。
     * 条目自己的横竖和手动旋转不参与这里的判断。
     */
    private fun resolveSheetLandscape(
        settings: PrintSettings,
        currentItem: PrintItem,
        currentIndex: Int,
        currentSource: PageSource,
        jobPages: List<JobPageRef<PrintItem>>? = null
    ): Boolean {
        if (settings.orientation != Orientation.AUTO) {
            return PageOrientation.sheetLandscape(settings.orientation, 0.75f)
        }
        val first = (jobPages ?: previewJobPages()).firstOrNull()
            ?: return currentSource.aspect(currentIndex) > 1.02f
        val firstItem = first.item
        val firstIndex = first.pageIndex
        if (firstItem === currentItem && firstIndex == currentIndex) {
            return currentSource.aspect(currentIndex) > 1.02f
        }
        val temp = runCatching {
            if (firstItem.kind == ItemKind.IMAGE) {
                val bmp = ImageLoader.loadSmall(this, firstItem.uri, 64)
                    ?: throw IllegalStateException("image")
                BitmapPageSource(bmp, firstItem.fit, 0)
            } else {
                openItemSource(firstItem, firstItem.fit, 0)
            }
        }.getOrNull() ?: return currentSource.aspect(currentIndex) > 1.02f
        return try {
            temp.aspect(firstIndex) > 1.02f
        } finally {
            runCatching { temp.close() }
        }
    }

    // ---------------------------------------------------------------- print

    /** 打印全部成功后清空列表：释放选中态/预览、删除 Word 中间 PDF、重绘。 */
    private fun clearPrintList() {
        items.forEach { it.pdfFile?.let { f -> runCatching { f.delete() } } }
        items.clear()
        if (selectedItem != null) {
            previewPanel.close()
            selectedItem = null
        }
        renderItems()
    }

    private fun startPrint() {
        if (items.isEmpty()) {
            toast("请先添加要打印的内容")
            return
        }
        if (!usb.isOpen) {
            toast("请先连接打印机")
            connect()
            return
        }
        doPrint(items.toList(), currentSettings(), clearListOnSuccess = true)
    }

    private fun currentSettings(): PrintSettings {
        val settings = PrintSettings(
            paper = PaperSize.values()[spPaper.selectedItemPosition.coerceIn(0, PaperSize.values().size - 1)],
            orientation = Orientation.values()[spOrientation.selectedItemPosition.coerceIn(0, 2)],
            quality = Quality.values()[spQuality.selectedItemPosition.coerceIn(0, 1)],
            density = sbDensity.progress + 1,
            econoMode = cbEcono.isChecked,
            copies = copies,
            layoutPages = layoutPages(),
            layoutColumnFirst = spLayoutOrder.selectedItemPosition == 1
        )
        prefs.edit()
            .putInt("paper", spPaper.selectedItemPosition)
            .putInt("orient", spOrientation.selectedItemPosition)
            .putInt("quality", spQuality.selectedItemPosition)
            .putInt("density", settings.density)
            .putBoolean("econo", settings.econoMode)
            .putInt("layout", spLayout.selectedItemPosition)
            .putInt("layoutOrder", spLayoutOrder.selectedItemPosition)
            .apply()
        return settings
    }

    /**
     * 按引擎的作业页序（文件 → 页）截取从 [resumeStart]（0 基，单位=张）起的剩余页。
     * 份数由打印机复份，剩余作业沿用原份数即可，不再按份复制打印项。
     * 拼版时一张 = N 个文档页，先把张号换算成文档页起点；起点是保守下限（可能重复），绝不跳页。
     */
    private fun buildRemainingJob(
        job: List<PrintItem>,
        settings: PrintSettings,
        resumeStart: Int
    ): Pair<List<PrintItem>, Int> {
        val pagesPerCopy = job.sumOf { it.selectedPages().size }
        val docStart = com.localprint.core.SheetLayout.docStartForSheet(
            resumeStart, settings.layoutPages, 1, pagesPerCopy
        )
        val remaining = ArrayList<PrintItem>()
        var global = 0
        for (item in job) {
            val pages = item.selectedPages()
            val keep = ArrayList<Int>(pages.size)
            pages.forEachIndexed { pos, page ->
                if (global + pos >= docStart) keep += page
            }
            global += pages.size
            if (keep.isEmpty()) continue
            val clone = PrintItem(
                item.kind, item.uri, item.displayName, item.pageCount,
                item.pdfFile,
                keep.map { it + 1 }.toIntArray(),
                item.fit, item.rotate, item.sharpen, item.orientation
            )
            clone.pageScales.putAll(item.pageScales)
            remaining += clone
        }
        return remaining to settings.copies.coerceAtLeast(1)
    }

    /**
     * @param clearListOnSuccess 整份作业全部下发成功后是否清空列表。
     *   正常批量打印传 true；测试页等一次性作业传 false，避免误删用户真实列表。
     *   只有全部成功才清空，部分失败或取消时保留列表以便重试。
     */
    private fun doPrint(job: List<PrintItem>, settings: PrintSettings, clearListOnSuccess: Boolean = false) {
        val cancelled = AtomicBoolean(false)
        printing = true
        updatePrintButton()
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        val label = TextView(this).apply {
            text = "准备中…"
            textSize = 13f
            setPadding(0, dp(8), 0, 0)
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(4))
            addView(bar)
            addView(label)
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("正在打印")
            .setView(body)
            .setCancelable(false)
            .setNegativeButton("取消") { _, _ -> cancelled.set(true) }
            .create()
        dlg.show()

        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        io.execute {
            var ok = false
            var message = ""
            // 断连恢复后失败时，引擎会记录一个保守的续打起点；只有走 PrintException
            // 这一支才提示“重打剩余页”，用户主动取消或未知异常不提示。
            var offerResume = false
            var engineRef: PrintEngine? = null
            try {
                val engine = PrintEngine(
                    this, usb, job, settings,
                    onProgress = { done, total, text ->
                        ui.post {
                            bar.progress = if (total <= 0) 0 else (done * 100 / total)
                            label.text = "$text    ($done/$total)"
                        }
                    },
                    cancelled = { cancelled.get() },
                    // 打印中传输断连后，引擎后台自动重连成功 → 顶栏立刻刷新为“已连接”
                    onReconnected = {
                        ui.post {
                            refreshStatus()
                            loadDeviceInfo()
                        }
                    }
                )
                engineRef = engine
                engine.run()
                ok = true
            } catch (t: InterruptedException) {
                message = "已取消"
            } catch (t: PrintException) {
                message = t.message ?: "打印失败"
                offerResume = true
            } catch (t: Throwable) {
                // 带上出错位置，方便没有 adb 时也能定位（例如 ... @ PageSource.kt:123）
                val where = t.stackTrace.firstOrNull()?.let { " @ ${it.fileName}:${it.lineNumber}" } ?: ""
                message = "打印失败：${t.message ?: t.javaClass.simpleName}$where"
            }
            if (!ok) Diag.log("error", message.replace('\n', ' '))
            ui.post {
                runCatching { dlg.dismiss() }
                printing = false
                updatePrintButton()
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                // 失败/取消后刷新一次状态，用户能立刻看到是缺纸、脱机还是真故障
                refreshStatus()
                loadDeviceInfo()
                if (ok) {
                    // 整份作业全部下发成功：自动清空列表，避免下次打印前逐条删除
                    if (clearListOnSuccess) clearPrintList()
                    toast("数据传输完成，可以拔 USB 线了")
                } else {
                    // 单份可精确截取余页；多份拼版从当前份起整份续打，保留份边界。
                    val start = engineRef?.resumeStartPage ?: 0
                    val total = engineRef?.totalPages ?: 0
                    val remainingJob = if (offerResume && start in 1 until total) {
                        buildRemainingJob(job, settings, start)
                    } else {
                        Pair(emptyList(), 0)
                    }
                    val remaining = remainingJob.first
                    val remainingCopies = remainingJob.second
                    val builder = AlertDialog.Builder(this)
                        .setTitle("打印未完成")
                        .setMessage(message)
                        .setPositiveButton("知道了", null)
                    if (remaining.isNotEmpty()) {
                        builder.setNegativeButton("重打剩余页") { _, _ ->
                            doPrint(
                                remaining,
                                PrintSettings(
                                    settings.paper, settings.orientation, settings.quality,
                                    settings.density, settings.econoMode, remainingCopies,
                                    settings.layoutPages, settings.layoutColumnFirst
                                ),
                                clearListOnSuccess = false
                            )
                        }
                    }
                    builder.show()
                }
            }
        }
    }

    // ------------------------------------------------------------- test page

    private fun printTestPage() {
        if (!usb.isOpen) {
            toast("请先连接打印机")
            connect()
            return
        }
        val dlg = progressDialog("正在生成测试页…")
        dlg.show()
        io.execute {
            val uri = createTestPage()
            ui.post {
                dlg.dismiss()
                if (uri == null) {
                    toast("测试页生成失败")
                    return@post
                }
                val settings = currentSettings().apply { copies = 1 }
                doPrint(listOf(PrintItem(ItemKind.IMAGE, uri, "内置测试页", 1)), settings)
            }
        }
    }

    private fun createTestPage(): Uri? = try {
        val w = 1240
        val h = 1754
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)

        val black = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
        val gray = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#666666") }

        var y = 110f
        black.textSize = 54f
        black.typeface = android.graphics.Typeface.DEFAULT_BOLD
        c.drawText("直连打印 · 测试页", 80f, y, black)
        y += 42f
        black.textSize = 22f
        black.typeface = android.graphics.Typeface.DEFAULT
        c.drawText("单页测试 · 含打印机信息", 80f, y, gray)
        y += 46f
        black.textSize = 26f
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date())
        c.drawText("生成时间：$stamp", 80f, y, gray)
        y += 36f
        c.drawText("编码器：${Zjs.nativeVersion()}", 80f, y, gray)
        y += 30f
        val d = usb.deviceId()?.let {
            Regex("MODEL:\\s*([^;\\r\\n]+)").find(it)?.groupValues?.getOrNull(1)?.trim()
        }
        c.drawText("打印机：${d ?: "HP LaserJet Pro P1106"}", 80f, y, gray)
        y += 30f
        val rawId = usb.deviceId()?.replace(Regex("\\s+"), " ")?.take(56)
        if (!rawId.isNullOrBlank()) {
            c.drawText("设备：$rawId", 80f, y, gray)
            y += 30f
        }
        c.drawText("纸张 A4 · 方向 自动 · 1200×600 dpi", 80f, y, gray)
        y += 30f
        c.drawText("版本：v${versionName()}", 80f, y, gray)
        y += 50f

        // 灰色渐变：检验抖动算法
        black.textSize = 24f
        c.drawText("灰度渐变（抖动检查）", 80f, y, black)
        y += 16f
        val p = Paint()
        for (i in 0 until 256) {
            p.color = Color.rgb(i, i, i)
            c.drawRect(80f + i * 4f, y, 80f + (i + 1) * 4f, y + 60f, p)
        }
        y += 90f

        // 文字清晰度
        black.textSize = 24f
        c.drawText("文字清晰度（字号 8 / 10 / 12 / 16 / 20 pt）", 80f, y, black)
        y += 34f
        val sizes = floatArrayOf(11f, 14f, 17f, 22f, 28f)
        for (s in sizes) {
            black.textSize = s
            c.drawText("The quick brown fox jumps over the lazy dog. 直连打印测试 0123456789", 80f, y, black)
            y += s + 12f
        }
        y += 20f

        // 对齐与直线
        black.textSize = 24f
        c.drawText("线条与对齐（十字线应水平/垂直）", 80f, y, black)
        y += 30f
        val linePaint = Paint().apply { color = Color.BLACK; strokeWidth = 2f }
        c.drawRect(80f, y, w - 80f, y + 300f, linePaint.apply { style = Paint.Style.STROKE })
        linePaint.style = Paint.Style.FILL
        val cxm = w / 2f
        val cym = y + 150f
        c.drawLine(80f, cym, w - 80f, cym, linePaint)
        c.drawLine(cxm, y, cxm, y + 300f, linePaint)
        for (i in 0..10) {
            val x = 80f + i * (w - 160f) / 10f
            c.drawLine(x, cym - 8f, x, cym + 8f, linePaint)
        }
        y += 330f

        // 实心块
        c.drawRect(80f, y, w - 80f, y + 40f, Paint().apply { color = Color.BLACK })
        y += 60f
        c.drawRect(80f, y, w - 80f, y + 40f, Paint().apply { color = Color.parseColor("#999999") })
        y += 60f

        black.textSize = 20f
        c.drawText("若本页文字清晰、渐变连续、直线无断裂，即表示协议与打印链路正常。", 80f, y, black)

        val f = File(cacheDir, "testpage.png")
        f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
    } catch (t: Throwable) {
        null
    }

    // ---------------------------------------------------------------- menu

    private fun showTopMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, "打印测试页")
            menu.add(0, 2, 1, "打印机信息")
            menu.add(0, 4, 2, "日志")
            menu.add(0, 5, 3, "关于")
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> printTestPage()
                    2 -> showPrinterInfo()
                    4 -> showLogs()
                    5 -> showAbout()
                }
                true
            }
            show()
        }
    }

    /** 打印耗时、数据量、USB 停顿都记在内存里，这里直接显示，方便截图排查。 */
    private fun showLogs() {
        val tv = TextView(this).apply {
            text = Diag.dump()
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 10f
            setTextIsSelectable(true)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        val scroll = android.widget.ScrollView(this).apply {
            addView(tv)
            post { fullScroll(View.FOCUS_DOWN) }
        }
        AlertDialog.Builder(this)
            .setTitle("日志")
            .setView(scroll)
            .setPositiveButton("关闭", null)
            .setNeutralButton("复制") { _, _ ->
                val cm = getSystemService(android.content.ClipboardManager::class.java)
                cm?.setPrimaryClip(android.content.ClipData.newPlainText("log", Diag.dump()))
                toast("日志已复制")
            }
            .setNegativeButton("清空") { _, _ -> Diag.clear() }
            .show()
    }

    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (t: Throwable) {
        "?"
    }

    private fun showAbout() {
        AlertDialog.Builder(this)
            .setTitle("关于")
            .setMessage(
                "直连打印 v${versionName()}\n\n" +
                    "通过 USB OTG 线缆直接驱动 HP LaserJet Pro P1106，\n" +
                    "全程离线，无需 root，不依赖任何云服务。\n\n" +
                    "本版：\n" +
                    "· 新增 N-up 拼版：2/4/6/8/9 页合成一张纸，跨图片与文档按页序合成\n" +
                    "· 拼版顺序可选先横后竖/先竖后横，与纸张方向、内容旋转互不影响\n" +
                    "· 首页预览直接显示拼版整纸，按张翻页\n" +
                    "· 旋转按钮移到预览图下方；重置覆盖当前条目全部选项\n\n" +
                    "上版修复：\n" +
                    "· 断连后等旧作业释放，只补打未确认的剩余页\n" +
                    "· 横向内容自动旋转进纵向纸张，预览与出纸一致\n" +
                    "· 支持一次勾选多张图片\n\n" +
                    "协议：Zenographics ZjStream（JBIG 压缩）\n" +
                    "编码器：${Zjs.nativeVersion()}"
            )
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun showPrinterInfo() {
        if (!usb.isOpen) {
            toast("请先连接打印机")
            return
        }
        val dlg = progressDialog("正在读取打印机信息…")
        dlg.show()
        io.execute {
            val id = usb.deviceId()
            val st = usb.portStatus()
            ui.post {
                dlg.dismiss()
                AlertDialog.Builder(this)
                    .setTitle("打印机信息")
                    .setMessage(
                        buildString {
                            append("型号：HP LaserJet Pro P1106\n")
                            append("接口：USB Printer Class 0x07\n")
                            if (st != null) append("状态：").append(usb.describeStatus(st)).append('\n')
                            if (!id.isNullOrBlank()) {
                                append("\n设备标识：\n")
                                append(id.replace(";", ";\n"))
                            }
                        }
                    )
                    .setPositiveButton("关闭", null)
                    .show()
            }
        }
    }

    // ------------------------------------------------------------- intents

    private fun handleIncoming(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_VIEW -> intent.data?.let { addItem(it, kindOf(it)) }
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                uri?.let { addItem(it, kindOf(it)) }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                val list = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                list?.forEach { addItem(it, kindOf(it)) }
            }
        }
    }

    private fun kindOf(uri: Uri): ItemKind {
        val type = contentResolver.getType(uri) ?: ""
        val name = queryName(uri) ?: ""
        return when {
            type.startsWith("image/") || name.matches(Regex(".*\\.(jpe?g|png|bmp|webp|gif)$", RegexOption.IGNORE_CASE)) ->
                ItemKind.IMAGE
            type == "application/pdf" || name.endsWith(".pdf", true) -> ItemKind.PDF
            else -> ItemKind.WORD
        }
    }

    // ------------------------------------------------------------- helpers

    private fun progressDialog(message: String): AlertDialog {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(8))
            addView(ProgressBar(this@MainActivity))
            addView(TextView(this@MainActivity).apply {
                text = message
                textSize = 14f
                setPadding(dp(14), 0, 0, 0)
            })
        }
        return AlertDialog.Builder(this)
            .setView(box)
            .setCancelable(false)
            .create()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }
}
