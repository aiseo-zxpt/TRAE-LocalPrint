package com.localprint.print

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.math.min

/** 大端 32 位整数（与 ZjStream chunk 头一致）。 */
private fun be32(src: ByteArray, at: Int): Int =
    ((src[at].toInt() and 0xFF) shl 24) or ((src[at + 1].toInt() and 0xFF) shl 16) or
        ((src[at + 2].toInt() and 0xFF) shl 8) or (src[at + 3].toInt() and 0xFF)

/**
 * 模拟打印机终端 + 可编程断连的仿真测试。
 *
 * 关键建模（与 P1106 的实测行为一致）：
 * 打印机按 **PJL 作业** 为单位解析数据；USB 被拔掉时固件复位，**丢弃尚未收完的
 * 那个作业**（实测表现就是“一页半截空白，后续页全部不再打印”）。
 *
 * 因此在 [FakePrinter] 里，断连会把“当前未提交的作业”整段回滚——
 * 于是断言“最终提交的作业列表 == 期望列表”就等价于：
 *   - 已完成的页不重复；
 *   - 断掉的那一页完整打出来了；
 *   - 中途没有任何页被静默丢弃。
 *
 * chunk 头与 native 编码器（zjs_jni.c）完全一致：
 * size(4, BE) + type(4, BE) + items(4, BE) + reserved(2, BE) + signature(2 = 0x5A5A)。
 */
class JobSenderSimulationTest {

    // ------------------------------------------------------------ 模拟打印机

    /** 模拟打印机固件：按作业单元提交，断连时丢弃未收完的当前单元。 */
    private class FakePrinter(private val expected: List<ByteArray>) {
        /** 每个作业单元在整条流里的结束偏移。 */
        private val ends: List<Long> = run {
            var acc = 0L
            expected.map { acc += it.size; acc }
        }

        private var pending = ByteArrayOutputStream()
        private val committed = mutableListOf<ByteArray>()

        var connected = true
            private set
        /** 已收到的绝对字节数（断连时回滚到当前单元起点）。 */
        var total = 0L
            private set
        /** 被丢弃的未完成作业数（每张半截废纸算一个）。 */
        var discarded = 0
            private set

        fun accept(data: ByteArray, off: Int, len: Int) {
            pending.write(data, off, len)
            total += len
            while (committed.size < expected.size && total >= ends[committed.size]) {
                committed += pending.toByteArray()
                pending = ByteArrayOutputStream()
            }
        }

        /** 模拟拔线：固件复位，未收完的当前作业整段丢弃。 */
        fun disconnect() {
            if (!connected) return
            connected = false
            val done = committed.size
            if (done < expected.size) {
                discarded++
                total = if (done == 0) 0L else ends[done - 1]
                pending = ByteArrayOutputStream()
            }
        }

        fun reconnect() {
            connected = true
        }

        fun committedUnits(): List<ByteArray> = committed
    }

