package com.localprint.sim

import kotlin.math.min

/**
 * 高保真虚拟打印机：解析真实的 PJL / ZjStream 字节流，建模有限的接收缓冲、
 * 慢速打印引擎，以及两种“固件嫌疑行为”。
 *
 * 与旧的 FakePrinter（只按字节数对齐）不同，这里真的逐字节解析：
 *   - PJL 文本行：UEL（\x1b%-12345X）、@PJL JOB / EOJ；
 *   - "JZJZ" 魔数之后进入 chunk 流：16 字节头 size/type/items/reserved/0x5A5A，
 *     chunk type 0=START_DOC 1=END_DOC 2=START_PAGE 3=END_PAGE 4=BIH 5=BID 6=END_JBIG。
 *
 * 缓冲模型：每一页有 enqueued（真正进入打印队列的字节）与 printed（引擎已消耗）。
 * 缓冲占用 = 页数据 + PJL / 作业控制字节 - 已打印字节。打印引擎按 [bytesPerMs]
 * 慢慢消耗队列，于是“发得比打得快”自然产生缓冲压力。
 *
 * 两种溢出行为（真机固件是哪种，正是我们要分辨的）：
 *   - [Overflow.BACKPRESSURE]：缓冲满就 NAK，USB 写阻塞，不丢数据（正常打印机）。
 *   - [Overflow.DROP]：照样 ACK，但放不下的字节静默丢弃 → 半页 / 整页丢失。
 *
 * DROP 模式仍会解析被丢弃的字节，以便给每一页留下 enqueued=0/半页 的观测记录；
 * 这只是测试探针，不表示真实固件还能理解那些没进入缓冲的字节。
 *
 * [uelClearsQueue] 模拟另一种嫌疑：每页开头的 UEL 复位命令把未打印的队列清掉。
 * [disconnectClearsQueue] 则分别模拟拔线后保留或清空已接收但尚未打印的数据。
 */
