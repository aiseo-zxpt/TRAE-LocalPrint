package com.localprint.sim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 确保 APP 一键运行的同一套协议场景在 JVM 回归中也全部通过。 */
class SimulationCoreTest {

    @Test
    fun appProtocolSuite_allChecksPassAndKeepTheirMeaning() {
        val results = SimulationCore.run()

        assertEquals(20, results.size)
        assertEquals(7, results.count { it.group == SimGroup.CONTINUOUS })
        assertEquals(13, results.count { it.group == SimGroup.RECONNECT })
        assertTrue(
            results.filterNot { it.passed }.joinToString("\n") { "${it.name}: ${it.detail}" },
            results.all { it.passed }
        )

        val retained = results.single { it.name.contains("保留缓冲") }
        val cleared = results.single { it.name.contains("清缓冲") }
        assertTrue(retained.detail.contains("可离线慢慢打印"))
        assertTrue(cleared.detail.contains("发送完成 ≠ 可以安全拔线"))
    }
}
