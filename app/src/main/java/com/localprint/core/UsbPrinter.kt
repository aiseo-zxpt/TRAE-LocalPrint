package com.localprint.core

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.localprint.util.Diag
import kotlin.concurrent.Volatile

/**
 * Raw USB transport for a USB Printer Class device.
 *
 * HP LaserJet Pro P1106: VID 0x03F0 / PID 0x002A, class 07 / subclass 01 /
 * protocol 02, one bulk OUT (and usually one bulk IN) endpoint.
 */
class UsbPrinter(private val context: Context) {

    companion object {
        const val VID_HP = 0x03F0
        const val PID_P1106 = 0x002A

        const val CLASS_PRINTER = 0x07

        const val REQ_GET_DEVICE_ID = 0x00
        const val REQ_GET_PORT_STATUS = 0x01
        const val REQ_SOFT_RESET = 0x02
        const val REQ_TYPE_IN = 0xA1
        const val REQ_TYPE_OUT = 0x21

        /**
         * 一次 bulk 传输的块大小。部分 USB 主机控制器对超过 16 KB 的
         * bulkTransfer 会直接返回错误，这里保持 16 KB 以兼容 P1106。
         */
        const val TRANSFER_CHUNK = 16 * 1024

        /** 单次 bulk 传输超时；取短一些便于及时响应取消，容错交给停顿时长上限。 */
        const val TIMEOUT_MS = 5000

        /**
         * 连续无进展多久判定链路断开。打印机换页、预热、缓冲区满时会暂停取数据，
         * 整页高精度光栅有十几 MB，中途停顿十几秒是正常现象，不能按次数重试。
         */
        const val STALL_LIMIT_MS = 90_000L

        /** 连续多少次“瞬间失败”判定端点已不可用（与超时区分开）。 */
        const val FAST_FAIL_LIMIT = 8

        /**
         * 一个字节都没写进去时的停顿上限。
         *
         * 90 秒是为“正在出纸、缓冲区满”准备的；但如果整页十几 MB 里连 1 个字节
         * 都没被接收，说明打印机根本没在取数据（深度休眠或端点卡死），继续等只会
         * 让界面看起来卡死。实测这种情况下只能给打印机断电重启。
         */
        const val FIRST_STALL_LIMIT_MS = 20_000L

        /** 重新枚举后需持续稳定一段时间，避免接触抖动时过早恢复发送。 */
        private const val RECONNECT_STABLE_MS = 1_000L
        private const val RECONNECT_CHECK_INTERVAL_MS = 200L
        private const val DETACH_DEBOUNCE_MS = 1_500L

        private const val ACTION_PERMISSION = "com.localprint.USB_PERMISSION"
    }

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager

    private var connection: UsbDeviceConnection? = null
    private var intf: UsbInterface? = null
    private var outEndpoint: UsbEndpoint? = null
    private var inEndpoint: UsbEndpoint? = null
    private var permissionReceiver: BroadcastReceiver? = null
    private var openedDevice: UsbDevice? = null

    /**
     * 设备是否已知被拔出。由 USB 广播在主线程置位，[write] 在打印线程读取。
     * 用标志而不是直接 close：在 bulkTransfer 进行中从另一个线程关闭
     * UsbDeviceConnection 会损坏内核 USB 状态，导致重连后写“成功”但数据
     * 根本没送到打印机——正是“界面显示发完了但一张都没打”的根因。
     */
    @Volatile
    private var detached = false

    @Volatile
    private var pendingDetach = false

    @Volatile
    private var transientDisconnect = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private var detachCheck: Runnable? = null

    /** 单调递增；重连成功不会清除已发生过的断开事实。 */
    @Volatile
    private var detachEpoch = 0L

    /** 连接可用且未被标记断开；connection 的有无由 open/close 维护。 */
    val isOpen: Boolean
        get() = !detached && connection != null

    /**
     * 设备是否被物理拔掉过（DETACHED 广播置位，下次成功 open 复位）。
     * 打印层据此判断固件的 ZjStream 解析状态是否已丢失：断开过就必须整页重发。
     */
    val isDetached: Boolean
        get() = detached

    /** 断开事件计数，用于识别重连期间发生后又被连接成功清除的短暂断开。 */
    fun detachGeneration(): Long = detachEpoch

    // ---------------------------------------------------------------- device

