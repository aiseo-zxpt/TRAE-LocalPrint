package com.localprint.sim

import com.localprint.print.JobSender

/** 三组功能的归属：基本文件打印、连续发送、断连恢复。 */
enum class SimGroup(val title: String) {
    BASIC("功能一 · 图片 / Word / PDF 基本打印"),
    CONTINUOUS("功能二 · 连续发送与发送后拔线"),
    RECONNECT("功能三 · 中途拔线再重连")
}

data class SimCheck(
    val group: SimGroup,
    val name: String,
    val passed: Boolean,
    val detail: String
)

/** 与 nativeBeginJob / nativePageEncode / nativeEndJob 同构的纯 JVM 测试流。 */
internal object SimFixtures {
    private val uel = byteArrayOf(0x1B) + "%-12345X".toByteArray()

    fun chunk(type: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val size = 16 + payload.size
        return byteArrayOf(
            (size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte(),
            (type ushr 24).toByte(), (type ushr 16).toByte(), (type ushr 8).toByte(), type.toByte(),
            0, 0, 0, 0,
            0, 0,
            0x5A, 0x5A
        ) + payload
    }

    val beginJob =
        uel + "@PJL JOB\n".toByteArray() +
            "@PJL SET JAMRECOVERY=OFF\n@PJL SET DENSITY=3\n".toByteArray() +
            uel + "JZJZ".toByteArray() + chunk(0, ByteArray(24))

    val endJob = chunk(1) + uel + "@PJL EOJ\n".toByteArray() + uel

    /**
     * 断连续接作业头：与 [beginJob] 同构，但按 HP PJL Job Recovery
     * 把 `@PJL JOB` 换成 `@PJL JOB START=n`，表示同一份作业从第 n 页继续。
     */
    fun resumeBeginJob(startPage: Int): ByteArray =
        uel + "@PJL JOB START=$startPage\n".toByteArray() +
            "@PJL SET JAMRECOVERY=OFF\n@PJL SET DENSITY=3\n".toByteArray() +
            uel + "JZJZ".toByteArray() + chunk(0, ByteArray(24))

    fun page(seed: Int, bodySize: Int = 180_000): ByteArray {
        val body = ByteArray(bodySize) { ((it * 31 + seed) and 0xFF).toByte() }
        return chunk(2, ByteArray(56)) + chunk(4, ByteArray(24)) +
            chunk(5, body) + chunk(6) + chunk(3)
    }

    fun independentJobs(pages: List<ByteArray>): List<ByteArray> =
        pages.map { beginJob + it + endJob }

    fun singleJob(pages: List<ByteArray>): List<ByteArray> =
        listOf(beginJob + pages.reduce { acc, p -> acc + p } + endJob)
}

/**
 * 不依赖 Android 的全自动协议套件。APP 与 JVM 回归运行的是同一组场景，
 * 通过表示“模型按预期工作／风险被正确识别”，不表示真机一定采用该固件行为。
 */
object SimulationCore {

    private data class Case(
        val group: SimGroup,
        val name: String,
        val block: () -> String
    )