    /** 模拟 USB 传输：按脚本在累计字节位置拔线（断开）或停顿（不断开）。 */
    private class FakeTransport(
        private val printer: FakePrinter,
        breakPoints: List<Long> = emptyList(),
        stallPoints: List<Long> = emptyList(),
        private val reconnectOk: Boolean = true,
        private val chunkBytes: Int = 4096,
        /** 每次尝试都只写一小段就拔线，用于验证重试次数上限。 */
        private val breakEveryAttempt: Boolean = false,
        /** 连接还在但一个字节都写不进去，用于验证“无进展”熔断。 */
        private val failWithoutProgress: Boolean = false
    ) : JobTransport {
        private var last = 0
        private val breaks = breakPoints.sorted().toMutableList()
        private val stalls = stallPoints.sorted().toMutableList()
        private var detachEvents = 0L
        var reconnects = 0
            private set
        var reopens = 0
            private set

        override fun write(data: ByteArray, offset: Int, length: Int, cancelled: () -> Boolean): Int {
            last = 0
            if (!printer.connected) return -2
            if (failWithoutProgress) return -2
            var sent = 0
            while (sent < length) {
                if (cancelled()) { last = sent; return -1 }

                if (breakEveryAttempt) {
                    val n = minOf(chunkBytes, length - sent)
                    printer.accept(data, offset + sent, n)
                    sent += n
                    last = sent
                    disconnectPrinter()
                    return -2
                }

                // 停顿：链路没断，打印机还在，只是暂时不收数据
                val stallAt = stalls.firstOrNull()
                if (stallAt != null && printer.total >= stallAt) {
                    stalls.removeAt(0)
                    last = sent
                    return -2
                }

                val breakAt = breaks.firstOrNull()
                if (breakAt != null) {
                    val room = breakAt - printer.total
                    if (room <= 0) {
                        breaks.removeAt(0)
                        disconnectPrinter()
                        last = sent
                        return -2
                    }
                    val roomInt = room.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    val n = minOf(chunkBytes, length - sent, roomInt)
                    printer.accept(data, offset + sent, n)
                    sent += n
                    last = sent
                    continue
                }

                val n = minOf(chunkBytes, length - sent)
                printer.accept(data, offset + sent, n)
                sent += n
                last = sent
            }
            return sent
        }

        override fun lastWritten(): Int = last

        override fun detachGeneration(): Long = detachEvents

        private fun disconnectPrinter() {
            if (printer.connected) {
                printer.disconnect()
                detachEvents++
            }
        }

        /** 设备被拔掉后重开必然失败；链路还在时重开可以成功。 */
        override fun reopen(): Boolean {
            reopens++
            if (!printer.connected) return false
            return true
        }

        override fun wasDetached(): Boolean = !printer.connected

        override fun waitAndReopen(
            timeoutMs: Long, shouldStop: () -> Boolean, onTick: (Int) -> Unit
        ): Boolean {
            reconnects++
            if (!reconnectOk) return false
            printer.reconnect()
            return true
        }
    }

    /** 记录正式多页路径的重连与写入顺序，不关心页面光栅内容。 */
    private class RecoveryTransport(
        private val begin: ByteArray,
        private val end: ByteArray,
        private val breakAt: Long
    ) : JobTransport {
        private var connected = true
        private var total = 0L
        private var last = 0
        private var breakPending = true
        private var detachEvents = 0L
        val events = mutableListOf<String>()

        override fun write(data: ByteArray, offset: Int, length: Int, cancelled: () -> Boolean): Int {
            last = 0
            if (!connected) return -2
            if (cancelled()) return -1
            if (offset == 0) {
                events += when {
                    data.contentEquals(begin) -> "BEGIN"
                    data.contentEquals(end) -> "END"
                    else -> "PAGE"
                }
            }
            val room = if (breakPending) {
                (breakAt - total).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            } else {
                Int.MAX_VALUE
            }
            if (room <= 0) {
                breakPending = false
                connected = false
                detachEvents++
                events += "DETACH"
                return -2
            }
            val n = minOf(4096, length, room)
            total += n
            last = n
            return n
        }

        override fun lastWritten(): Int = last
        override fun detachGeneration(): Long = detachEvents
        override fun reopen(): Boolean = connected
        override fun wasDetached(): Boolean = !connected

        override fun waitAndReopen(
            timeoutMs: Long, shouldStop: () -> Boolean, onTick: (Int) -> Unit
        ): Boolean {
            if (shouldStop()) return false
            connected = true
            events += "RECONNECT"
            return true
        }
    }

