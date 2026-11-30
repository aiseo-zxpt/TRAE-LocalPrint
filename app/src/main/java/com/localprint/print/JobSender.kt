package com.localprint.print

/**
 * 打印字节流的传输抽象。
 *
 * 刻意与 [com.localprint.core.UsbPrinter] 解耦：生产环境由 UsbTransport 适配，
 * 仿真测试用可编程的 FakeTransport 注入任意断连点，从而在 JVM 上完整验证
 * “断连 → 重连 → 恢复”这条链路产出的字节流是否正确。
 */
interface JobTransport {
    /**
     * 从 data[offset] 开始写 length 个字节。
     * @return 实际写出的字节数（>=0）；-1 用户取消；-2/-3 链路失败（需等待重连）；-4 缺纸
     */
    fun write(data: ByteArray, offset: Int, length: Int, cancelled: () -> Boolean): Int

    /** 最近一次 [write] 成功写出的字节数（相对该次调用传入的 offset）。 */
    fun lastWritten(): Int

    /** 首包即失败时尝试重开设备（仅重建内核侧管道，不做重连）。true 表示已重开。 */
    fun reopen(): Boolean

    fun isTransientDisconnect(): Boolean = false

    fun reacquireConnection(timeoutMs: Long): Boolean = false

    /** 单调递增的物理断开事件代数；重连后仍保留已发生事件。 */
    fun detachGeneration(): Long

    /**
     * 链路失败时，设备是否**真的被拔掉/重新枚举**过。
     *
     * 这是“能不能断点续传”的判据：
     * - false：只是 bulk 停顿（打印机暂时不收数据、端点 halt 等），USB 链路没断，
     *   打印机固件里的 ZjStream 解析器还在等这一页剩下的字节 → 可以从断点接着写。
     * - true：物理断开会让打印机 USB 控制器复位，固件随之丢掉解析状态和未完成的
     *   半页光栅，断点续传的字节会被当成垃圾丢弃 → 必须从“页”这个边界重发。
     */
    fun wasDetached(): Boolean

    /** 阻塞等待设备重新出现并重连。true 表示已恢复可写。 */
    fun waitAndReopen(timeoutMs: Long, shouldStop: () -> Boolean, onTick: (Int) -> Unit): Boolean
}

/**
 * 以“一个完整作业单元”为单位发送数据，链路断开后按断开性质决定恢复方式。
 *
 * 为什么不做无条件的字节级断点续传（1.0.24 的做法，实测失败）：
 *
 * 1. USB Printer Class 的 Bulk OUT 没有任何应用层应答或续传握手机制。
 * 2. 线被拔掉时打印机的 USB 控制器会复位，固件随之丢弃 ZjStream 解析状态与
 *    未收完的半页光栅（用户实测：第 1 页半截空白，后续页全部不再打）。
 * 3. 重连后从半页中间的字节接着写，打印机看到的是既没有 UEL、也没有 "JZJZ" 的
 *    残余字节，解析器直接当垃圾丢掉，直到出现下一个合法作业头为止——
 *    而旧做法此后不再发作业头，于是整批后续页面全部“静默消失”。
 *
 * 因此本类的策略是：
 *
 * - **页是可恢复的最小单位**。上层把每一页包成独立 PJL 作业
 *   （UEL + 作业头 + 页光栅 + 作业尾）后交给 [sendUnit] 一次发完。
 * - 断开且设备被重新枚举 → 从这一页的第 0 字节**整页重发**，前面已完成的页不回退。
 * - 没有断开、只是长时间停顿 → 仍从断点续写，避免把一页重打两遍。
 *
 * 代价：正在打的那一页会先出一张半截废纸，重连后再完整打一份。这是固件行为决定的
 * 物理代价，无法避免；但它保证了“已出纸的页不重复、断掉的那页一定完整打出来”。
 */
