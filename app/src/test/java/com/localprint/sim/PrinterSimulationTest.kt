package com.localprint.sim

import com.localprint.print.JobSender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 用真实 PJL / ZjStream 结构对照“发送策略 × 固件行为”。
 *
 * 页体约 0.9MB、接收缓冲 2MB，量级与 P1106 实测接近。重点不是断言真机一定
 * 采用某种固件实现，而是比较不同机制留下的“页面指纹”，再与用户实测对照。
 */
class PrinterSimulationTest {

    // ------------------------------------------------------------ 真实格式的测试流

    private fun chunk(type: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val size = 16 + payload.size
        return byteArrayOf(
            (size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte(),
            (type ushr 24).toByte(), (type ushr 16).toByte(), (type ushr 8).toByte(), type.toByte(),
            0, 0, 0, 0,
            0, 0,
            0x5A, 0x5A
        ) + payload
    }

    private val uel = byteArrayOf(0x1B) + "%-12345X".toByteArray()

    /** 与 nativeBeginJob 同构：UEL + PJL JOB + 第二个 UEL + JZJZ + START_DOC。 */
    private val beginJob =
        uel + "@PJL JOB\n".toByteArray() +
            "@PJL SET JAMRECOVERY=OFF\n@PJL SET DENSITY=3\n".toByteArray() +
            uel + "JZJZ".toByteArray() + chunk(0, ByteArray(24))

    /** 与 nativeEndJob 同构：END_DOC + UEL + PJL EOJ + UEL。 */
    private val endJob = chunk(1) + uel + "@PJL EOJ\n".toByteArray() + uel

    /** START_PAGE + BIH + BID + END_JBIG + END_PAGE。 */
    private fun page(seed: Int, bodySize: Int = 900_000): ByteArray {
        val body = ByteArray(bodySize) { ((it * 31 + seed) and 0xFF).toByte() }
        return chunk(2, ByteArray(56)) + chunk(4, ByteArray(24)) +
            chunk(5, body) + chunk(6) + chunk(3)
    }

    private fun independentJobs(pages: List<ByteArray>): List<ByteArray> =
        pages.map { beginJob + it + endJob }

    private fun singleJob(pages: List<ByteArray>): List<ByteArray> =
        listOf(beginJob + pages.reduce { acc, p -> acc + p } + endJob)

    private fun send(usb: VirtualUsb, data: ByteArray) {
        var offset = 0
        while (offset < data.size) {
            val rc = usb.write(data, offset, data.size - offset) { false }
            if (rc <= 0) throw AssertionError("虚拟 USB 写入失败：rc=$rc，offset=$offset/${data.size}")
            offset += rc
        }
    }

    private fun sendAll(usb: VirtualUsb, streams: List<ByteArray>) = streams.forEach { send(usb, it) }

    private fun assertObservedFingerprint(pages: List<ByteArray>, printer: VirtualPrinter) {
        val got = printer.pageEnqueued()
        assertEquals("四页都应留下观测记录", 4, got.size)
        assertEquals("第 1 页完整", pages[0].size, got[0])
        assertEquals("第 2 页完整", pages[1].size, got[1])
        assertTrue("第 3 页只进入一部分：${got[2]}/${pages[2].size}", got[2] > 0 && got[2] < pages[2].size)
        assertEquals("第 4 页完全进不了缓冲", 0, got[3])
    }

    // ------------------------------------------------------------ 缓冲溢出：DROP

    @Test
    fun drop_singleJob_reproducesTwoFullOnePartialOneLost() {
        val pages = (1..4).map { page(it) }
        val printer = VirtualPrinter(capacity = 2_000_000, overflow = VirtualPrinter.Overflow.DROP)
        val usb = VirtualUsb(printer)

        sendAll(usb, singleJob(pages))

        assertObservedFingerprint(pages, printer)
        assertEquals("四页的字节都被 USB 接收，丢页发生在接收之后", 0, printer.clearedBytes)
    }

    @Test
    fun drop_independentJobs_reproduceSameFingerprint() {
        val pages = (1..4).map { page(it) }
        val printer = VirtualPrinter(capacity = 2_000_000, overflow = VirtualPrinter.Overflow.DROP)
        val usb = VirtualUsb(printer)

        sendAll(usb, independentJobs(pages))

        assertObservedFingerprint(pages, printer)
    }

    // ------------------------------------------------------------ 正常硬件背压

    @Test
    fun backpressure_slowPrinterEventuallyReceivesEveryPageWithoutLoss() {
        val pages = (1..4).map { page(it) }
        val printer = VirtualPrinter(
            capacity = 2_000_000,
            overflow = VirtualPrinter.Overflow.BACKPRESSURE,
            bytesPerMs = 4_000
        )
        val usb = VirtualUsb(printer)

        sendAll(usb, singleJob(pages))

        assertEquals("背压只让主机等待，不应制造半页或丢页", pages.map { it.size }, printer.pageEnqueued())
        assertTrue("打印引擎已经消耗过数据", printer.pagePrinted().sum() > 0)
        assertTrue("任意时刻都不应超过缓冲容量", printer.bufferedBytes() <= 2_000_000)
        assertEquals(0, printer.clearedBytes)
    }

    @Test
    fun backpressure_withoutPrinting_timesOutInsteadOfSilentlyDropping() {
        val pages = (1..2).map { page(it) }
        val printer = VirtualPrinter(capacity = 1_000_000, overflow = VirtualPrinter.Overflow.BACKPRESSURE)
        val usb = VirtualUsb(printer, maxStallMs = 10)
        val streams = independentJobs(pages)
        send(usb, streams[0])

        val rc = usb.write(streams[1], 0, streams[1].size) { false }

        assertEquals("缓冲满且打印引擎不动时必须表现为写超时", -2, rc)
        assertTrue("超时前已写入的字节数应如实返回", usb.lastWritten() > 0)
        val got = printer.pageEnqueued()
        assertEquals(pages[0].size, got[0])
        assertTrue("第二页只被部分接收，而不是 ACK 后消失", got[1] > 0 && got[1] < pages[1].size)
    }

    // ------------------------------------------------------------ 新作业清队列嫌疑

    @Test
    fun newJobClearsQueue_independentJobsLoseEarlierUnprintedPages() {
        val pages = (1..3).map { page(it, bodySize = 9_000) }
        val printer = VirtualPrinter(capacity = 1_000_000, uelClearsQueue = true)
        val usb = VirtualUsb(printer)

        sendAll(usb, independentJobs(pages))

        assertEquals(listOf(0, 0, pages[2].size), printer.pageEnqueued())
        assertEquals(pages[0].size.toLong(), printer.pageCleared()[0])
        assertEquals(pages[1].size.toLong(), printer.pageCleared()[1])
        assertEquals(0, printer.pageCleared()[2])
    }

    @Test
    fun newJobClearsQueue_singleJobDoesNotLoseItsPages() {
        val pages = (1..3).map { page(it, bodySize = 9_000) }
        val printer = VirtualPrinter(capacity = 1_000_000, uelClearsQueue = true)
        val usb = VirtualUsb(printer)

        sendAll(usb, singleJob(pages))

        assertEquals("同一个作业内没有下一次 JOB 复位", pages.map { it.size }, printer.pageEnqueued())
        assertEquals("作业开头清掉的只是 PJL 命令头，任何页都不应被清", listOf(0L, 0L, 0L), printer.pageCleared())
    }

    // ------------------------------------------------------------ 物理拔线与恢复

    @Test
    fun physicalDisconnect_realJobSenderReprintsOnlyInterruptedPage() {
        val pages = (1..3).map { page(it, bodySize = 9_000) }
        val units = independentJobs(pages)
        val printer = VirtualPrinter(
            capacity = 1_000_000,
            overflow = VirtualPrinter.Overflow.BACKPRESSURE,
            bytesPerMs = 1_000
        )
        val usb = VirtualUsb(printer)
        val sender = JobSender(usb, reconnectTimeoutMs = 1_000)

        sender.sendUnit(units[0], "第1页") { false }
        printer.advancePrint(1_000) // 第 1 页已出纸，随后拔线不应把它清掉
        usb.disconnectAt(usb.acceptedBytes + units[1].size / 2)
        sender.sendUnit(units[1], "第2页") { false }
        sender.sendUnit(units[2], "第3页") { false }

        val enqueued = printer.pageEnqueued()
        assertEquals("断掉的半页留下一条记录，重连后新起一条完整页记录", 4, enqueued.size)
        assertEquals(pages[0].size, enqueued[0])
        assertEquals("第 1 页已打印，不受复位影响", enqueued[0], printer.pagePrinted()[0])
        assertEquals("断掉的第 2 页未打印部分被清掉", 0, enqueued[1])
        assertTrue(printer.pageCleared()[1] > 0)
        assertEquals("重连后第 2 页完整重发", pages[1].size, enqueued[2])
        assertEquals("第 3 页只发一次且完整", pages[2].size, enqueued[3])
        assertEquals(1, usb.reconnects)
    }

    @Test
    fun oddSizedUsbWrites_preserveExactPageAccounting() {
        val pages = (1..2).map { page(it, bodySize = 20_000) }
        val printer = VirtualPrinter(capacity = 1_000_000)
        val usb = VirtualUsb(printer, chunkBytes = 127)

        sendAll(usb, singleJob(pages))

        assertEquals(pages.map { it.size }, printer.pageEnqueued())
        assertEquals(listOf(true, true), printer.pageEnded())
    }

    // ------------------------------------------------------------ P1106 有状态断连恢复

    @Test
    fun p1106_softwareEoj_getsNoOldJobEnd() {
        P1106RecoverySimulation.firmwareIgnoresSoftwareEoj()
    }

    @Test
    fun p1106_prematureRestart_reproducesNewPageLoss() {
        P1106RecoverySimulation.prematureRestartDropsNewPages()
    }

    @Test
    fun p1106_oldJobEnd_withoutPageAcks_stillReleasesRecovery() {
        P1106RecoverySimulation.oldJobEndThenFreshJobPrintsRemaining()
    }

    @Test
    fun p1106_freshRecovery_plainHeaderSkipsAcknowledgedPages() {
        P1106RecoverySimulation.freshRecoveryUsesPlainJobHeaderAndSkipsPrintedPages()
    }

    @Test
    fun p1106_pageAcks_doNotReleaseOldJob() {
        P1106RecoverySimulation.pageAcksDoNotReleaseOldJob()
    }

    @Test
    fun p1106_missingOldJobEnd_timesOutAt45Seconds() {
        P1106RecoverySimulation.missingOldJobEndTimesOutAt45Seconds()
    }

    @Test
    fun p1106_resumeOnlyRemainingPages_withStartYieldsZeroPages() {
        P1106RecoverySimulation.resumeOnlyRemainingPagesYieldsZeroPages()
    }

    @Test
    fun p1106_restartBeforeOldJobRelease_isCancelled() {
        P1106RecoverySimulation.restartWithoutSecondUnplugIsCancelled()
    }

    @Test
    fun p1106_secondUnplugAfterTimeout_printsRemainingWithoutDuplicates() {
        P1106RecoverySimulation.secondUnplugThenResumePrintsRemaining()
    }

    @Test
    fun p1106_secondUnplugJobEndLost_stillResumes() {
        P1106RecoverySimulation.secondUnplugJobEndLostStillResumes()
    }

    @Test
    fun p1106_resumedJobWithoutAcks_isNotDeclaredStuck() {
        P1106RecoverySimulation.resumedJobWithoutAcksIsNotDeclaredStuck()
    }

    @Test
    fun transientStall_retriesCurrentOffsetWithoutRestartingJob() {
        val pages = (1..2).map { page(it, bodySize = 20_000) }
        val printer = VirtualPrinter(
            capacity = 100_000,
            overflow = VirtualPrinter.Overflow.BACKPRESSURE,
            bytesPerMs = 2_000
        )
        val usb = VirtualUsb(printer)
        val sender = JobSender(usb, reconnectTimeoutMs = 1_000)
        // 必须用真实作业头（含 UEL + JZJZ），否则虚拟打印机无法进入 ZjStream 解析，
        // 页数据只会被当成 PJL 文本，pageEnqueued 永远为 0。
        val begin = beginJob
        val firstPage = pages[0]

        usb.stallOnceAt(usb.acceptedBytes + firstPage.size / 3)
        sender.sendDocument(
            pageCount = 1,
            begin = { begin },
            end = { endJob },
            page = { firstPage },
            label = { "第1页" },
            cancelled = { false }
        )

        assertEquals("瞬断重试后仍完整发送一页", firstPage.size, printer.pageEnqueued().sum())
        assertEquals("瞬断只补发剩余字节，不重发整页", 1, printer.pageEnqueued().size)
        assertTrue("瞬断不重发作业头，最多等一次链路恢复", usb.reconnects <= 1)
    }

    @Test
    fun repeatedTransientStalls_completeWithoutRecoveryPrompt() {
        val pages = (1..2).map { page(it, bodySize = 12_000) }
        val printer = VirtualPrinter(
            capacity = 100_000,
            overflow = VirtualPrinter.Overflow.BACKPRESSURE,
            bytesPerMs = 4_000
        )
        val usb = VirtualUsb(printer)
        val sender = JobSender(usb, reconnectTimeoutMs = 1_000)

        usb.stallOnceAt(7_000)
        usb.disconnectAt(-1)
        sender.sendDocument(
            pageCount = pages.size,
            begin = { beginJob },
            end = { endJob },
            page = { pages[it] },
            label = { "第${it + 1}页" },
            cancelled = { false }
        )

        assertEquals(pages.map { it.size }, printer.pageEnqueued().take(pages.size))
    }
}