    /** All attached USB devices that look like a printer. */
    fun printers(): List<UsbDevice> = usbManager.deviceList.values.filter { d ->
        d.vendorId == VID_HP && d.productId == PID_P1106 ||
            (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == CLASS_PRINTER }
    }

    fun preferredPrinter(): UsbDevice? = printers().firstOrNull {
        it.vendorId == VID_HP && it.productId == PID_P1106
    } ?: printers().firstOrNull()

    fun hasPermission(d: UsbDevice) = usbManager.hasPermission(d)

    fun requestPermission(d: UsbDevice, onResult: (Boolean) -> Unit) {
        if (usbManager.hasPermission(d)) {
            onResult(true)
            return
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                if (intent?.action != ACTION_PERMISSION) return
                runCatching { context.unregisterReceiver(this) }
                permissionReceiver = null
                onResult(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
            }
        }
        // 用户一直不响应系统授权框时，这个接收器会挂到 Activity 销毁，统一在 close() 里注销
        permissionReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        permissionReceiver = receiver
        val flags = if (Build.VERSION.SDK_INT >= 33) {
            Context.RECEIVER_NOT_EXPORTED
        } else {
            0
        }
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, IntentFilter(ACTION_PERMISSION), flags)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, IntentFilter(ACTION_PERMISSION))
        }
        val pi = PendingIntent.getBroadcast(
            context, 0, Intent(ACTION_PERMISSION).setPackage(context.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        usbManager.requestPermission(d, pi)
    }

    // ------------------------------------------------------------------ open

    /** @return null on success, otherwise a human readable reason. */
    fun open(d: UsbDevice): String? {
        val generationAtStart = detachEpoch
        close()
        val candidate = (0 until d.interfaceCount)
            .map { d.getInterface(it) }
            .firstOrNull { it.interfaceClass == CLASS_PRINTER }
            ?: return "设备没有打印机接口（class 0x07）"

        var out: UsbEndpoint? = null
        var inp: UsbEndpoint? = null
        for (i in 0 until candidate.endpointCount) {
            val ep = candidate.getEndpoint(i)
            if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
            if (ep.direction == UsbConstants.USB_DIR_OUT && out == null) out = ep
            if (ep.direction == UsbConstants.USB_DIR_IN && inp == null) inp = ep
        }
        if (out == null) return "打印机接口没有 Bulk OUT 端点"

        val conn = usbManager.openDevice(d) ?: return "无法打开 USB 设备（权限被拒绝？）"
        if (!conn.claimInterface(candidate, true)) {
            conn.close()
            return "无法占用打印机接口"
        }

        connection = conn
        intf = candidate
        outEndpoint = out
        inEndpoint = inp
        openedDevice = d
        detached = false
        if (detachEpoch != generationAtStart) {
            detached = true
            close()
            return "设备连接期间再次断开"
        }
        Diag.log(
            "usb",
            "接口已打开 OUT=0x%02x(max %d) IN=%s".format(
                out.address, out.maxPacketSize,
                inp?.let { "0x%02x(max %d)".format(it.address, it.maxPacketSize) } ?: "无"
            )
        )
        return null
    }

    /** 关掉并重新打开同一个设备，用于端点异常后的恢复。 */
    fun reopen(): Boolean {
        val d = openedDevice ?: return false
        close()
        return open(d) == null
    }

    fun close() {
        permissionReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        permissionReceiver = null
        runCatching { intf?.let { connection?.releaseInterface(it) } }
        runCatching { connection?.close() }
        connection = null
        intf = null
        outEndpoint = null
        inEndpoint = null
        openedDevice = null
        // 不复位 detached：由下一次成功 open 复位；此处 connection 置空已使 isOpen 为 false。
    }

    /**
     * 仅置“已断开”标志，不关闭连接。供主线程的 USB DETACHED 广播调用——
     * 打印线程的 [write] 会读到标志后立即失败返回，再由打印线程自己 close + 重连，
     * 避免跨线程关闭正在 bulkTransfer 的连接。
     */
    fun markDetached() {
        // 物理事件必须立即留下单调记录：快速重插虽然会清除实时断开标志，
        // 但固件解析状态已经丢过，恢复层仍须按“物理断开”整页/整作业处理。
        pendingDetach = true
        detached = true
        transientDisconnect = false
        detachEpoch++
        Diag.log("usb", "收到物理断开事件，记录代数 $detachEpoch")
        detachCheck?.let(mainHandler::removeCallbacks)
        val check = Runnable {
            if (pendingDetach) {
                pendingDetach = false
                detached = true
                transientDisconnect = false
                Diag.log("usb", "断开防抖结束，确认为持续断开")
            }
        }
        detachCheck = check
        mainHandler.postDelayed(check, DETACH_DEBOUNCE_MS)
    }

    /** DETACHED 后短时间内收到 ATTACHED：视为瞬断，不升级为持久断开。 */
    fun markAttached() {
        if (pendingDetach) {
            detachCheck?.let(mainHandler::removeCallbacks)
            detachCheck = null
            pendingDetach = false
            detached = false
            transientDisconnect = true
            Diag.log("usb", "断开防抖窗口内重新枚举，判定为瞬断")
        }
    }

    fun isTransientDisconnect(): Boolean = transientDisconnect

    fun reacquireConnection(timeoutMs: Long): Boolean =
        waitAndReopen(timeoutMs, { false }, {})

    // ------------------------------------------------------------- transfer

    /**
     * 最近一次 [write] 在失败前实际发出的字节数。
     * 页数据发送失败后要靠它把剩余字节补完，打印机才不会卡在等数据的状态。
     */
    var lastWritten: Int = 0
        private set

    /** 上次查询 IEEE-1284 状态的时间，用于缺纸检测节流（只在发送线程访问）。 */
    private var lastPaperCheckMs = 0L

    /**
     * Writes the whole buffer, honouring cancellation between chunks.
     *
     * @return bytes actually written; -1 取消；-2 链路超时；-3 端点持续瞬间失败（需重开设备）；-4 缺纸
     */
    fun write(data: ByteArray, offset: Int = 0, length: Int = data.size - offset,
              cancelled: () -> Boolean = { false },
              stallLimitMs: Long = STALL_LIMIT_MS): Int {
        val conn = connection ?: return -2
        val ep = outEndpoint ?: return -2
        var sent = 0
        lastWritten = 0
        var stalledMs = 0L
        var stalls = 0
        var fastFails = 0
        val t0 = SystemClock.elapsedRealtime()
        while (sent < length) {
            if (cancelled()) { lastWritten = sent; return -1 }
            // 主线程收到 DETACHED 广播后通过 markDetached 置位：立即失败，
            // 让上层马上进入“等待重连”，绝不在死连接上空转。
            if (detached) { lastWritten = sent; return -2 }
            // 设备被拔出（或外部主动 close）时 connection 会被置空：立即失败返回，
            // 让上层马上进入“等待重连”，而不是在死连接上空转 stallLimit（默认 90 秒）。
            if (connection == null) { lastWritten = sent; return -2 }
            val n = minOf(TRANSFER_CHUNK, length - sent)
            val started = SystemClock.elapsedRealtime()
            val rc = conn.bulkTransfer(ep, data, offset + sent, n, TIMEOUT_MS)
            val took = SystemClock.elapsedRealtime() - started
            if (rc > 0) {
                sent += rc
                stalledMs = 0
                fastFails = 0
                continue
            }
            if (cancelled()) { lastWritten = sent; return -1 }
            // 只有“瞬间失败”（<200ms）才是端点真被 STALL/halt 了，需要
            // CLEAR_FEATURE(ENDPOINT_HALT)。跑满 5s 超时的失败是打印机在 NAK
            // （缓冲区满、正在出纸），此时清 halt 是无效操作，而且会让设备重置
            // 端点数据翻转位、主机侧却不同步，反而把好管道搞坏。
            val fastFail = took < 200
            val cleared = if (fastFail) clearHalt(conn, ep) else false
            stalls++
            if (fastFail) fastFails++ else fastFails = 0
            Diag.log(
                "usb",
                "停顿 #$stalls 于 $sent/$length rc=$rc 用时${took}ms 清halt=${if (cleared) "ok" else "失败"}"
            )
            if (sent == 0 && fastFails >= FAST_FAIL_LIMIT) {
                Diag.log("usb", "连续 $fastFails 次瞬间失败，端点不可用")
                lastWritten = sent
                return -3
            }
            // OUT 停顿时顺手读空 IN：USTATUS / INFO STATUS 的回传若长期无人读，
            // IN 端点会被填满，部分廉价固件会因此把整条 USB 任务卡死——实测表现
            // 就是最后一页的 1MB 数据反复超时 40 多秒、最后被静默丢弃。
            readIn(60, 60)
            // 缺纸/卡纸时固件会一直 NAK，看起来和 USB 故障一样；每 2 秒查一次
            // IEEE-1284 状态，把“该装纸”从“该换线”里区分出来。
            val nowCheck = SystemClock.elapsedRealtime()
            if (nowCheck - lastPaperCheckMs > 2_000) {
                lastPaperCheckMs = nowCheck
                val ps = runCatching { portStatus() }.getOrNull()
                if (ps != null && !PrinterStatus.hasPaper(ps)) {
                    Diag.log("usb", "停顿期间检测到缺纸，状态 0x%02X".format(ps))
                    lastWritten = sent
                    return -4
                }
            }
            runCatching { Thread.sleep(100) }
            stalledMs += took + 100
            val limit = if (sent == 0) minOf(stallLimitMs, FIRST_STALL_LIMIT_MS) else stallLimitMs
            if (stalledMs > limit) {
                Diag.log(
                    "usb",
                    "中断：已发送 $sent/$length，累计停顿 ${stalledMs}ms，" +
                        "总耗时 ${SystemClock.elapsedRealtime() - t0}ms"
                )
                lastWritten = sent
                return -2
            }
        }
        lastWritten = sent
        return sent
    }

    /** 标准请求 CLEAR_FEATURE / ENDPOINT_HALT，清掉 Bulk OUT 端点的 halt 状态。 */
    private fun clearHalt(conn: UsbDeviceConnection, ep: UsbEndpoint): Boolean = try {
        conn.controlTransfer(
            0x02,   // 标准请求，接收者 = endpoint
            0x01,   // CLEAR_FEATURE
            0x0000, // ENDPOINT_HALT
            ep.address,
            null,
            0,
            2000
        ) >= 0
    } catch (t: Throwable) {
        false
    }

    // -------------------------------------------------------- control calls

    fun deviceId(): String? {
        val conn = connection ?: return null
        val i = intf ?: return null
        val buf = ByteArray(2048)
        val n = conn.controlTransfer(REQ_TYPE_IN, REQ_GET_DEVICE_ID, 0, i.id, buf, buf.size, 2000)
        if (n <= 0) return null
        var start = 0
        if (n >= 2) {
            val len = ((buf[0].toInt() and 0xFF) shl 8) or (buf[1].toInt() and 0xFF)
            if (len in 8 until n) start = 2
        }
        return String(buf, start, n - start, Charsets.US_ASCII)
            .trim { it == '\u0000' || it.isWhitespace() }
    }

    /** 1-byte IEEE 1284 port status. */
    fun portStatus(): Int? {
        val conn = connection ?: return null
        val i = intf ?: return null
        val buf = ByteArray(1)
        val n = conn.controlTransfer(REQ_TYPE_IN, REQ_GET_PORT_STATUS, 0, i.id, buf, 1, 2000)
        if (n != 1) return null
        return buf[0].toInt() and 0xFF
    }

    /** 打印机经 Bulk IN 回传的状态文本；由 [readIn] 追加、[drainStatus] 取走。 */
    private val statusBuf = StringBuilder()

    /**
     * 取走打印机累积的状态回传文本。
     *
     * 作业头里开着 @PJL USTATUS JOB/PAGE/DEVICE 与 @PJL INFO STATUS，打印机会把
     * 状态文本回写到 IN 端点。主机若从不读取，端点一直 NAK；部分廉价固件会把整个
     * USB 任务卡住，连带 Bulk OUT 也停住——实测表现就是一页数据连续 40 多秒写不进去，
     * 最后那一页被静默丢弃、打印机却没有任何报错。
     *
     * 因此除了每页结束后调用一次，[write] 在 OUT 停顿时也会顺手读空 IN；
     * 这里返回的是“自上次取走以来”读到过的全部文本，不会漏掉停顿时读到的那部分。
     */
    fun drainStatus(maxMs: Int = 400): String {
        readIn(maxMs)
        val s = statusBuf.toString()
        statusBuf.setLength(0)
        return s
    }

    /** 读一次 IN 端点（最多 [maxMs]），把读到的内容追加到 [statusBuf]。 */
    private fun readIn(maxMs: Int, perReadMs: Int = 200) {
        val conn = connection ?: return
        val ep = inEndpoint ?: return
        val buf = ByteArray(4096)
        val deadline = SystemClock.elapsedRealtime() + maxMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val n = runCatching { conn.bulkTransfer(ep, buf, buf.size, perReadMs) }.getOrDefault(-1)
            if (n <= 0) break
            statusBuf.append(String(buf, 0, n, Charsets.US_ASCII))
        }
    }

    fun softReset(): Boolean {
        val conn = connection ?: return false
        val i = intf ?: return false
        return conn.controlTransfer(REQ_TYPE_OUT, REQ_SOFT_RESET, 0, i.id, null, 0, 2000) >= 0
    }

    /**
     * 重新选择当前接口（SET_INTERFACE）。
     *
     * 软复位后固件会把端点状态重置，主机侧端点若还停留在旧状态，
     * 后续 bulk 传输会一直超时；重新 setInterface 可让两端回到同一起点。
     */
    fun refreshInterface(): Boolean {
        val conn = connection ?: return false
        val i = intf ?: return false
        return runCatching { conn.setInterface(i) }.getOrDefault(false)
    }

    /**
     * 只写 1 个字节，用来判断 bulk OUT 管道是否真的能用（不会打印任何内容）。
     * @return 1 表示写通；-2 表示连接不存在或超时；-3 表示端点拒绝
     */
    fun probeBulk(timeoutMs: Int = 3000): Int {
        val conn = connection ?: return -2
        val ep = outEndpoint ?: return -2
        return conn.bulkTransfer(ep, byteArrayOf(0), 1, timeoutMs)
    }

    /**
     * 尝试修复卡死的数据管道：软复位 → 重新 SET_INTERFACE → 重开设备 → 写 1 字节验证。
     *
     * 只在管道已经不通时才有意义（管道正常时直接返回，不做任何破坏性操作）。
     * SET_INTERFACE 会让主机和设备的端点翻转位一起复位，理论上是软件层最接近
     * “两端同步复位”的手段；重开设备则让内核重新下发配置。
     */
    fun recover(): String {
        if (detached) return "设备已断开，请重新插入打印机后再试"
        val d = openedDevice ?: return "未连接打印机"
        if (connection == null) return "未连接打印机"
        val before = probeBulk()
        if (before >= 0) return "数据管道正常（写 1 字节：$before），无需修复"

        val sb = StringBuilder()
        sb.append("修复前写 1 字节：").append(before).append('\n')
        val reset = runCatching { softReset() }.getOrDefault(false)
        sb.append("软复位：").append(if (reset) "成功" else "失败").append('\n')
        val reiface = runCatching { refreshInterface() }.getOrDefault(false)
        sb.append("重置接口：").append(if (reiface) "成功" else "失败").append('\n')
        val reopen = open(d)
        if (reopen != null) {
            sb.append("重开设备失败：").append(reopen)
            return sb.toString()
        }
        val after = probeBulk()
        sb.append("修复后写 1 字节：").append(after).append('\n')
        sb.append(
            if (after >= 0) "结论：管道已恢复，可以正常打印。"
            else "结论：仍无法恢复。请拔掉打印机电源插头等 30 秒再插上。"
        )
        return sb.toString()
    }

    /**
     * 打印传输中途 bulk 断连后，阻塞等待打印机重新出现并重新打开连接。
     * 每 500ms 轮询一次设备列表，每秒回调 onTick(已等待秒数) 用于 UI 提示。
     *
     * 只做“重新枚举 + open”，不发软复位——设备重新插拔本身已让两端端点同步复位，
     * 此时再发 SOFT_RESET 反而会把刚恢复的好管道弄坏（与正常打印路径同一条红线）。
     *
     * @param timeoutMs 最长等待时间；超过则认为用户已拔线离开，返回 false
     * @param shouldStop 外部取消信号（如用户点了“取消”）；为 true 时立即返回 false
     * @return true 已重新打开并稳定确认连接
     */
    fun waitAndReopen(
        timeoutMs: Long,
        shouldStop: () -> Boolean = { false },
        onTick: (Int) -> Unit = {}
    ): Boolean {
        val t0 = SystemClock.elapsedRealtime()
        var lastReport = -1
        while (SystemClock.elapsedRealtime() - t0 < timeoutMs) {
            if (shouldStop()) {
                Diag.log("usb", "等待重连被取消")
                return false
            }
            val elapsed = ((SystemClock.elapsedRealtime() - t0) / 1000).toInt()
            if (elapsed != lastReport) {
                lastReport = elapsed
                runCatching { onTick(elapsed) }
            }
            val d = preferredPrinter()
            if (d != null) {
                val generationAtOpen = detachEpoch
                close()
                if (open(d) == null && detachEpoch == generationAtOpen && isOpen) {
                    // 设备刚重新枚举，主机侧端点数据翻转位可能与固件不同步。
                    // SET_INTERFACE 让两端回到同一起点（只改端点状态，不写数据，
                    // 因此不会污染续传的字节流）。
                    runCatching { refreshInterface() }
                    // 设备已枚举不代表固件已就绪：回读设备标识，确认控制管道真的可用。
                    // 不做这一步就把作业数据写进去，会出现“界面显示发完、打印机没反应”
                    // 的静默丢数据——刚插上线的几秒打印机还在初始化。
                    val id = runCatching { deviceId() }.getOrNull()
                    val stableSince = SystemClock.elapsedRealtime()
                    var stable = !id.isNullOrBlank()
                    while (stable &&
                        SystemClock.elapsedRealtime() - stableSince < RECONNECT_STABLE_MS
                    ) {
                        if (shouldStop()) return false
                        if (detachEpoch != generationAtOpen || !isOpen || !isDevicePresent(d)) {
                            stable = false
                            break
                        }
                        val remaining = RECONNECT_STABLE_MS -
                            (SystemClock.elapsedRealtime() - stableSince)
                        Thread.sleep(minOf(RECONNECT_CHECK_INTERVAL_MS, remaining))
                    }
                    val confirmedId = if (stable) runCatching { deviceId() }.getOrNull() else null
                    if (stable && !confirmedId.isNullOrBlank() &&
                        detachEpoch == generationAtOpen && isOpen && isDevicePresent(d)
                    ) {
                        Diag.log(
                            "usb",
                            "等待重连成功（已等 ${elapsed}s），设备稳定 ${RECONNECT_STABLE_MS}ms"
                        )
                        return true
                    }
                    Diag.log("usb", "设备尚未稳定或控制探测失败，继续等待…")
                    close()
                } else if (detachEpoch != generationAtOpen || detached) {
                    Diag.log("usb", "设备在重新连接期间再次断开，继续等待稳定连接…")
                } else {
                    Diag.log("usb", "设备已出现但打开失败，继续等待…")
                }
            }
            runCatching { Thread.sleep(500) }
        }
        Diag.log("usb", "等待重连超时（${timeoutMs / 1000}s），设备未恢复")
        return false
    }

    private fun isDevicePresent(device: UsbDevice): Boolean =
        usbManager.deviceList.values.any {
            it.deviceName == device.deviceName &&
                it.vendorId == device.vendorId &&
                it.productId == device.productId
        }

    /** 列出设备所有接口与端点，用于排查“端点选错/存在备用接口”这类问题。 */
    fun describeEndpoints(): String {
        val d = openedDevice ?: return "未连接"
        val sb = StringBuilder()
        for (i in 0 until d.interfaceCount) {
            val itf = d.getInterface(i)
            sb.append("接口#%d class=0x%02X alt=%d 端点=%d\n".format(
                itf.id, itf.interfaceClass, itf.alternateSetting, itf.endpointCount
            ))
            for (k in 0 until itf.endpointCount) {
                val ep = itf.getEndpoint(k)
                sb.append("  0x%02X type=%d dir=%s max=%d\n".format(
                    ep.address,
                    ep.type,
                    if (ep.direction == UsbConstants.USB_DIR_OUT) "OUT" else "IN",
                    ep.maxPacketSize
                ))
            }
        }
        return sb.toString().trimEnd()
    }

    /**
     * Decode the IEEE-1284 status byte returned by GET_PORT_STATUS.
     *
     * bit 3 (0x08): 1 = no error, 0 = error
     * bit 4 (0x10): 1 = selected (online), 0 = offline
     * bit 5 (0x20): 1 = paper empty, 0 = paper present
     *
     * A healthy P1106 therefore reports 0x18 (0x08 | 0x10).
     */
    fun describeStatus(v: Int): String = PrinterStatus.describe(v)
}