class JobSender(
    private val transport: JobTransport,
    private val reconnectTimeoutMs: Long,
    /** 等待重连期间回调：当前步骤标签 + 已等待秒数（用于进度提示）。 */
    private val onWaiting: (label: String, elapsedSec: Int) -> Unit = { _, _ -> },
    /** 设备重新出现、开始整页重发前回调。 */
    private val onRestarting: (label: String) -> Unit = {},
    /** 每次重连成功后回调（用于刷新 UI 连接状态）。 */
    private val onReconnected: () -> Unit = {}
) {

    private companion object {
        /** 连续多少次“一个字都没写进去”就判定管道坏了，避免无限重连空转。 */
        const val MAX_NO_PROGRESS = 5
        const val MAX_TRANSIENT_RETRIES = 8
    }

    /**
     * 把 [data] 完整写到打印机；中途断连则等待重连，必要时整单元重发。
     *
     * 重发次数不设上限（用户定稿）：只要没判定固件卡死，就一直接着打；
     * 真正的终止条件是等待重连超时、管道持续无进展，或续打后无出纸被判定卡死。
     *
     * @throws InterruptedException 用户取消
     * @throws PrintException 等待重连超时（设备真的没回来）或管道长时间无进展
     */
    fun sendUnit(data: ByteArray, label: String, cancelled: () -> Boolean) {
        while (true) {
            when (attempt(data, label, cancelled)) {
                Outcome.DONE -> return
                Outcome.RESTART -> onRestarting(label)
            }
        }
    }

    /**
     * 以“一份文档”为单位连续发送多页：开头只发一次作业头，结尾只发一次作业尾，
     * 页与页之间不再插入 UEL / START_DOC。
     *
     * 为什么必须这样：P1106 在上一页还在解析或出纸时收到新的 UEL，会把排队中的
     * 作业丢掉。1.0.30 实测连续发送 4 份单页文档只出 2 张，第 3 张起打印机不再
     * 响应；而诊断页用“单作业多页”一次发 4 页则正常。因此正式路径也把所有页
     * 放进同一份作业，发送速度交给 USB Bulk OUT 的 NAK 背压自然限制。
     *
     * 断连恢复以“页”为最小单位：物理断开复位了固件，作业上下文随之丢失，
     * 因此重连后必须重发作业头再整页重发（1.0.50 实测不重发作业头则一页不出）。
     * 已出纸的页不回退、不重发。
     *
     * [begin] 参数保留用于兼容：当前实现始终用普通作业头，不使用 @PJL JOB START
     * （1.0.45/46 实测 START 会被固件当成新作业并 USER_CANCELED）。
     */
    fun sendDocument(
        pageCount: Int,
        begin: (startPage: Int) -> ByteArray,
        end: () -> ByteArray,
        page: (Int) -> ByteArray,
        label: (Int) -> String,
        cancelled: () -> Boolean,
        onPageDone: (Int) -> Unit = {},
        /**
         * 物理重连后、任何新作业字节发出前处理旧作业。
         * 入参是当前中断页索引；返回全新普通作业应发送的第一页索引。
         */
        settleInterruptedJob: (interruptedPage: Int) -> Int = { it }
    ) {
        var i = 0
        // 作业头先发一次；物理断开后固件已丢掉作业上下文，必须重发作业头再续页。
        sendUnit(begin(0), "作业头", cancelled)

        while (true) {
            while (i < pageCount) {
                if (cancelled()) throw InterruptedException()
                val interruptedPage = i
                var resumePage = interruptedPage
                when (
                    attempt(page(i), label(i), cancelled, beforePhysicalRestart = {
                        resumePage = settleInterruptedJob(interruptedPage).coerceIn(0, pageCount)
                    })
                ) {
                    Outcome.DONE -> {
                        onPageDone(i)
                        i++
                    }
                    Outcome.RESTART -> {
                        i = resumePage
                        // 旧作业已经确认所有页出纸时，不再创建一个空的新作业。
                        if (i >= pageCount) return
                        // 只用普通 @PJL JOB 另起全新作业，从恢复协调器确定的剩余页开始；
                        // START=n 会被 P1106 固件取消，且绝不回退重发已确认出纸页。
                        sendUnit(begin(0), "重新发送作业头", cancelled)
                        onRestarting(label(i))
                    }
                }
            }

            // 作业尾物理断连也可能发生在部分页尚无 PAGE 回执时。此时不能只补 END：
            // 必须按恢复索引另起普通作业，把未确认页补齐后再发新的作业尾。
            var resumeAfterTail = pageCount
            val outcome = attempt(end(), "作业尾", cancelled, beforePhysicalRestart = {
                resumeAfterTail = settleInterruptedJob(pageCount).coerceIn(0, pageCount)
            })
            if (outcome == Outcome.DONE || resumeAfterTail >= pageCount) return
            i = resumeAfterTail
            sendUnit(begin(0), "重新发送作业头", cancelled)
            onRestarting(label(i))
        }
    }

    private enum class Outcome { DONE, RESTART }

    /** 一次“从当前 offset 写到底”的尝试。返回 RESTART 表示需要整单元从 0 重发。 */
    private fun attempt(
        data: ByteArray,
        label: String,
        cancelled: () -> Boolean,
        beforePhysicalRestart: () -> Unit = {}
    ): Outcome {
        var offset = 0
        var reopenedOnce = false
        // 连续失败且毫无进展的次数：管道长期坏着（不拔线但写不进去）时不能无限重连空转
        var noProgress = 0
        while (offset < data.size) {
            if (cancelled()) throw InterruptedException()
            val generationBeforeWrite = transport.detachGeneration()
            val rc = transport.write(data, offset, data.size - offset, cancelled)
            if (rc >= 0) {
                offset += rc
                noProgress = 0
                continue
            }
            if (rc == -1) throw InterruptedException()
            if (rc == -4) {
                throw PrintException(
                    "打印机缺纸或卡纸，已暂停发送。\n请装好纸张后重新打印。"
                )
            }

            val detachedAtFailure = transport.wasDetached() ||
                transport.detachGeneration() != generationBeforeWrite
            if (!detachedAtFailure) {
                // 链路没断，只是停顿：固件解析器还在等这一页剩下的字节，从断点补齐即可。
                offset += transport.lastWritten()
                if (offset >= data.size) return Outcome.DONE
            }

            if (!detachedAtFailure && !transport.isTransientDisconnect()) {
                var reacquired = false
                repeat(MAX_TRANSIENT_RETRIES) { attempt ->
                    if (cancelled()) throw InterruptedException()
                    if (transport.reacquireConnection(1_500L)) {
                        reacquired = true
                        return@repeat
                    }
                    Thread.sleep(100L * (attempt + 1))
                }
                if (reacquired && transport.detachGeneration() == generationBeforeWrite &&
                    !transport.wasDetached()
                ) {
                    continue
                }
            }
            noProgress++
            // 重开设备后依然一个字节都写不进去：这不是“线断了”，而是打印机根本没在
            // 取数据（深度休眠或端点卡死）。继续按 90 秒×多次等下去，界面会长时间
            // 毫无变化，用户只能强退。直接给出可操作的处置方式。
            if (!detachedAtFailure && offset == 0 && reopenedOnce) {
                throw PrintException(
                    "打印机没有接收任何数据（USB 通道无响应）。\n" +
                        "请给打印机断电重启，等自检结束后再试。"
                )
            }
            if (noProgress > MAX_NO_PROGRESS) {
                throw PrintException(
                    "USB 数据管道异常（连续 $MAX_NO_PROGRESS 次未写入任何数据）。\n" +
                        "请拔下 USB 线重新插好，或更换 USB 线后重试。"
                )
            }

            // 首包就发不出去：先尝试重开设备（内核侧管道异常时重开可恢复），不进入长时间等待
            if (!detachedAtFailure && offset == 0 && !reopenedOnce) {
                reopenedOnce = true
                if (transport.reopen() &&
                    transport.detachGeneration() == generationBeforeWrite &&
                    !transport.wasDetached()
                ) continue
            }

            val ok = transport.waitAndReopen(
                reconnectTimeoutMs,
                shouldStop = cancelled,
                onTick = { sec -> onWaiting(label, sec) }
            )
            if (!ok) {
                if (cancelled()) throw InterruptedException()
                throw PrintException(
                    "USB 连接中断，等待重连超时（${reconnectTimeoutMs / 1000} 秒）。\n" +
                        "请确认打印机已通电、USB 线已插好，然后重试。"
                )
            }
            reopenedOnce = false
            onReconnected()

            // 物理断开后，在任何新作业字节发出前先收尾旧作业；收尾失败会抛错并中止。
            val detachedDuringRecovery = transport.detachGeneration() != generationBeforeWrite
            if (detachedAtFailure || detachedDuringRecovery || transport.wasDetached()) {
                beforePhysicalRestart()
                return Outcome.RESTART
            }
            // 未断开 → 继续从 offset 写
        }
        return Outcome.DONE
    }
}
