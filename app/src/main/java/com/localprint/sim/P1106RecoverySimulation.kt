package com.localprint.sim

import com.localprint.print.P1106JobRecovery
import com.localprint.print.PjlStatus

/**
 * 按真机回执建立的 P1106 有状态恢复模型。
 *
 * 已确认的约束：PAGE 会漏报；旧作业挂着时普通新作业会被取消；START=n 续接
 * 也会取消或跳错页。因此正确顺序是：重连 → 等旧 JOB END（最多 45 秒）→
 * 普通 @PJL JOB → 只发剩余页。若等不到 END，再次物理拔插后走同一普通新作业。
 */
internal object P1106RecoverySimulation {

    private class FakeP1106(
        /** (延迟毫秒, 原作业页码, 是否回报一条 USTATUS PAGE)。 */
        private val reconnectEvents: List<Triple<Long, Int, Boolean>> = listOf(
            Triple(2_000L, 1, false),
            Triple(4_000L, 2, true)
        ),
        /** 第一次重连后旧 JOB END 的延迟；null 表示永远不回。 */
        private val oldJobEndDelayMs: Long? = 6_000L,
        /** 软件 EOJ 是否能得到旧 JOB END（真机不能）。 */
        private val answersOldEndJob: Boolean = false,
        /** 仅用于复现过早 START 续接被吞页的历史场景。 */
        private val newJobAcceptedFromMs: Long = 16_000L,
        /** 全新作业出纸后是否回 PAGE；false 用于验证无回执不判卡死。 */
        private val ackNewPages: Boolean = true
    ) {
        private data class Event(
            val atMs: Long,
            val text: String,
            val printedPage: Int = 0,
            val ackCount: Int = 0,
            val endsOldJob: Boolean = false
        )

        private val events = mutableListOf<Event>()
        private val pending = StringBuilder()
        private val fullySentOldPages = mutableListOf<Int>()
        private var newJobPageSeq = 0

        var nowMs = 0L
            private set
        var connected = true
            private set
        var oldJobOpen = true
            private set
        var pageAcks = 0
            private set
        var jobEnds = 0
            private set
        var endCommandReceived = false
            private set
        var newJobStarted = false
            private set
        var newJobAtMs = -1L
            private set
        var resumeStartPage = 0
            private set
        var newJobCancelled = false
            private set

        val printedPages = mutableListOf<Int>()
        val freshPageSeeds = mutableListOf<Int>()
        val actions = mutableListOf<String>()

        val oldJobCancelled: Boolean get() = !oldJobOpen

        fun beginOldJob(data: ByteArray) {
            check(data.contentEquals(SimFixtures.beginJob)) { "旧作业头字节不符" }
            actions += "OLD_BEGIN"
        }

        fun sendOldPage(seed: Int, data: ByteArray) {
            check(connected && oldJobOpen) { "旧作业当前不可写" }
            check(data.contentEquals(SimFixtures.page(seed, bodySize = 64))) { "旧页 $seed 字节不符" }
            fullySentOldPages += seed
        }

        fun detachDuringThirdPage() {
            check(fullySentOldPages == listOf(1, 2)) { "拔线前应完整发送前两页" }
            connected = false
            actions += "USB_DETACH"
        }

        fun reconnect() {
            connected = true
            actions += "USB_REOPEN"
            for ((delay, page, ack) in reconnectEvents) {
                events += Event(
                    nowMs + delay,
                    if (ack) "@PJL USTATUS PAGE $page\n" else "",
                    printedPage = page,
                    ackCount = if (ack) 1 else 0
                )
            }
            oldJobEndDelayMs?.let { delay ->
                events += Event(
                    nowMs + delay,
                    "@PJL USTATUS JOB\nEND RESULT=CANCELED PAGES=2\n",
                    endsOldJob = true
                )
            }
        }

        fun writeOldEndJob(data: ByteArray): Int {
            check(data.contentEquals(SimFixtures.endJob)) { "旧作业尾字节不符" }
            endCommandReceived = true
            actions += "OLD_EOJ"
            if (answersOldEndJob) {
                events += Event(
                    nowMs + 500,
                    "@PJL USTATUS JOB\nEND RESULT=CANCELED PAGES=2\n",
                    endsOldJob = true
                )
            }
            return data.size
        }

        /** 历史反例：使用 @PJL JOB START=n 续接。 */
        fun beginNewJob(data: ByteArray, startPage: Int) {
            check(data.contentEquals(SimFixtures.resumeBeginJob(startPage))) {
                "续接作业头必须是 @PJL JOB START=$startPage"
            }
            resumeStartPage = startPage
            newJobStarted = true
            newJobAtMs = nowMs
            newJobPageSeq = 0
            actions += if (nowMs < newJobAcceptedFromMs) "NEW_BEGIN_TOO_EARLY" else "NEW_BEGIN"
        }

        fun sendNewPage(seed: Int, data: ByteArray) {
            check(newJobStarted) { "尚未重开新作业" }
            check(data.contentEquals(SimFixtures.page(seed, bodySize = 64))) { "续打页 $seed 字节不符" }
            newJobPageSeq++
            if (newJobPageSeq < resumeStartPage) {
                actions += "START_SKIP_PAGE_$newJobPageSeq"
                return
            }
            if (nowMs < newJobAcceptedFromMs) {
                actions += "DROP_NEW_PAGE_$seed"
            } else {
                events += Event(nowMs + 1_000, "@PJL USTATUS PAGE $seed\n", printedPage = seed, ackCount = 1)
            }
        }

        /** 第二次物理拔插会清掉旧作业；JOB END 只是回执，也可能丢失。 */
        fun secondDetachAndReopen(jobEndLost: Boolean = false) {
            connected = false
            actions += "USB_DETACH_2"
            oldJobOpen = false
            connected = true
            actions += "USB_REOPEN_2"
            if (jobEndLost) {
                actions += "OLD_JOB_END_LOST"
            } else {
                events += Event(
                    nowMs + 300,
                    "@PJL USTATUS JOB END RESULT=CANCELED PAGES=2\n",
                    endsOldJob = true
                )
            }
        }

        /** 正确恢复路径：全新普通作业，绝不带 START。 */
        fun beginFreshJob(data: ByteArray) {
            check(data.contentEquals(SimFixtures.beginJob)) {
                "恢复必须使用普通 @PJL JOB，而不是 START"
            }
            newJobStarted = true
            newJobAtMs = nowMs
            newJobPageSeq = 0
            resumeStartPage = 0
            if (!oldJobCancelled) {
                newJobCancelled = true
                actions += "NEW_JOB_CANCELED"
            } else {
                actions += "NEW_BEGIN"
            }
        }

        fun sendFreshPage(seed: Int, data: ByteArray) {
            check(newJobStarted) { "尚未重开新作业" }
            check(data.contentEquals(SimFixtures.page(seed, bodySize = 64))) { "续打页 $seed 字节不符" }
            if (newJobCancelled) {
                actions += "DROP_NEW_PAGE_$seed"
                return
            }
            freshPageSeeds += seed
            events += Event(
                nowMs + 1_000,
                if (ackNewPages) "@PJL USTATUS PAGE $seed\n" else "",
                printedPage = seed,
                ackCount = if (ackNewPages) 1 else 0
            )
        }

        fun readStatus(maxMs: Int) {
            nowMs += maxMs
            val due = events.filter { it.atMs <= nowMs }.sortedBy { it.atMs }
            events.removeAll(due)
            for (event in due) {
                if (event.printedPage > 0) printedPages += event.printedPage
                if (event.endsOldJob) {
                    oldJobOpen = false
                    actions += "OLD_JOB_END"
                }
                pageAcks += event.ackCount
                pending.append(event.text)
                jobEnds += PjlStatus.consumeEnds(pending)
            }
        }
    }