    fun run(
        cancelled: () -> Boolean = { false },
        onCheck: (SimCheck) -> Unit = {}
    ): List<SimCheck> {
        val cases = listOf(
            Case(SimGroup.CONTINUOUS, "慢速打印 + USB 背压：连续发送不丢页", ::backpressureNoLoss),
            Case(SimGroup.CONTINUOUS, "缓冲满且打印停滞：必须超时而非假成功", ::backpressureTimeout),
            Case(SimGroup.CONTINUOUS, "ACK 后静默丢弃：识别半页与整页丢失", ::dropDetected),
            Case(SimGroup.CONTINUOUS, "页间 UEL 清队列风险：单作业作对照", ::uelRiskDetected),
            Case(SimGroup.CONTINUOUS, "发送完拔线：保留缓冲时可继续打印", ::unplugWithRetainedQueue),
            Case(SimGroup.CONTINUOUS, "发送完拔线：清缓冲时明确判为不安全", ::unplugWithClearedQueue),
            Case(SimGroup.CONTINUOUS, "背压超时后恢复：从断点续写而非重打", ::backpressureRecovery),
            Case(SimGroup.RECONNECT, "页中拔线：只整页重发被中断页", ::disconnectMidPage),
            Case(SimGroup.RECONNECT, "页边界拔线：已完成页不重复", ::disconnectAtBoundary),
            Case(SimGroup.RECONNECT, "连续多页各断一次：最终每页恰好一份", ::multipleDisconnects),
            Case(SimGroup.RECONNECT, "奇数 USB 分片：协议与页字节数保持完整", ::oddChunks),
            Case(SimGroup.RECONNECT, "发送中取消：立即停止且不伪报完成", ::cancelDuringWrite),
            Case(
                SimGroup.RECONNECT,
                "软件 EOJ 无回执：确认旧方案失效",
                P1106RecoverySimulation::firmwareIgnoresSoftwareEoj
            ),
            Case(
                SimGroup.RECONNECT,
                "过早重开作业：新页被取消窗口吞掉",
                P1106RecoverySimulation::prematureRestartDropsNewPages
            ),
            Case(
                SimGroup.RECONNECT,
                "旧 JOB END 后普通新作业：只打剩余页",
                P1106RecoverySimulation::freshRecoveryUsesPlainJobHeaderAndSkipsPrintedPages
            ),
            Case(
                SimGroup.RECONNECT,
                "PAGE 全漏报：旧 JOB END 仍可放行恢复",
                P1106RecoverySimulation::oldJobEndThenFreshJobPrintsRemaining
            ),
            Case(
                SimGroup.RECONNECT,
                "PAGE 不等于释放：只凭旧 JOB END 放行",
                P1106RecoverySimulation::pageAcksDoNotReleaseOldJob
            ),
            Case(
                SimGroup.RECONNECT,
                "45 秒无旧 JOB END：提示再次拔插",
                P1106RecoverySimulation::missingOldJobEndTimesOutAt45Seconds
            ),
            Case(
                SimGroup.RECONNECT,
                "再次拔插后恢复：普通新作业只打剩余页",
                P1106RecoverySimulation::secondUnplugThenResumePrintsRemaining
            ),
            Case(
                SimGroup.RECONNECT,
                "续打 30 秒无回执：正常出纸且不误报卡死",
                P1106RecoverySimulation::resumedJobWithoutAcksIsNotDeclaredStuck
            )
        )
        val results = ArrayList<SimCheck>(cases.size)
        for (case in cases) {
            if (cancelled()) throw InterruptedException()
            val result = try {
                SimCheck(case.group, case.name, true, case.block())
            } catch (e: InterruptedException) {
                throw e
            } catch (t: Throwable) {
                SimCheck(
                    case.group,
                    case.name,
                    false,
                    "未通过：${t.message ?: t.javaClass.simpleName}"
                )
            }
            results += result
            onCheck(result)
        }
        return results
    }

    private fun send(usb: VirtualUsb, data: ByteArray, cancelled: () -> Boolean = { false }) {
        var offset = 0
        while (offset < data.size) {
            val rc = usb.write(data, offset, data.size - offset, cancelled)
            check(rc > 0) { "虚拟 USB 写入失败：rc=$rc，offset=$offset/${data.size}" }
            offset += rc
        }
    }

    private fun sendAll(usb: VirtualUsb, streams: List<ByteArray>) = streams.forEach { send(usb, it) }

    private fun printAll(printer: VirtualPrinter) {
        check(printer.bytesPerMs > 0) { "打印速率为 0，无法推进打印引擎" }
        printer.advancePrint(100_000)
        check(printer.bufferedBytes() == 0) { "仍有 ${printer.bufferedBytes()} 字节未打印" }
    }

