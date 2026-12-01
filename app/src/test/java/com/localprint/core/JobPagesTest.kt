package com.localprint.core

import org.junit.Assert.assertEquals
import org.junit.Test

class JobPagesTest {
    @Test
    fun expandsItemsAndPagesInStableOrder() {
        val pages = JobPages.of(listOf("a", "b", "c")) { item ->
            when (item) {
                "a" -> listOf(0, 2)
                "b" -> emptyList()
                else -> listOf(1)
            }
        }
        assertEquals(
            listOf(
                JobPageRef("a", 0),
                JobPageRef("a", 2),
                JobPageRef("c", 1)
            ),
            pages
        )
    }

    @Test
    fun emptyJobStaysEmpty() {
        assertEquals(emptyList<JobPageRef<String>>(), JobPages.of(emptyList<String>()) { listOf(0) })
    }
}
