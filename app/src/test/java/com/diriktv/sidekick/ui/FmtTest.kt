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

    @Test
    fun emojiTheTvCannotDrawLeaveNoBoxes() {
        val old = { cp: Int -> cp != 0x1F9BE && cp != 0x1F977 }
        assertEquals(" LIVE CLICK ", Fmt.withoutBoxes("\uD83E\uDDBELIVE\uD83E\uDDBECLICK\uD83E\uDDBE", old))
        // Its skin tone goes with it, a drawable one keeps its own.
        assertEquals(" x \uD83D\uDC4B\uD83C\uDFFD", Fmt.withoutBoxes("\uD83E\uDD77\uD83C\uDFFDx \uD83D\uDC4B\uD83C\uDFFD", old))
        assertEquals("plain", Fmt.withoutBoxes("plain", old))
    }
}