    private fun detachedPrinter(
        reconnectEvents: List<Triple<Long, Int, Boolean>> = listOf(
            Triple(2_000L, 1, false),
            Triple(4_000L, 2, true)
        ),
        oldJobEndDelayMs: Long? = 6_000L,
        answersOldEndJob: Boolean = false,
        ackNewPages: Boolean = true
    ): FakeP1106 {
        val printer = FakeP1106(reconnectEvents, oldJobEndDelayMs, answersOldEndJob, ackNewPages = ackNewPages)
        printer.beginOldJob(SimFixtures.beginJob)
        printer.sendOldPage(1, SimFixtures.page(1, bodySize = 64))
        printer.sendOldPage(2, SimFixtures.page(2, bodySize = 64))
        printer.detachDuringThirdPage()
        printer.reconnect()
        return printer
    }

    private fun waitRelease(printer: FakeP1106, stages: MutableList<String> = mutableListOf()): Boolean =
        P1106JobRecovery(
            readStatus = printer::readStatus,
            nowMs = { printer.nowMs },
            onStage = { stages += it }
        ).waitOldJobReleased(jobEnds = { printer.jobEnds }, cancelled = { false })

    private fun sendFreshRemaining(printer: FakeP1106) {
        printer.beginFreshJob(SimFixtures.beginJob)
        printer.sendFreshPage(3, SimFixtures.page(3, bodySize = 64))
        printer.sendFreshPage(4, SimFixtures.page(4, bodySize = 64))
        printer.readStatus(3_000)
    }

