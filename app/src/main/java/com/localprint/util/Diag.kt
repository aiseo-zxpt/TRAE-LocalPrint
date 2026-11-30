package com.localprint.util

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * App 内日志环形缓冲。
 *
 * 手机不总是连着 adb，所以打印诊断信息（数据量、编码/传输耗时、USB 停顿）
 * 除保存在内存外，还会追加写入 cacheDir/diag.log。
 *
 * 落盘的原因是“卡死类”问题往往要先退出重进或重启打印机才能复现/恢复，
 * 只在内存里保存会导致重启后证据全丢。启动时读回上一次运行的尾部日志，
 * 并插入分隔线，便于区分两次运行。
 */
object Diag {

    private const val MAX_LINES = 500
    private const val KEEP_LINES_ON_START = 200
    private const val MAX_FILE_BYTES = 512L * 1024

    private val buffer = ArrayDeque<String>()
    private val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile
    private var file: File? = null

    /** 必须在主界面启动时调用一次；重复调用无副作用。 */
    @Synchronized
    fun init(context: Context) {
        if (file != null) return
        val f = File(context.cacheDir, "diag.log")
        file = f
        runCatching {
            if (f.exists() && f.length() > 0) {
                f.readLines().takeLast(KEEP_LINES_ON_START).forEach { buffer.addLast(it) }
                buffer.addLast("—— App 重新启动 ——")
            }
            // 文件过大时先清空，避免长期累积
            if (f.length() > MAX_FILE_BYTES) f.writeText("")
        }
    }

    @Synchronized
    fun log(tag: String, message: String) {
        val line = "${time.format(Date())} [$tag] $message"
        buffer.addLast(line)
        while (buffer.size > MAX_LINES) buffer.removeFirst()
        val f = file ?: return
        runCatching {
            f.appendText(line + "\n")
            // 缓冲已截断，文件同步重写，保证两者都只有最近的 MAX_LINES 行
            if (buffer.size >= MAX_LINES && f.length() > MAX_FILE_BYTES / 2) {
                f.writeText(buffer.joinToString("\n", postfix = "\n"))
            }
        }
    }

    @Synchronized
    fun dump(): String = if (buffer.isEmpty()) "（暂无日志）" else buffer.joinToString("\n")

    @Synchronized
    fun clear() {
        buffer.clear()
        runCatching { file?.writeText("") }
    }
}
