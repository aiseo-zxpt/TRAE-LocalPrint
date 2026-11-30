package com.localprint.core

/**
 * 进程级共享的 USB 连接。
 *
 * 主界面与诊断页要复用同一条连接：两个 UsbPrinter 各自 open 同一台设备会
 * 互相抢接口（claimInterface 失败），所以只能共用一个实例。
 */
object UsbShared {
    @Volatile
    var printer: UsbPrinter? = null

    /**
     * 主界面实例是否还存在。
     *
     * 系统在 USB 插入时会以新任务启动声明了 USB_DEVICE_ATTACHED 的 Activity；
     * 由 [com.localprint.UsbAttachActivity] 读这个标志决定“静默结束”还是
     * “真正拉起 App”，避免已经打开时又压入第二个 MainActivity。
     */
    @Volatile
    var mainAlive: Boolean = false
}
