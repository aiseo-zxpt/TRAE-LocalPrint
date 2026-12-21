package com.localprint.core

/**
 * JNI bridge to the native ZjStream encoder (libzjs.so).
 *
 * The native code is a trimmed port of foo2zjs' MODEL_HP_PRO writer plus
 * JBIG-KIT, which is what every working Linux/CUPS queue for the
 * HP LaserJet Pro P1102/P1106/P1566/P1606dn uses.
 */
object Zjs {

    init {
        System.loadLibrary("zjs")
    }

    /**
     * PJL preamble + "JZJZ" + START_DOC。
     *
     * [startPage] 为 0 时是普通新作业（`@PJL JOB`）；大于 0 时按 HP PJL
     * Job Recovery 标准输出 `@PJL JOB START=n`，表示续接被打断的作业，
     * 从第 n 页开始。断连恢复只重发剩余页，已出纸的页不再重复。
     * [collate] 为 1 时在 START_DOC 里请求按套排序（仅多页多份时需要）；
     * 份数本身由每页的 DMCOPIES 交给打印机复份，App 不重传栅格。
     */
    @JvmStatic
    external fun nativeBeginJob(
        density: Int, econoMode: Int, startPage: Int, collate: Int
    ): ByteArray

    /** JBIG_BIH/BID + END_JBIG + END_PAGE for the accumulated raster. */
    @JvmStatic
    external fun nativePageEncode(
        handle: Long, bpp: Int, paper: Int, source: Int,
        media: Int, copies: Int, econoMode: Int
    ): ByteArray

    /** END_DOC + PJL EOJ. */
    @JvmStatic
    external fun nativeEndJob(): ByteArray

    /** Row pitch in bytes for a raster of [width] dots (padded to 128). */
    @JvmStatic
    external fun nativePageStride(width: Int): Int

    @JvmStatic
    external fun nativePageCreate(width: Int, height: Int): Long

    /**
     * Converts a band of ARGB pixels into 1-bit raster data.
     * [top] is the first row of the band inside the page.
     * mode 0 = Floyd-Steinberg, 1 = threshold.
     */
    @JvmStatic
    external fun nativePageBlit(
        handle: Long,
        argb: IntArray,
        top: Int,
        rows: Int,
        mode: Int,
        threshold: Int
    )

    @JvmStatic
    external fun nativePageFree(handle: Long)

    @JvmStatic
    external fun nativeSharpen(pixels: IntArray, width: Int, height: Int, amount: Int)

    @JvmStatic
    external fun nativeVersion(): String
}