    private fun resumeOnlyRemainingPages(printer: FakeP1106) {
        printer.beginNewJob(SimFixtures.resumeBeginJob(3), 3)
        printer.sendNewPage(3, SimFixtures.page(3, bodySize = 64))
        printer.sendNewPage(4, SimFixtures.page(4, bodySize = 64))
        printer.readStatus(3_000)
    }

    private fun resumeWholeJobWithStart(printer: FakeP1106) {
        printer.beginNewJob(SimFixtures.resumeBeginJob(3), 3)
        for (page in 1..4) printer.sendNewPage(page, SimFixtures.page(page, bodySize = 64))
        printer.readStatus(5_000)
    }

    fun firmwareIgnoresSoftwareEoj(): String {
        val printer = detachedPrinter(oldJobEndDelayMs = null)
        printer.writeOldEndJob(SimFixtures.endJob)
        printer.readStatus(30_000)
        check(printer.endCommandReceived) { "未发送旧作业结束命令" }
        check(printer.jobEnds == 0) { "模型不应回旧 JOB END" }
        check(printer.printedPages == listOf(1, 2)) { "实际出纸应为前两页" }
        return "复现：EOJ 已送达，30 秒内仍无旧 JOB END，软件收尾无效"
    }

    fun prematureRestartDropsNewPages(): String {
        val printer = detachedPrinter()
        resumeWholeJobWithStart(printer)
        printer.readStatus(10_000)
        check(printer.actions.contains("NEW_BEGIN_TOO_EARLY")) { "未复现过早重开" }
        check(printer.printedPages == listOf(1, 2)) { "过早重开应丢掉第3/4页" }
        check(printer.actions.contains("DROP_NEW_PAGE_3")) { "第3页未进入取消窗口模型" }
        return "复现风险：未等旧作业释放就重开，第3/4页不出纸"
    }

    /** 即使 PAGE 全漏报，旧 JOB END 仍能独立放行恢复。 */
    fun oldJobEndThenFreshJobPrintsRemaining(): String {
        val printer = detachedPrinter(
            reconnectEvents = listOf(Triple(2_000L, 1, false), Triple(4_000L, 2, false))
        )
        val stages = mutableListOf<String>()
        check(waitRelease(printer, stages)) { "旧 JOB END 到达后应放行" }
        check(printer.pageAcks == 0) { "本场景不应收到任何 PAGE" }
        check(printer.newJobAtMs < 0) { "等待阶段不应提前重开" }
        sendFreshRemaining(printer)
        check(printer.printedPages == listOf(1, 2, 3, 4)) { "恢复出纸不符：${printer.printedPages}" }
        check(stages.any { it.contains("等待打印机释放旧作业") }) { "缺少释放阶段提示" }
        return "PAGE 全漏报也能凭旧 JOB END 放行；普通新作业只发第3/4页"
    }

    /** AC-8 / AC-12：断连前已确认最大页号 2，新作业从第 3 页开始。 */
    fun freshRecoveryUsesPlainJobHeaderAndSkipsPrintedPages(): String {
        val printer = detachedPrinter()
        check(waitRelease(printer)) { "应等到旧 JOB END" }
        check(printer.pageAcks == 1 && printer.printedPages == listOf(1, 2)) {
            "PAGE 漏报模型应只回第2页一条，但实际已出第1/2页"
        }
        sendFreshRemaining(printer)
        val header = SimFixtures.beginJob.toString(Charsets.ISO_8859_1)
        check(header.contains("@PJL JOB\n")) { "缺少普通 @PJL JOB 作业头" }
        check(!header.contains("@PJL JOB START=")) { "恢复作业头不得包含 START" }
        check(printer.freshPageSeeds == listOf(3, 4)) { "新作业页序列应从3开始：${printer.freshPageSeeds}" }
        check(printer.printedPages == listOf(1, 2, 3, 4)) { "存在重复或丢页：${printer.printedPages}" }
        return "断连前已出第1/2页；旧 END 后普通新作业只发第3/4页，无 START、无重复"
    }

    /** PAGE 回执持续到达不等于旧作业已经释放。 */
    fun pageAcksDoNotReleaseOldJob(): String {
        val printer = detachedPrinter(
            reconnectEvents = listOf(Triple(3_000L, 1, true), Triple(8_000L, 2, true)),
            oldJobEndDelayMs = 20_000L
        )
        check(waitRelease(printer)) { "20 秒的旧 JOB END 应正常放行" }
        check(printer.nowMs == 20_000L) { "PAGE 不应提前放行，实际 ${printer.nowMs}ms" }
        check(printer.pageAcks == 2) { "两条 PAGE 都应被读到" }
        return "第3/8秒 PAGE 不提前放行；直到 ${printer.nowMs}ms 的旧 JOB END 才恢复"
    }

