package com.diriktv.sidekick.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class FmtTest {
    @Test
    fun pluralFollowsTheNumberOnScreen() {
        assertEquals(listOf(0, 1, 999, 1_000, 1_000, 1_000_000, 1_000_000),
            listOf(0, 1, 999, 1_000, 12_345, 1_000_000, 1_234_567).map { Fmt.shown(it) })
    }

    @Test
    fun joinedPartsKeepTheirOrder() {
        assertEquals("ann • 1.2K views", Fmt.join(listOf("ann", "1.2K views"), " • ", rtl = false))
        assertEquals("\u200Fann\u200F • \u200Fمشاهدة", Fmt.join(listOf("ann", "مشاهدة"), " • ", rtl = true))
        assertEquals("ann", Fmt.join(listOf("ann"), " • ", rtl = true))
    }
}