    private fun assertCompletePages(printer: VirtualPrinter, expected: List<ByteArray>) {
        check(printer.pageEnqueued() == expected.map { it.size }) {
            "页接收字节不符：${printer.pageEnqueued()}，期望 ${expected.map { it.size }}"
        }
        check(printer.pageEnded().all { it }) { "存在未收到 END_PAGE 的页" }
    }

    private fun backpressureNoLoss(): String {
        val pages = (1..4).map { SimFixtures.page(it) }
        val printer = VirtualPrinter(
            capacity = 400_000,
            overflow = VirtualPrinter.Overflow.BACKPRESSURE,
            bytesPerMs = 4_000
        )
        val usb = VirtualUsb(printer)
        sendAll(usb, SimFixtures.singleJob(pages))
        assertCompletePages(printer, pages)
        printAll(printer)
        check(printer.pagePrinted() == pages.map { it.size }) { "最终打印页字节不完整" }
        return "4 页连续发完并全部打印；缓冲峰值受背压限制，无半页、无丢页"
    }

    private fun backpressureTimeout(): String {
        val pages = (1..2).map { SimFixtures.page(it, bodySize = 20_000) }
        val printer = VirtualPrinter(capacity = 25_000, overflow = VirtualPrinter.Overflow.BACKPRESSURE)
        val usb = VirtualUsb(printer, maxStallMs = 10)
        val units = SimFixtures.independentJobs(pages)
        send(usb, units[0])
        val rc = usb.write(units[1], 0, units[1].size) { false }
        check(rc == -2) { "缓冲满且打印不动时返回 $rc，而不是写超时" }
        check(usb.lastWritten() > 0) { "超时前的部分写入没有如实记录" }
        check(printer.pageEnqueued()[1] < pages[1].size) { "第二页不应被当作完整接收" }
        return "已识别部分写入与超时；不能把 USB 调用返回当作整页打印成功"
    }

    private fun dropDetected(): String {
        val pages = (1..4).map { SimFixtures.page(it) }
        val printer = VirtualPrinter(capacity = 400_000, overflow = VirtualPrinter.Overflow.DROP)
        val usb = VirtualUsb(printer)
        sendAll(usb, SimFixtures.singleJob(pages))
        val got = printer.pageEnqueued()
        check(got.size == 4) { "应留下 4 页观测记录" }
        check(got[0] == pages[0].size && got[1] == pages[1].size) { "前两页应完整" }
        check(got[2] > 0 && got[2] < pages[2].size) { "第三页应呈半页指纹" }
        check(got[3] == 0) { "第四页应呈整页丢失指纹" }
        return "复现“2 页完整 + 1 页半截 + 1 页丢失”；这种固件不能靠全速发送解决"
    }

    private fun uelRiskDetected(): String {
        val pages = (1..3).map { SimFixtures.page(it, bodySize = 9_000) }
        val separatePrinter = VirtualPrinter(capacity = 1_000_000, uelClearsQueue = true)
        sendAll(VirtualUsb(separatePrinter), SimFixtures.independentJobs(pages))
        check(separatePrinter.pageEnqueued() == listOf(0, 0, pages[2].size)) {
            "独立作业未复现 UEL 清队列风险"
        }
        val singlePrinter = VirtualPrinter(capacity = 1_000_000, uelClearsQueue = true)
        sendAll(VirtualUsb(singlePrinter), SimFixtures.singleJob(pages))
        assertCompletePages(singlePrinter, pages)
        return "逐页独立作业会清掉前两页；单作业多页对照完整，已定位 UEL 风险"
    }

