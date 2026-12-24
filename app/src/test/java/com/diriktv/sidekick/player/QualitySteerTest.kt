package com.diriktv.sidekick.player

import org.junit.Assert.assertEquals
import org.junit.Test

class QualitySteerTest {
    private val heights = listOf(1080, 720, 480, 360, 160)

    /** The selection's rule: the first allowed from the top, or else the lowest. [auto]: the best the speed allows. */
    private fun pick(fixed: Int = 0, cap: Int = 0, hold: Int = 0, auto: Int = 1080): Int {
        val steer = QualitySteer().also { it.fixed = fixed; it.cap = cap; it.hold = hold }
        return heights.firstOrNull { steer.allows(it, autoAllows = it <= auto) } ?: heights.last()
    }

    @Test fun `Auto follows the measured speed, up to the cap`() {
        assertEquals(720, pick(auto = 720))
        assertEquals(480, pick(auto = 720, cap = 480))
        assertEquals(360, pick(auto = 360, cap = 480))
    }

    @Test fun `in low latency Auto keeps the quality it has, but can go up and is still capped`() {
        assertEquals(720, pick(hold = 720, auto = 160))
        assertEquals(1080, pick(hold = 720, auto = 1080))
        assertEquals(480, pick(hold = 720, cap = 480, auto = 160))
    }

    @Test fun `a preview that rebuffers goes one down, no further than the lowest`() {
        assertEquals(360, SteadyPreview.oneDown(480, heights))
        assertEquals(160, SteadyPreview.oneDown(160, heights))
        assertEquals(480, SteadyPreview.oneDown(480, emptyList()))
    }

    @Test fun `a segment that goes quiet while playlists come straight back is the streamer's doing`() {
        // Quiet since 10s in; playlists asked for every 2s.
        assertEquals(true, SegmentLoads.streamerIsLate(now = 12_500, silentSince = 10_000, playlistFineAt = 11_800))
        // The last good playlist was before it went quiet, or there was none: no telling, so the connection.
        assertEquals(false, SegmentLoads.streamerIsLate(now = 12_500, silentSince = 10_000, playlistFineAt = 9_800))
        assertEquals(false, SegmentLoads.streamerIsLate(now = 30_000, silentSince = 10_000, playlistFineAt = null))
        // Still trickling in, as on a slow connection.
        assertEquals(false, SegmentLoads.streamerIsLate(now = 12_500, silentSince = 12_100, playlistFineAt = 12_200))
    }

    @Test fun `a chosen quality ignores the measured speed but not the cap`() {
        assertEquals(1080, pick(fixed = 1080, auto = 160))
        assertEquals(480, pick(fixed = 1080, cap = 480, auto = 160))
        assertEquals(480, pick(fixed = 480, cap = 720))
    }

    @Test fun `a choice the stream doesn't have plays the next one down, or the lowest`() {
        assertEquals(720, pick(fixed = 900))
        assertEquals(160, pick(fixed = 100))
    }

    @Test fun `sound without a picture is left to Auto`() {
        val steer = QualitySteer().also { it.fixed = 480; it.cap = 360 }
        assertEquals(true, steer.allows(-1, autoAllows = true))
        assertEquals(false, steer.allows(-1, autoAllows = false))
    }
}