    /** Reconnection clears the live detach flag but must not erase the detach event itself. */
    private class ReconnectFlapTransport(
        private val begin: ByteArray,
        private val end: ByteArray,
        private val firstPage: ByteArray,
        private val interruptedPage: ByteArray
    ) : JobTransport {
        private var last = 0
        private var generation = 0L
        private var interruptOnce = true
        var beginWrites = 0
            private set
        var firstPageWrites = 0
            private set
        var interruptedPageWrites = 0
            private set
        var endWrites = 0
            private set

        override fun write(
            data: ByteArray, offset: Int, length: Int, cancelled: () -> Boolean
        ): Int {
            if (cancelled()) return -1
            last = 0
            if (data.contentEquals(begin)) beginWrites++
            if (data.contentEquals(firstPage)) firstPageWrites++
            if (data.contentEquals(interruptedPage)) {
                interruptedPageWrites++
                if (interruptOnce) {
                    interruptOnce = false
                    // 物理 DETACHED 一到就记录代数；快速重插后 wasDetached 可已恢复 false。
                    generation++
                    return -2
                }
            }
            if (data.contentEquals(end)) endWrites++
            last = length
            return length
        }

        override fun lastWritten(): Int = last
        override fun detachGeneration(): Long = generation
        override fun reopen(): Boolean = false
        override fun wasDetached(): Boolean = false

        override fun waitAndReopen(
            timeoutMs: Long, shouldStop: () -> Boolean, onTick: (Int) -> Unit
        ): Boolean {
            if (shouldStop()) return false
            generation++
            return true
        }
    }

    // ------------------------------------------------------------ 构造数据