    private fun unplugWithRetainedQueue(): String {
        val pages = (1..3).map { SimFixtures.page(it, bodySize = 9_000) }
        val printer = VirtualPrinter(
            capacity = 1_000_000,
            overflow = VirtualPrinter.Overflow.BACKPRESSURE,
            disconnectClearsQueue = false,
            bytesPerMs = 1_000
        )
        val usb = VirtualUsb(printer)
        sendAll(usb, SimFixtures.independentJobs(pages))
        val before = printer.bufferedBytes()
        check(before > 0) { "发送完成后缓冲不应为空" }
        usb.detach()
        check(printer.bufferedBytes() == before) { "保留型固件不应因拔线清空缓冲" }
        printAll(printer)
        check(printer.pagePrinted() == pages.map { it.size }) { "拔线后保留的页未全部打印" }
        return "仅对“拔线保留队列”的固件成立：发送完整接收后，可离线慢慢打印"
    }

    private fun unplugWithClearedQueue(): String {
        val pages = (1..3).map { SimFixtures.page(it, bodySize = 9_000) }
        val printer = VirtualPrinter(
            capacity = 1_000_000,
            overflow = VirtualPrinter.Overflow.BACKPRESSURE,
            disconnectClearsQueue = true,
            bytesPerMs = 1_000
        )
        val usb = VirtualUsb(printer)
        sendAll(usb, SimFixtures.independentJobs(pages))
        check(printer.bufferedBytes() > 0) { "测试前应有未打印数据" }
        usb.detach()
        check(printer.clearedBytes > 0 && printer.bufferedBytes() == 0) { "未复现拔线清队列" }
        check(printer.pagePrinted().sum() == 0) { "清队列后不应再凭空出纸" }
        return "发送完成 ≠ 可以安全拔线：此固件会丢失全部未打印数据，必须等出纸结束"
    }

    private fun backpressureRecovery(): String {
        val page = SimFixtures.page(7, bodySize = 20_000)
        val unit = SimFixtures.independentJobs(listOf(page)).single()
        val printer = VirtualPrinter(capacity = 12_000, overflow = VirtualPrinter.Overflow.BACKPRESSURE)
        val usb = VirtualUsb(printer, maxStallMs = 5)
        var restarts = 0
        val sender = JobSender(
            usb,
            reconnectTimeoutMs = 1_000,
            onWaiting = { _, _ -> printer.bytesPerMs = 1_000 },
            onRestarting = { restarts++ }
        )
        sender.sendUnit(unit, "背压恢复页") { false }
        assertCompletePages(printer, listOf(page))
        check(restarts == 0) { "非物理断开不应整页重发" }
        check(usb.reconnects == 1) { "应只恢复一次管道" }
        printAll(printer)
        return "打印引擎恢复后从断点补齐同一页；未整页重发、未产生重复页"
    }

    private fun disconnectMidPage(): String {
        val pages = (1..3).map { SimFixtures.page(it, bodySize = 9_000) }
        val units = SimFixtures.independentJobs(pages)
        val printer = VirtualPrinter(
            capacity = 1_000_000,
            overflow = VirtualPrinter.Overflow.BACKPRESSURE,
            bytesPerMs = 1_000
        )
        val usb = VirtualUsb(printer)
        val sender = JobSender(usb, reconnectTimeoutMs = 1_000)
        sender.sendUnit(units[0], "第1页") { false }
        printAll(printer)
        usb.disconnectAt(usb.acceptedBytes + units[1].size / 2)
        sender.sendUnit(units[1], "第2页") { false }
        sender.sendUnit(units[2], "第3页") { false }
        check(printer.pageEnqueued().size == 4) { "应包含第2页的半截记录与完整重发记录" }
        check(printer.pageEnqueued()[0] == pages[0].size) { "第1页被改变" }
        check(printer.pagePrinted()[0] == pages[0].size) { "第1页不应被断连清掉" }
        check(printer.pageEnqueued()[1] == 0 && printer.pageCleared()[1] > 0) { "半截页应被清除" }
        check(printer.pageEnqueued()[2] == pages[1].size) { "第2页未完整重发" }
        check(printer.pageEnqueued()[3] == pages[2].size) { "第3页未完整发送" }
        check(usb.reconnects == 1) { "重连次数异常" }
        return "第1页保持完成；第2页半截作废并完整重发；第3页只发送一次"
    }