    /** AC-9 前半：45 秒无 JOB END，必须提示拔插而不是直接发新作业。 */
    fun missingOldJobEndTimesOutAt45Seconds(): String {
        val printer = detachedPrinter(oldJobEndDelayMs = null)
        val stages = mutableListOf<String>()
        check(!waitRelease(printer, stages)) { "无 JOB END 时应返回需要再次拔插" }
        check(printer.nowMs == 45_000L) { "释放窗口应为45秒，实际 ${printer.nowMs}ms" }
        check(!printer.newJobStarted) { "超时后不得直接重开新作业" }
        check(stages.any { it.contains("请拔下 USB 线再重新插好") }) { "缺少拔插提示" }
        return "45 秒无旧 JOB END：不贸然重开，提示拔下 USB 线再重新插好"
    }

    /** 历史反例：START=3 只发剩余两页，会被固件当成第1/2页跳过。 */
    fun resumeOnlyRemainingPagesYieldsZeroPages(): String {
        val printer = detachedPrinter()
        check(waitRelease(printer))
        resumeOnlyRemainingPages(printer)
        check(printer.resumeStartPage == 3)
        check(printer.printedPages == listOf(1, 2)) { "START 应把剩余页全部跳过" }
        check(printer.actions.contains("START_SKIP_PAGE_1"))
        check(printer.actions.contains("START_SKIP_PAGE_2"))
        return "反例仍成立：START=3 只发第3/4页，两份数据被跳过，不能用于恢复"
    }

    /** 历史反例：旧作业未释放时直接发普通新作业也会被取消。 */
    fun restartWithoutSecondUnplugIsCancelled(): String {
        val printer = detachedPrinter(oldJobEndDelayMs = null)
        sendFreshRemaining(printer)
        printer.readStatus(30_000)
        check(printer.newJobCancelled) { "旧作业未清除时，新作业应被取消" }
        check(printer.printedPages == listOf(1, 2)) { "应只出第1/2页" }
        return "反例仍成立：未等旧 JOB END 就发普通新作业，第3/4页被取消"
    }

    /** AC-9 完整路径：45 秒超时 → 再次拔插 → 普通新作业只打剩余页。 */
    fun secondUnplugThenResumePrintsRemaining(): String {
        val printer = detachedPrinter(oldJobEndDelayMs = null)
        val stages = mutableListOf<String>()
        check(!waitRelease(printer, stages))
        printer.secondDetachAndReopen()
        check(printer.oldJobCancelled) { "第二次拔插后旧作业应被清除" }
        sendFreshRemaining(printer)
        check(!printer.newJobCancelled) { "旧作业已清除，新作业不应被取消" }
        check(printer.printedPages == listOf(1, 2, 3, 4)) { "恢复出纸不符：${printer.printedPages}" }
        check(stages.any { it.contains("请拔下 USB 线再重新插好") }) { "未进入等待拔插阶段" }
        return "45 秒无 END → 提示并再次拔插 → 普通新作业续打第3/4页，每页一次"
    }

    /** 第二次拔插后即使 JOB END 丢失，也能按物理清作业事实恢复。 */
    fun secondUnplugJobEndLostStillResumes(): String {
        val printer = detachedPrinter(oldJobEndDelayMs = null)
        check(!waitRelease(printer))
        printer.secondDetachAndReopen(jobEndLost = true)
        sendFreshRemaining(printer)
        check(printer.jobEnds == 0) { "JOB END 丢失场景不应读到取消回执" }
        check(!printer.newJobCancelled) { "JOB END 丢失不应阻断第二次拔插后的恢复" }
        check(printer.printedPages == listOf(1, 2, 3, 4)) { "JOB END 丢失也应续打成功" }
        return "第二次拔插且 JOB END 丢失：仍用普通新作业打完第3/4页"
    }

    /** AC-10：续打后 30 秒没有任何新 PAGE/JOB END，也不能判卡死。 */
    fun resumedJobWithoutAcksIsNotDeclaredStuck(): String {
        val printer = detachedPrinter(ackNewPages = false)
        check(waitRelease(printer))
        val oldEnds = printer.jobEnds
        val oldAcks = printer.pageAcks
        printer.beginFreshJob(SimFixtures.beginJob)
        printer.sendFreshPage(3, SimFixtures.page(3, bodySize = 64))
        printer.sendFreshPage(4, SimFixtures.page(4, bodySize = 64))
        printer.readStatus(30_000)
        check(printer.pageAcks == oldAcks && printer.jobEnds == oldEnds) {
            "本场景续打后不应出现任何新回执"
        }
        check(printer.printedPages == listOf(1, 2, 3, 4)) {
            "无回执不代表卡死，数据仍应正常出纸"
        }
        return "续打后 30 秒无 PAGE/JOB END：不抛卡死异常，第3/4页仍正常出纸"
    }
}
