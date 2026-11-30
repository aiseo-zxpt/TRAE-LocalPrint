package com.localprint.print

import com.localprint.core.UsbPrinter

/** 把 [UsbPrinter] 适配成可测试的 [JobTransport]（生产实现）。 */
class UsbTransport(private val usb: UsbPrinter) : JobTransport {

    override fun write(
        data: ByteArray, offset: Int, length: Int, cancelled: () -> Boolean
    ): Int = usb.write(data, offset, length, cancelled = cancelled)

    override fun lastWritten(): Int = usb.lastWritten

    override fun reopen(): Boolean = usb.reopen()

    override fun isTransientDisconnect(): Boolean = usb.isTransientDisconnect()

    override fun reacquireConnection(timeoutMs: Long): Boolean =
        usb.reacquireConnection(timeoutMs)

    override fun detachGeneration(): Long = usb.detachGeneration()

    /**
     * 设备被拔掉（DETACHED 广播），或连接已被关闭 → 视为固件解析状态已丢失。
     * 只有“连接还在、只是暂时写不进去”的停顿才允许从断点续写。
     */
    override fun wasDetached(): Boolean = usb.isDetached || !usb.isOpen

    override fun waitAndReopen(
        timeoutMs: Long, shouldStop: () -> Boolean, onTick: (Int) -> Unit
    ): Boolean = usb.waitAndReopen(timeoutMs, shouldStop, onTick)
}
