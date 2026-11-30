package com.localprint.sim

import com.localprint.print.JobTransport
import kotlin.math.min

/**
 * 把 [VirtualPrinter] 接到生产代码的 [JobTransport] 接口上。
 *
 * - 按较小的 USB 包写入，覆盖跨包 chunk 解析；
 * - BACKPRESSURE 下用虚拟时间推进打印引擎，缓冲区腾出来后继续写；
 * - 若打印引擎不消耗数据，持续 NAK 超过 [maxStallMs] 就返回 -2（写超时）；
 * - 可预约在指定绝对字节位置拔线或短暂停顿，验证 JobSender 的恢复策略。
 */
class VirtualUsb(
    val printer: VirtualPrinter,
    private val chunkBytes: Int = 16 * 1024,
    private val maxStallMs: Int = 1_000
) : JobTransport {

    private var last = 0
    private var detached = false
    private var detachEvents = 0L
    private var breakAt = -1L
    private var stallAt = -1L

    /** 主机成功写入（含 DROP 模式下随后被固件丢弃）的累计字节数。 */
    var acceptedBytes = 0L
        private set

    var reconnects = 0
        private set

    /** 在累计写入 [position] 字节后模拟物理拔线；-1 表示不预约。 */
    fun disconnectAt(position: Long) {
        breakAt = position
    }

    /** 在累计写入 [position] 字节后模拟一次非断开停顿。 */
    fun stallOnceAt(position: Long) {
        stallAt = position
    }

    fun detach() {
        if (!printer.connected) return
        printer.disconnect()
        detached = true
        detachEvents++
    }

    override fun write(data: ByteArray, offset: Int, length: Int, cancelled: () -> Boolean): Int {
        last = 0
        if (!printer.connected) return -2
        var sent = 0
        var stalledMs = 0
        while (sent < length) {
            if (cancelled()) {
                last = sent
                return -1
            }
            if (breakAt >= 0 && acceptedBytes >= breakAt) {
                breakAt = -1
                detach()
                last = sent
                return -2
            }
            if (stallAt >= 0 && acceptedBytes >= stallAt) {
                stallAt = -1
                last = sent
                return -2
            }

            var n = min(chunkBytes, length - sent)
            if (breakAt >= 0) {
                n = min(n, (breakAt - acceptedBytes).coerceAtMost(n.toLong()).toInt())
            }
            if (stallAt >= 0) {
                n = min(n, (stallAt - acceptedBytes).coerceAtMost(n.toLong()).toInt())
            }
            val rc = printer.ingest(data, offset + sent, n)
            if (rc < 0) {
                last = sent
                return rc
            }
            if (rc > 0) {
                sent += rc
                acceptedBytes += rc
                last = sent
                stalledMs = 0
            }
            if (rc < n) {
                if (stalledMs >= maxStallMs) {
                    last = sent
                    return -2
                }
                printer.advancePrint(1)
                stalledMs++
            }
        }
        last = sent
        return sent
    }

    override fun lastWritten(): Int = last

    override fun detachGeneration(): Long = detachEvents

    override fun reopen(): Boolean = printer.connected

    override fun wasDetached(): Boolean = detached

    override fun waitAndReopen(
        timeoutMs: Long,
        shouldStop: () -> Boolean,
        onTick: (Int) -> Unit
    ): Boolean {
        if (shouldStop()) return false
        reconnects++
        printer.reconnect()
        detached = false
        onTick(0)
        return true
    }
}
