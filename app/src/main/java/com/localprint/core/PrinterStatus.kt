package com.localprint.core

/**
 * IEEE 1284 device status bits, as returned by the GET_PORT_STATUS control
 * transfer on this class of printer.
 *
 * bit3 = Not Error, bit4 = Selected, bit5 = Paper Empty. Decoding is kept
 * here (free of Android types) so it can be unit-tested on the JVM.
 */
object PrinterStatus {

    private const val BIT_NOT_ERROR = 0x08
    private const val BIT_SELECTED = 0x10
    private const val BIT_PAPER_EMPTY = 0x20

    fun describe(v: Int): String {
        val noError = v and BIT_NOT_ERROR != 0
        val selected = v and BIT_SELECTED != 0
        val paperEmpty = v and BIT_PAPER_EMPTY != 0
        return buildString {
            append(if (paperEmpty) "缺纸" else "有纸")
            append(" · ")
            append(if (selected) "联机" else "脱机")
            append(" · ")
            append(if (noError) "正常" else "故障")
        }
    }

    /**
     * 缺纸时没必要开始作业：打印机不会读取光栅，只会白等。
     * 只把“缺纸”当作硬条件，其余位（联机/故障）各机型取值不一致，只记录不拦截。
     */
    fun hasPaper(v: Int): Boolean = (v and BIT_PAPER_EMPTY) == 0
}