class VirtualPrinter(
    private val capacity: Int = 2_000_000,
    private val overflow: Overflow = Overflow.DROP,
    private val uelClearsQueue: Boolean = false,
    private val disconnectClearsQueue: Boolean = true,
    @Volatile
    var bytesPerMs: Int = 0
) {
    enum class Overflow { BACKPRESSURE, DROP }

    /** 一页的接收与打印记录。 */
    class PageRec {
        var enqueued = 0   // 真正进入打印队列的字节（溢出时被截断）
        var printed = 0    // 打印引擎已消耗的字节
        var cleared = 0L   // 被 UEL / 断连清掉的未打印字节
        var ended = false  // 收到 END_PAGE
    }

    private val lock = Object()
    private val pages = mutableListOf<PageRec>()
    private var current: PageRec? = null
    /** 不属于某一页的 PJL、START_DOC、END_DOC 等缓冲字节。 */
    private var otherBuffered = 0

    @Volatile
    var connected = true
        private set

    /** 被 UEL / 断连清掉的未打印字节总量（用于观察复位是否丢数据）。 */
    var clearedBytes = 0L
        private set

    // ---------------------------------------------------------------- ingest

    /**
     * 主机写入一段字节。返回固件“接受”的字节数（背压时可能为 0 表示 NAK）。
     * DROP 模式总是全部接受（返回 len），但放不下的部分不会进入打印队列。
     */
    fun ingest(data: ByteArray, off: Int, len: Int): Int = synchronized(lock) {
        if (!connected) return -2
        val space = (capacity - buffered()).coerceAtLeast(0)
        when (overflow) {
            Overflow.BACKPRESSURE -> {
                val n = min(len, space)
                if (n > 0) parse(data, off, n, n)
                n
            }
            Overflow.DROP -> {
                parse(data, off, len, space)
                len
            }
        }
    }

    private fun buffered(): Int = otherBuffered + pages.sumOf { it.enqueued - it.printed }

    /** 当前尚未被打印引擎消耗的缓冲字节数。 */
    fun bufferedBytes(): Int = synchronized(lock) { buffered() }

    /** 每页实际入队的字节数（与发送方该页字节数对比即可知是否完整）。 */
    fun pageEnqueued(): List<Int> = synchronized(lock) { pages.map { it.enqueued } }

    /** 每页已打印的字节数。 */
    fun pagePrinted(): List<Int> = synchronized(lock) { pages.map { it.printed } }

    /** 每页被复位清掉的字节数。 */
    fun pageCleared(): List<Long> = synchronized(lock) { pages.map { it.cleared } }

    /** 每页是否解析到了 END_PAGE。 */
    fun pageEnded(): List<Boolean> = synchronized(lock) { pages.map { it.ended } }

    /** 模拟拔线：按固件配置保留或清掉未打印字节，并重置 USB 解析器。 */
    fun disconnect() = synchronized(lock) {
        if (!connected) return
        connected = false
        if (disconnectClearsQueue) clearUnprinted()
        resetParser()
    }

    fun reconnect() = synchronized(lock) {
        connected = true
    }

    private fun clearUnprinted() {
        clearedBytes += otherBuffered
        otherBuffered = 0
        for (p in pages) {
            val lost = p.enqueued - p.printed
            clearedBytes += lost
            p.cleared += lost
            p.enqueued = p.printed
        }
        current = null
    }

    // ---------------------------------------------------------------- parser

    private var zjMode = false
    private val line = StringBuilder()
    private val header = ByteArray(16)
    private var headerPos = 0
    private var headerAccepted = 0
    private var chunkType = -1
    private var chunkRemaining = 0

    private fun resetParser() {
        zjMode = false
        line.setLength(0)
        headerPos = 0
        headerAccepted = 0
        chunkType = -1
        chunkRemaining = 0
    }

    /**
     * 解析 [len] 字节；其中前 [enqueueLimit] 字节允许入队，其余只作观测。
     * 状态机按字节推进，因此 chunk 头 / payload 可以跨任意 USB 写边界。
     */
    private fun parse(data: ByteArray, off: Int, len: Int, enqueueLimit: Int) {
        for (i in 0 until len) {
            val admitted = i < enqueueLimit
            val b = data[off + i]
            if (zjMode) consumeZjByte(b, admitted) else consumePjlByte(b, admitted)
        }
    }

    private fun consumePjlByte(b: Byte, admitted: Boolean) {
        if (admitted) otherBuffered++
        val value = b.toInt() and 0xFF
        line.append(value.toChar())
        if (line.endsWith("JZJZ")) {
            zjMode = true
            line.setLength(0)
            headerPos = 0
            headerAccepted = 0
            chunkRemaining = 0
        } else if (value == '\n'.code) {
            handlePjlLine(line.toString())
            line.setLength(0)
        }
    }

    private fun handlePjlLine(text: String) {
        // 只把“UEL + @PJL JOB”视为新作业复位；END_DOC 后的 UEL + EOJ 是正常收尾，
        // 若连它也清队列，任何单页作业都会在开始打印前被自己的作业尾删掉。
        if (uelClearsQueue && text.contains("%-12345X") && text.contains("@PJL JOB")) {
            clearUnprinted()
            resetParser()
        }
    }

    private fun consumeZjByte(b: Byte, admitted: Boolean) {
        // END_DOC 后的 ESC 开始 UEL / PJL EOJ，表示退出 ZjStream 语言。
        if (chunkRemaining == 0 && headerPos == 0 && b == 0x1B.toByte()) {
            zjMode = false
            line.setLength(0)
            consumePjlByte(b, admitted)
            return
        }
        if (chunkRemaining > 0) {
            accountChunkByte(admitted)
            chunkRemaining--
            if (chunkRemaining == 0) finishChunk()
            return
        }

        header[headerPos] = b
        headerPos++
        if (admitted) {
            headerAccepted++
            accountChunkByte(true)
        }
        if (headerPos < 16) return

        val size = be32(header, 0)
        chunkType = be32(header, 4)
        if (size < 16 || size > 64 * 1024 * 1024) {
            // 合法作业不会走到这里；失步时回到 PJL 文本模式等待下一个作业头。
            resetParser()
            return
        }

        if (chunkType == 2) { // START_PAGE：把这个 chunk 头从“其他”划归新页
            val p = PageRec()
            pages += p
            if (current == null) {
                otherBuffered = (otherBuffered - headerAccepted).coerceAtLeast(0)
                p.enqueued += headerAccepted
            }
            current = p
        }
        chunkRemaining = size - 16
        if (chunkRemaining == 0) finishChunk()
    }

    private fun accountChunkByte(admitted: Boolean) {
        if (!admitted) return
        val p = current
        if (p == null) otherBuffered++ else p.enqueued++
    }

    private fun finishChunk() {
        if (chunkType == 3) { // END_PAGE
            current?.ended = true
            current = null
        }
        headerPos = 0
        headerAccepted = 0
        chunkType = -1
        chunkRemaining = 0
    }

    private fun be32(src: ByteArray, at: Int): Int =
        ((src[at].toInt() and 0xFF) shl 24) or ((src[at + 1].toInt() and 0xFF) shl 16) or
            ((src[at + 2].toInt() and 0xFF) shl 8) or (src[at + 3].toInt() and 0xFF)

    // ---------------------------------------------------------------- engine

    /** 推进打印引擎 [ms] 毫秒（同步方式，测试无需真实等待）。 */
    fun advancePrint(ms: Int) = synchronized(lock) {
        var work = bytesPerMs.toLong() * ms
        if (work <= 0) return
        // 控制字节通常会被立即消费；先释放这部分，再按页顺序打印光栅。
        val other = min(work, otherBuffered.toLong()).toInt()
        otherBuffered -= other
        work -= other
        while (work > 0) {
            val p = pages.firstOrNull { it.printed < it.enqueued } ?: break
            val n = min(work, (p.enqueued - p.printed).toLong()).toInt()
            p.printed += n
            work -= n
        }
    }
}
