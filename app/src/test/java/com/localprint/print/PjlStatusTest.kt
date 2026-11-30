package com.localprint.print

import org.junit.Assert.assertEquals
import org.junit.Test

class PjlStatusTest {

    private fun ends(vararg chunks: String): Int {
        val sb = StringBuilder()
        var n = 0
        for (c in chunks) {
            sb.append(c)
            n += PjlStatus.consumeEnds(sb)
        }
        return n
    }

    @Test
    fun startOnlyIsNotAnEnd() {
        val text = "@PJL USTATUS JOB\nSTART\n"
        assertEquals(0, ends(text))
    }

    @Test
    fun infoStatusAndDeviceStatusAreIgnored() {
        val text = "@PJL INFO STATUS\nCODE=10001\nDISPLAY=\"\"\nONLINE=TRUE\n\n" +
            "@PJL USTATUS DEVICE\nCODE=10023\nDISPLAY=\"\"\nONLINE=TRUE\n"
        assertEquals(0, ends(text))
    }

    @Test
    fun startThenEndCountsOnePage() {
        val text = "@PJL USTATUS JOB\nSTART\n" + filler(200) + "@PJL USTATUS JOB\nEND\n"
        assertEquals(1, ends(text))
    }

    @Test
    fun endSplitAcrossReadsIsStillCountedOnce() {
        assertEquals(1, ends("@PJL USTATUS JOB\nEN", "D\n"))
    }

    @Test
    fun markerSplitAcrossReadsIsStillCountedOnce() {
        assertEquals(1, ends("@PJL USTATUS JO", "B\nEND\n"))
    }

    @Test
    fun twoJobsGiveTwoEnds() {
        val text = "@PJL USTATUS JOB\nSTART\n@PJL USTATUS JOB\nEND\n" +
            "@PJL USTATUS JOB\nSTART\n@PJL USTATUS JOB\nEND\n"
        assertEquals(2, ends(text))
    }

    @Test
    fun consumedEndIsNotCountedTwice() {
        val sb = StringBuilder()
        sb.append("@PJL USTATUS JOB\nEND\n")
        assertEquals(1, PjlStatus.consumeEnds(sb))
        assertEquals(0, PjlStatus.consumeEnds(sb))
    }

    @Test
    fun nextJobsStartSurvivesAfterPreviousEnd() {
        // 一次读取里同时出现“上一页 END”和“下一页 START”
        assertEquals(1, ends("@PJL USTATUS JOB\nEND\n@PJL USTATUS JOB\nSTART\n"))
    }

    @Test
    fun userCanceledIsTheOnlyFatalStatus() {
        assertEquals(true, PjlStatus.isUserCanceled("@PJL USTATUS JOB\nEND USER_CANCELED PAGES=0\n"))
        assertEquals(false, PjlStatus.isUserCanceled("@PJL USTATUS JOB\nEND RESULT=CANCELED PAGES=2\n"))
        assertEquals(false, PjlStatus.isUserCanceled(""))
    }

    private fun filler(n: Int): String = "X".repeat(n)
}
