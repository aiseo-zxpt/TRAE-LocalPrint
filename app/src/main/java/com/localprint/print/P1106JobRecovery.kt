package com.localprint.print

/**
 * P1106 断连后的旧作业释放协调器。
 *
 * 真机已确认：USTATUS PAGE 会漏报，JOB END 也可能在断线期间丢失；因此 PAGE
 * 只用于确定已出纸页下限，绝不用于卡死判定。重连后先给旧作业 45 秒释放窗口，
 * 等到 JOB END 才直接另起普通新作业；等不到则由调用方提示再次拔插并等待重连。
 * 唯一的卡死判据仍是 readStatus 中的 USER_CANCELED。
 */
internal class P1106JobRecovery(
    private val readStatus: (Int) -> Unit,
    private val nowMs: () -> Long,
    private val onStage: (String) -> Unit = {},
    private val log: (String) -> Unit = {},
    private val releaseTimeoutMs: Long = 45_000L
) {
    /**
     * 等待旧作业的 JOB END。
     *
     * @return true 已等到旧 JOB END；false 已等满 45 秒，需要再次物理拔插。
     * @throws InterruptedException 用户取消。
     * @throws PrintException readStatus 读到 USER_CANCELED 时直接向上抛出。
     */
    fun waitOldJobReleased(
        jobEnds: () -> Int,
        cancelled: () -> Boolean
    ): Boolean {
        val baseline = jobEnds()
        onStage("等待打印机释放旧作业（最长 ${releaseTimeoutMs / 1000} 秒）…")
        log("断连恢复：开始等待旧 JOB END，基线=$baseline")
        val deadline = nowMs() + releaseTimeoutMs
        while (nowMs() < deadline) {
            if (cancelled()) throw InterruptedException()
            readStatus(500)
            if (jobEnds() > baseline) {
                log("断连恢复：旧 JOB END 已到达，可以发起全新普通作业")
                return true
            }
        }
        log("断连恢复：${releaseTimeoutMs / 1000} 秒内未收到旧 JOB END，等待再次拔插")
        onStage("旧作业尚未释放，请拔下 USB 线再重新插好")
        return false
    }
}