    private fun chunk(type: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val size = 16 + payload.size
        return byteArrayOf(
            (size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte(),
            (type ushr 24).toByte(), (type ushr 16).toByte(), (type ushr 8).toByte(), type.toByte(),
            0, 0, 0, 0,          // items
            0, 0,                // reserved
            0x5A, 0x5A           // signature
        ) + payload
    }

    /** 作业头：UEL + PJL + "JZJZ" + START_DOC。 */
    private val beginJob = byteArrayOf(
        'J'.code.toByte(), 'Z'.code.toByte(), 'J'.code.toByte(), 'Z'.code.toByte()
    ) + chunk(0)

    /** 一页：START_PAGE(2) + 页数据 + END_JBIG(6) + END_PAGE(3)。 */
    private fun page(seed: Int, bodySize: Int = 9000): ByteArray {
        val body = ByteArray(bodySize) { ((it * 31 + seed) and 0xFF).toByte() }
        return chunk(2, body) + chunk(6) + chunk(3)
    }

    private val endJob = chunk(1)

    /** 与 PrintEngine 相同：一页 = 一个自包含的 PJL 作业。 */
    private fun unit(pageBytes: ByteArray): ByteArray = beginJob + pageBytes + endJob

    private fun counts(b: ByteArray): Map<Int, Int> {
        val out = HashMap<Int, Int>()
        var i = 0
        while (i < b.size) {
            // 作业头里 START_DOC 之前的 "JZJZ" 魔数不属于 chunk
            if (i + 4 <= b.size && b[i] == 'J'.code.toByte() && b[i + 1] == 'Z'.code.toByte() &&
                b[i + 2] == 'J'.code.toByte() && b[i + 3] == 'Z'.code.toByte()
            ) {
                i += 4
                continue
            }
            if (i + 16 > b.size) throw IllegalStateException("末尾残留 ${b.size - i} 字节")
            val size = be32(b, i)
            val type = be32(b, i + 4)
            if (size < 16 || i + size > b.size) {
                throw IllegalStateException("chunk 结构损坏 @$i size=$size type=$type 流长=${b.size}")
            }
            out[type] = (out[type] ?: 0) + 1
            i += size
        }
        return out
    }

    /** ByteArray 的 equals 是引用比较，这里按内容逐字节比对。 */
    private fun assertUnitsEquals(msg: String, expected: List<ByteArray>, actual: List<ByteArray>) {
        assertEquals("$msg（作业数）", expected.size, actual.size)
        expected.indices.forEach { i -> assertArrayEquals("$msg（第 ${i + 1} 个作业）", expected[i], actual[i]) }
    }

    // ------------------------------------------------------------ 用例

    @Test
    fun noDisconnect_eachPageIsOneCompleteJob() {
        val units = listOf(unit(page(1)), unit(page(2)), unit(page(3)))
        val printer = FakePrinter(units)
        val t = FakeTransport(printer)
        val sender = JobSender(t, 120_000L)

        units.forEachIndexed { i, u -> sender.sendUnit(u, "第${i + 1}页") { false } }

        assertUnitsEquals("三页都应各提交一次、顺序正确、内容一致", units, printer.committedUnits())
        assertEquals(0, t.reconnects)
        val c = counts(units[0])
        assertEquals("单页作业必须自带 START_DOC", 1, c[0])
        assertEquals("单页作业必须自带 END_DOC", 1, c[1])
        assertEquals(1, c[2])
        assertEquals(1, c[3])
    }

    @Test
    fun disconnectMidPage_resendsOnlyThatPage_andKeepsEarlierPages() {
        val p1 = unit(page(7))
        val p2 = unit(page(8))
        val p3 = unit(page(9))
        val units = listOf(p1, p2, p3)
        // 在第 2 页正文中间拔线（每页约 9 KB）
        val breakAt = (p1.size + p2.size / 2).toLong()

        val printer = FakePrinter(units)
        val t = FakeTransport(printer, listOf(breakAt))
        var restarts = 0
        val sender = JobSender(t, 120_000L, onRestarting = { restarts++ })

        sender.sendUnit(p1, "第1页") { false }
        sender.sendUnit(p2, "第2页") { false }
        sender.sendUnit(p3, "第3页") { false }

        assertUnitsEquals("第 2 页重发后，最终提交的作业列表必须与期望完全一致", units, printer.committedUnits())
        assertEquals("第 1 页不应被重打", p1.toList(), printer.committedUnits()[0].toList())
        assertEquals("断连丢弃的未完成作业应只有 1 个", 1, printer.discarded)
        assertEquals("重连后必须整页重发（而不是从半页续写）", 1, restarts)
        assertEquals(1, t.reconnects)
    }

    @Test
    fun disconnectAtPageBoundary_stillPrintsEveryPage() {
        val p1 = unit(page(3))
        val p2 = unit(page(4))
        val units = listOf(p1, p2)
        // 断点正好落在第 1 页作业结束后的第 1 个字节（第 2 页作业头里）
        val printer = FakePrinter(units)
        val t = FakeTransport(printer, listOf(p1.size + 1L))
        val sender = JobSender(t, 120_000L)

        sender.sendUnit(p1, "第1页") { false }
        sender.sendUnit(p2, "第2页") { false }

        assertUnitsEquals("断点落在作业边界时每页仍应完整", units, printer.committedUnits())
        assertEquals(1, printer.discarded)
    }

    @Test
    fun multipleDisconnects_acrossPages_noLostPage_noDuplicatePage() {
        val units = (1..4).map { unit(page(it)) }
        val ends = ArrayList<Long>()
        var acc = 0L
        units.forEach { acc += it.size; ends += acc }
        // 在第 2、3、4 页各断一次
        val breaks = listOf(
            ends[0] + units[1].size / 3,
            ends[1] + units[2].size / 2,
            ends[2] + units[3].size - 10
        )

        val printer = FakePrinter(units)
        val t = FakeTransport(printer, breaks)
        var restarts = 0
        val sender = JobSender(t, 120_000L, onRestarting = { restarts++ })

        units.forEachIndexed { i, u -> sender.sendUnit(u, "第${i + 1}页") { false } }

        assertUnitsEquals("连续 3 次断连后仍必须恰好 4 页、且逐字节一致", units, printer.committedUnits())
        assertEquals("每次断连都应丢弃 1 个未完成作业", 3, printer.discarded)
        assertEquals(3, restarts)
        assertEquals(3, t.reconnects)
    }

    @Test
    fun stallWithoutDetach_resumesInPlace_noPageRepeated() {
        val units = listOf(unit(page(11)), unit(page(12)))
        val breakless = units.map { it.size }
        // 停顿发生在第 1 页正文中间：链路没断，打印机解析器仍在等剩余字节
        val stallAt = breakless[0] / 2L

        val printer = FakePrinter(units)
        val t = FakeTransport(printer, stallPoints = listOf(stallAt))
        var restarts = 0
        val sender = JobSender(t, 120_000L, onRestarting = { restarts++ })

        units.forEachIndexed { i, u -> sender.sendUnit(u, "第${i + 1}页") { false } }

        assertUnitsEquals("只是停顿时应从断点续写，不能整页重打", units, printer.committedUnits())
        assertEquals("不应发生整页重发", 0, restarts)
        assertEquals("停顿不应丢弃任何数据", 0, printer.discarded)
        assertTrue("停顿后应尝试重连管道", t.reconnects >= 1)
    }

    @Test
    fun reconnectTimeout_throwsPrintException() {
        val units = listOf(unit(page(1)))
        val printer = FakePrinter(units)
        val t = FakeTransport(printer, listOf(100L), reconnectOk = false)
        val sender = JobSender(t, 100L)
        try {
            sender.sendUnit(units[0], "第1页") { false }
            fail("应抛 PrintException")
        } catch (e: PrintException) {
            assertTrue("超时提示应说明等待重连", e.message!!.contains("超时"))
        }
    }

    @Test
    fun repeatedDisconnects_keepRetryingUntilPageCompletes() {
        val units = listOf(unit(page(1)))
        val printer = FakePrinter(units)
        // 三次物理断连后恢复：新策略不限重发次数，应一直重试到这一页送达
        val t = FakeTransport(printer, breakPoints = listOf(100L, 300L, 600L))
        val sender = JobSender(t, 120_000L)
        sender.sendUnit(units[0], "第1页") { false }
        assertTrue("反复断连后仍应把这一页送达", printer.committedUnits().isNotEmpty())
        assertTrue("应发生多次重连", t.reconnects >= 3)
    }

    @Test
    fun capStaysOpenButWritesNothing_abortsInsteadOfLooping() {
        val units = listOf(unit(page(1)))
        val printer = FakePrinter(units)
        val t = FakeTransport(printer, failWithoutProgress = true)
        val sender = JobSender(t, 120_000L)
        try {
            sender.sendUnit(units[0], "第1页") { false }
            fail("应抛 PrintException")
        } catch (e: PrintException) {
            // 打印机在线但一个字节都不取，应快速失败并给出断电重启的处置方式，
            // 而不是按 90 秒×多次一直等（实测界面会长时间毫无变化）。
            assertTrue("应提示打印机没有接收数据", e.message!!.contains("没有接收任何数据"))
            assertTrue("应提示断电重启打印机", e.message!!.contains("断电重启"))
        }
    }

    @Test
    fun cancelBeforeSend_throwsInterruptedException() {
        val units = listOf(unit(page(1)))
        val printer = FakePrinter(units)
        val t = FakeTransport(printer)
        val sender = JobSender(t, 100L)
        try {
            sender.sendUnit(units[0], "第1页") { true }
            fail("应抛 InterruptedException")
        } catch (e: InterruptedException) {
            // 预期
        }
        assertEquals("取消后打印机不应收到任何完整作业", 0, printer.committedUnits().size)
    }

    /**
     * 多页必须共用一份作业封装。
     *
     * 每页单独带 UEL/START_DOC 时，打印机上一页还没处理完就会把排队作业丢掉
     * （1.0.30 实测 4 份只出 2 张）。这里断言整条流里 START_DOC 与 END_DOC
     * 各只出现一次，页内的 START_PAGE / END_PAGE 各出现 N 次。
     */
    @Test
    fun sendDocument_sharesOneJobEnvelopeAcrossPages() {
        val pages = (1..4).map { page(it) }
        val document = beginJob + pages.reduce { a, b -> a + b } + endJob

        val printer = FakePrinter(listOf(document))
        val t = FakeTransport(printer)
        val sender = JobSender(t, 120_000L)
        var done = 0

        sender.sendDocument(
            pageCount = pages.size,
            begin = { beginJob },
            end = { endJob },
            page = { i -> pages[i] },
            label = { i -> "第${i + 1}页" },
            cancelled = { false },
            onPageDone = { done++ }
        )

        assertEquals("4 页应一次提交、且逐字节一致", 1, printer.committedUnits().size)
        assertArrayEquals(document, printer.committedUnits()[0])
        assertEquals("页完成回调应触发 4 次", 4, done)
        val c = counts(document)
        assertEquals("整份作业只允许一个 START_DOC", 1, c[0])
        assertEquals("整份作业只允许一个 END_DOC", 1, c[1])
        assertEquals("4 页应有 4 个 START_PAGE", 4, c[2])
        assertEquals("4 页应有 4 个 END_PAGE", 4, c[3])
        assertEquals(0, t.reconnects)
    }

    @Test
    fun sendDocument_detectsDetachThatOccursDuringReconnectWait() {
        val pages = listOf(page(1), page(2))
        val transport = ReconnectFlapTransport(beginJob, endJob, pages[0], pages[1])
        val sender = JobSender(transport, 120_000L)
        val settledPages = mutableListOf<Int>()

        sender.sendDocument(
            pageCount = pages.size,
            begin = { beginJob },
            end = { endJob },
            page = { pages[it] },
            label = { "第${it + 1}页" },
            cancelled = { false },
            settleInterruptedJob = { interrupted ->
                settledPages += interrupted
                interrupted
            }
        )

        assertEquals("等待重连期间发生的断开必须触发旧作业收尾", listOf(1), settledPages)
        assertEquals("已完成页不能回退重发", 1, transport.firstPageWrites)
        assertEquals("断开页应重发一次", 2, transport.interruptedPageWrites)
        // 物理断开后固件丢了作业上下文，续页前必须重新发作业头（1.0.49 行为）。
        assertEquals("恢复前后各发送一次作业头", 2, transport.beginWrites)
        assertEquals("作业尾应正常发送", 1, transport.endWrites)
    }

    @Test
    fun sendDocument_disconnectMidDocument_settlesBeforeSecondJobHeader() {
        val pages = (1..3).map { page(it) }
        val t = RecoveryTransport(
            beginJob,
            endJob,
            breakAt = beginJob.size + pages[0].size + pages[1].size / 2L
        )
        val sender = JobSender(t, 120_000L)
        val expectedPages = mutableListOf<Int>()

        sender.sendDocument(
            pageCount = pages.size,
            begin = { beginJob },
            end = { endJob },
            page = { i -> pages[i] },
            label = { i -> "第${i + 1}页" },
            cancelled = { false },
            settleInterruptedJob = { expected ->
                expectedPages += expected
                t.events += "SETTLE_$expected"
                expected
            }
        )

        assertEquals("第2页中断时，旧作业只有第1页完整发送", listOf(1), expectedPages)
        val reconnect = t.events.indexOf("RECONNECT")
        val settle = t.events.indexOf("SETTLE_1")
        val secondBegin = t.events.indices.last { t.events[it] == "BEGIN" }
        assertTrue("必须先重连", reconnect >= 0)
        assertTrue("旧作业收尾必须晚于重连", settle > reconnect)
        assertTrue("第二个作业头必须晚于旧作业收尾", secondBegin > settle)
        assertEquals("只从断点页重开一次", 2, t.events.count { it == "BEGIN" })
    }

    @Test
    fun sendDocument_disconnectInJobTail_settlesAllPagesWithoutRestartingDocument() {
        val pages = (1..3).map { page(it) }
        val t = RecoveryTransport(
            beginJob,
            endJob,
            breakAt = beginJob.size + pages.sumOf { it.size } + endJob.size / 2L
        )
        val sender = JobSender(t, 120_000L)
        val expectedPages = mutableListOf<Int>()

        sender.sendDocument(
            pageCount = pages.size,
            begin = { beginJob },
            end = { endJob },
            page = { i -> pages[i] },
            label = { i -> "第${i + 1}页" },
            cancelled = { false },
            settleInterruptedJob = { expected ->
                expectedPages += expected
                t.events += "SETTLE_$expected"
                expected
            }
        )

        assertEquals("作业尾中断时应确认整份作业的3页", listOf(3), expectedPages)
        assertEquals("所有页已送完，不能重开整份文档", 1, t.events.count { it == "BEGIN" })
        assertEquals("全部确认后直接结束，不重复发空作业尾", 1, t.events.count { it == "END" })
        assertTrue(t.events.indexOf("SETTLE_3") > t.events.indexOf("RECONNECT"))
    }

    @Test
    fun sendDocument_disconnectInJobTail_reprintsOnlyUnconfirmedPages() {
        val pages = (1..3).map { page(it) }
        val t = RecoveryTransport(
            beginJob,
            endJob,
            breakAt = beginJob.size + pages.sumOf { it.size } + endJob.size / 2L
        )
        val sender = JobSender(t, 120_000L)
        val requested = mutableListOf<Int>()

        sender.sendDocument(
            pageCount = pages.size,
            begin = { beginJob },
            end = { endJob },
            page = { i -> requested += i; pages[i] },
            label = { i -> "第${i + 1}页" },
            cancelled = { false },
            settleInterruptedJob = { interrupted ->
                assertEquals("作业尾中断传入文档末尾索引", 3, interrupted)
                // PAGE 只确认到第2页，必须另起普通作业补第3页，不能只补END。
                2
            }
        )

        assertEquals("新作业只补第3页", listOf(0, 1, 2, 2), requested)
        assertEquals("恢复时应发送第二个普通作业头", 2, t.events.count { it == "BEGIN" })
        assertEquals("补页完成后必须发送新的作业尾", 2, t.events.count { it == "END" })
    }

    @Test
    fun sendDocument_settlementFailure_blocksSecondJobHeader() {
        val pages = (1..3).map { page(it) }
        val t = RecoveryTransport(
            beginJob,
            endJob,
            breakAt = beginJob.size + pages[0].size + pages[1].size / 2L
        )
        val sender = JobSender(t, 120_000L)

        try {
            sender.sendDocument(
                pageCount = pages.size,
                begin = { beginJob },
                end = { endJob },
                page = { i -> pages[i] },
                label = { i -> "第${i + 1}页" },
                cancelled = { false },
                settleInterruptedJob = { throw PrintException("旧作业未结束") }
            )
            fail("旧作业收尾失败必须中止")
        } catch (e: PrintException) {
            assertTrue(e.message!!.contains("旧作业未结束"))
        }
        assertEquals("失败后不得发送第二个作业头", 1, t.events.count { it == "BEGIN" })
        assertTrue("失败后不得发送新作业尾", !t.events.contains("END"))
    }

    @Test
    fun sendDocument_resumePassesInterruptedPageIndexToBegin() {
        val pages = (1..3).map { page(it) }
        val t = RecoveryTransport(
            beginJob,
            endJob,
            breakAt = beginJob.size + pages[0].size + pages[1].size / 2L
        )
        val sender = JobSender(t, 120_000L)
        val startPages = mutableListOf<Int>()

        sender.sendDocument(
            pageCount = pages.size,
            begin = { startPage -> startPages += startPage; beginJob },
            end = { endJob },
            page = { i -> pages[i] },
            label = { i -> "第${i + 1}页" },
            cancelled = { false }
        )

        // 物理断开后重开的是干净作业：两次都用普通作业头(0)，不使用 @PJL JOB START
        // ——实测 START 会被固件取消（USER_CANCELED PAGES=0）。
        assertEquals(listOf(0, 0), startPages)
    }

    @Test
    fun sendDocument_resumeHonoursConfirmedPageLowerBound() {
        val pages = (1..4).map { page(it) }
        val t = RecoveryTransport(
            beginJob,
            endJob,
            breakAt = beginJob.size + pages[0].size + pages[1].size + pages[2].size / 2L
        )
        val sender = JobSender(t, 120_000L)
        val requested = mutableListOf<Int>()
        val completed = mutableListOf<Int>()

        sender.sendDocument(
            pageCount = pages.size,
            begin = { beginJob },
            end = { endJob },
            page = { i -> requested += i; pages[i] },
            label = { i -> "第${i + 1}页" },
            cancelled = { false },
            onPageDone = { completed += it },
            settleInterruptedJob = { interrupted ->
                assertEquals("应在第3页中断", 2, interrupted)
                // 固件已确认到第3页：即使第3页写入时报告断连，也不能再重发它。
                3
            }
        )

        assertEquals("新作业应从第4页开始", listOf(0, 1, 2, 3), requested)
        assertEquals("已确认的第3页不得再次完成或出纸", listOf(0, 1, 3), completed)
        assertEquals("恢复只另起一次普通作业", 2, t.events.count { it == "BEGIN" })
    }
}
