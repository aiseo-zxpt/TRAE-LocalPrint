package com.localprint

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.localprint.core.UsbShared

/**
 * USB 插入广播的中转页，不显示任何界面。
 *
 * 系统在 USB 设备插入时会以新任务启动声明了 USB_DEVICE_ATTACHED 的 Activity。
 * 之前 MainActivity 自己声明这个过滤器，导致 App 已打开时又被压入一个新实例，
 * 看起来像“重新打开了一个 App”。
 *
 * 现在过滤器挂在这个透明中转页上：主界面还活着就立刻结束，什么也不做；
 * 只有 App 没打开时才真正拉起 MainActivity。这样既保留“插线自动打开”，
 * 又不会产生重复实例，也不会打断正在运行的诊断页。
 */
class UsbAttachActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!UsbShared.mainAlive) {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            )
        }
        finish()
    }
}
