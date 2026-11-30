package com.localprint.print

/**
 * PJL 作业状态回报（`@PJL USTATUS JOB`）的解析器。
 *
 * 打印机在作业开始与结束时各回一段状态：
 *
 * ```
 * @PJL USTATUS JOB
 * START
 * ...
 * @PJL USTATUS JOB
 * END
 * ```
 *
 * 只有 `END` 才代表这一页真正打完。字节流经 Bulk IN 分多次到达，可能把
 * `@PJL USTATUS JOB / END` 切在两次读取之间，所以用 [StringBuilder] 跨读取
 * 累积，解析后把已消费的前缀删掉。
 */
internal object PjlStatus {
    fun isUserCanceled(text: String): Boolean =
        text.contains("USER_CANCELED", ignoreCase = true)

    /** 状态块标记；其后紧跟 START 或 END。 */
    const val MARK = "@PJL USTATUS JOB"

    /** END 与标记之间的最大距离（换行、空格、NAME/STATUS 行都在这个范围内）。 */
    private const val WINDOW = 64

    /**
     * 解析 [pending] 中新增的“作业结束”事件数，并删除已消费的前缀。
     *
     * @return 本次新确认的作业结束个数（每个作业 = 一页）
     */
    fun consumeEnds(pending: StringBuilder): Int {
        var ends = 0
        var consumed = 0
        var i = pending.indexOf(MARK)
        while (i >= 0) {
            val from = i + MARK.length
            // 状态块的边界就是下一个标记：END 必须落在这个块的窗口内，
            // 否则会把下一个作业的 END 误算到当前块头上。
            val next = pending.indexOf(MARK, from)
            val limit = if (next < 0) pending.length else next
            val endIdx = pending.indexOf("END", from)
            if (endIdx in from until limit && endIdx - from <= WINDOW) {
                ends++
                consumed = endIdx + 3
            }
            i = next
        }
        if (consumed > 0) pending.delete(0, consumed)
        // 兜底：长期收不到 END 时不让缓冲无限增长，但保留尾部可能的半个状态块
        if (pending.length > 2048) pending.delete(0, pending.length - 256)
        return ends
    }
}