    private fun disconnectAtBoundary(): String {
        val pages = (1..2).map { SimFixtures.page(it, bodySize = 9_000) }
        val units = SimFixtures.independentJobs(pages)
        val printer = VirtualPrinter(
            capacity = 1_000_000,
            overflow = VirtualPrinter.Overflow.BACKPRESSURE,
            bytesPerMs = 1_000
        )
        val usb = VirtualUsb(printer)
        val sender = JobSender(usb, reconnectTimeoutMs = 1_000)
        sender.sendUnit(units[0], "第1页") { false }
        printAll(printer)
        usb.disconnectAt(usb.acceptedBytes)
        sender.sendUnit(units[1], "第2页") { false }
        assertCompletePages(printer, pages)
        check(printer.pagePrinted()[0] == pages[0].size) { "页边界断连不应重打第1页" }
        check(usb.reconnects == 1) { "页边界断连应恢复一次" }
        return "断点落在下一页第 0 字节；重连后第2页完整，第1页没有重复"
    }

    private fun multipleDisconnects(): String {
        val pages = (1..4).map { SimFixtures.page(it, bodySize = 9_000) }
        val units = SimFixtures.independentJobs(pages)
        val printer = VirtualPrinter(
            capacity = 1_000_000,
            overflow = VirtualPrinter.Overflow.BACKPRESSURE,
            bytesPerMs = 1_000
        )
        val usb = VirtualUsb(printer)
        val sender = JobSender(usb, reconnectTimeoutMs = 1_000)
        sender.sendUnit(units[0], "第1页") { false }
        printAll(printer)
        for (i in 1..3) {
            usb.disconnectAt(usb.acceptedBytes + units[i].size / 2)
            sender.sendUnit(units[i], "第${i + 1}页") { false }
            printAll(printer)
        }
        val enqueued = printer.pageEnqueued()
        check(enqueued.size == 7) { "三次断连应留下 3 条半截记录和 4 条完整页记录" }
        for (i in pages.indices) {
            check(enqueued[i * 2] == pages[i].size) { "第${i + 1}页最终完整记录不正确" }
            if (i > 0) {
                check(enqueued[i * 2 - 1] == 0) { "第${i + 1}页半截记录未清除" }
            }
        }
        check(usb.reconnects == 3) { "应发生 3 次自动重连" }
        return "第2/3/4页各拔线一次并自动恢复；最终 4 页完整，已出纸页不回退"
    }

    private fun oddChunks(): String {
        val pages = (1..2).map { SimFixtures.page(it, bodySize = 20_000) }
        val printer = VirtualPrinter(capacity = 1_000_000)
        val usb = VirtualUsb(printer, chunkBytes = 127)
        sendAll(usb, SimFixtures.singleJob(pages))
        assertCompletePages(printer, pages)
        return "127 字节奇数分片跨 chunk 头与页体，2 页接收字节仍逐字节对齐"
    }

    private fun cancelDuringWrite(): String {
        val unit = SimFixtures.independentJobs(
            listOf(SimFixtures.page(1, bodySize = 20_000))
        ).single()
        val printer = VirtualPrinter(capacity = 1_000_000)
        val usb = VirtualUsb(printer, chunkBytes = 127)
        val sender = JobSender(usb, reconnectTimeoutMs = 1_000)
        var interrupted = false
        try {
            sender.sendUnit(unit, "取消测试页") { usb.acceptedBytes >= 1_000 }
        } catch (e: InterruptedException) {
            interrupted = true
        }
        check(interrupted) { "发送中取消没有中断 JobSender" }
        check(usb.acceptedBytes < unit.size) { "取消后仍把整个作业发完" }
        check(printer.pageEnded().none { it }) { "未发完的页不应被标记完整" }
        return "在 ${usb.acceptedBytes}/${unit.size} 字节处停止；未生成完成页记录"
    }
}
