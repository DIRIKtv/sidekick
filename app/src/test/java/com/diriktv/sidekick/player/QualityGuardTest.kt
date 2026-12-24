package com.diriktv.sidekick.player

import com.diriktv.sidekick.player.QualityGuard.Options
import com.diriktv.sidekick.player.QualityGuard.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QualityGuardTest {
    /** Plays samples into a guard twice a second, as the player does, and notes each step it takes. */
    private class Run(var options: Options = Options(canLower = true)) {
        val guard = QualityGuard()
        val steps = ArrayList<Pair<Step, Long>>()
        var now = 100_000L

        fun feed(seconds: Double, buffering: Boolean = false, loading: Boolean = false, behindMs: Long? = null, buffer: (Double) -> Double): Run {
            val start = now
            while (now - start < seconds * 1000) {
                val ms = (buffer((now - start) / 1000.0) * 1000).toLong()
                val step = guard.onSample(QualityGuard.Sample(now, buffering, ms, behindMs, loading), options)
                if (step != Step.NONE) steps += step to now
                now += 500
            }
            return this
        }

        fun healthy(seconds: Double) = feed(seconds) { 8.0 }
        fun stall(seconds: Double, loading: Boolean = true) = feed(seconds, buffering = true, loading = loading) { 0.2 }
        val taken get() = steps.map { it.first }
    }

    // region leaving a healthy stream alone

    @Test fun `start-up and seek buffering is not a stall`() {
        val r = Run().stall(6.0).healthy(20.0)
        repeat(4) {
            r.guard.interrupt()
            r.stall(3.0).healthy(5.0)
        }
        assertTrue(r.taken.isEmpty())
    }

    @Test fun `the rise and fall of the playlist refresh is not a drain`() {
        // Normal live: up to three segments arrive at once every 6s, then the buffer plays down.
        val r = Run().feed(300.0, loading = false) { 9.0 - it % 6 }
        // The same with downloads taking most of each cycle: tight, but keeping up.
        r.feed(300.0, loading = true) { 6.0 + Math.sin(it) }
        assertTrue(r.taken.isEmpty())
    }

    @Test fun `low latency jitter is not a drain`() {
        val r = Run(Options(canLower = true, canUseNormalBuffer = true)).feed(300.0, loading = true) { 1.8 + 0.8 * Math.sin(it * 3) }
        assertTrue(r.taken.isEmpty())
    }

    @Test fun `speeding up to catch up with live shrinks the buffer on purpose`() {
        val r = Run(Options(canLower = true, canUseNormalBuffer = true))
            .feed(30.0, loading = true, behindMs = 1_200) { (5.0 - it * 0.3).coerceAtLeast(0.8) }
        assertTrue(r.taken.isEmpty())
        assertTrue(Run().feed(30.0, loading = true, behindMs = 1_200) { (5.0 - it * 0.3).coerceAtLeast(0.8) }.taken.isEmpty())
    }

    @Test fun `one short stall is forgiven`() {
        assertTrue(Run().healthy(30.0).stall(2.0).healthy(70.0).stall(2.0).healthy(70.0).taken.isEmpty())
    }

    @Test fun `waiting for a streamer who stopped sending is not the connection's fault`() {
        val r = Run().healthy(30.0)
        repeat(4) { r.stall(8.0, loading = false).healthy(5.0) }
        assertTrue(r.taken.isEmpty())
    }

    // endregion

    // region lowering

    @Test fun `a draining buffer lowers the quality before it runs out`() {
        val r = Run().healthy(20.0)
        val drainingFrom = r.now
        r.feed(15.0, loading = true) { 8.0 - it * 0.5 }
        assertEquals(Step.LOWER, r.taken.single())
        // The buffer would have been empty 16s in.
        assertTrue((r.steps.single().second - drainingFrom) in 4_000..12_000)
    }

    @Test fun `a deep buffer that drains slowly can wait`() {
        assertTrue(Run().healthy(5.0).feed(20.0, loading = true) { 40.0 - it * 0.4 }.taken.isEmpty())
    }

    @Test fun `Auto deals with a draining buffer itself, but not with repeated stalls`() {
        val r = Run(Options(canLower = true, auto = true)).healthy(20.0).feed(15.0, loading = true) { 8.0 - it * 0.5 }
        assertTrue(r.taken.isEmpty())
        r.healthy(10.0).stall(2.0).healthy(10.0).stall(2.0)
        assertEquals(listOf(Step.LOWER), r.taken)
    }

    @Test fun `two stalls within a minute lower the quality`() {
        assertEquals(listOf(Step.LOWER), Run().healthy(20.0).stall(2.0).healthy(30.0).stall(2.0).taken)
    }

    @Test fun `stalls are remembered across a reload`() {
        val r = Run().healthy(20.0).stall(2.0)
        r.guard.interrupt()
        r.stall(2.0).healthy(8.0).stall(1.0)
        assertEquals(listOf(Step.LOWER), r.taken)
    }

    @Test fun `one long stall is enough, before the player reloads the stream`() {
        val r = Run().healthy(20.0)
        val from = r.now
        r.stall(14.5)
        assertEquals(listOf(Step.LOWER), r.taken)
        assertEquals(QualityGuard.LONG_STALL_MS, r.steps.single().second - from)
    }

    @Test fun `a stream that can't even start goes down before the reload at 15 seconds`() {
        assertEquals(listOf(Step.LOWER), Run().stall(14.5).taken)
    }

    @Test fun `once weak, one more stall takes the next step, but not straight away`() {
        val r = Run().healthy(20.0).stall(2.0).healthy(5.0).stall(1.0)
        assertEquals(1, r.steps.size)
        // The old quality's last segment is still finishing.
        r.healthy(2.0).stall(2.0)
        assertEquals(1, r.steps.size)
        r.healthy(10.0).stall(1.0)
        assertEquals(listOf(Step.LOWER, Step.LOWER), r.taken)
        assertTrue(r.steps[1].second - r.steps[0].second >= QualityGuard.STEP_GAP_MS)
    }

    @Test fun `at the lowest quality, low latency gives way to the normal buffer, then nothing is left`() {
        val r = Run(Options(canLower = false, canUseNormalBuffer = true)).healthy(20.0).stall(2.0).healthy(5.0).stall(1.0)
        assertEquals(listOf(Step.NORMAL_BUFFER), r.taken)
        r.options = Options(canLower = false)
        repeat(5) { r.healthy(12.0).stall(3.0) }
        assertEquals(1, r.steps.size)
    }

    @Test fun `video arriving too slowly lowers the quality while there's still something to play`() {
        // Kick's normal live at 70% of the speed it needs: the playlist refresh comes with 4s left,
        // and what it lists takes longer to arrive than to play.
        val r = Run().healthy(20.0).feed(2.0, loading = true) { 4.0 - it * 0.3 }
        assertTrue(r.taken.isEmpty())
        r.feed(2.0, loading = true) { 3.4 - it * 0.3 }
        assertEquals(listOf(Step.LOWER), r.taken)
    }

    @Test fun `arriving slowly doesn't matter with plenty left, and Auto sees to it itself`() {
        assertTrue(Run().healthy(20.0).feed(5.0, loading = true) { 20.0 - it * 0.3 }.taken.isEmpty())
        assertTrue(Run(Options(canLower = true, auto = true)).healthy(20.0).feed(5.0, loading = true) { 4.0 - it * 0.3 }.taken.isEmpty())
    }

    @Test fun `low latency downloads all the time, at the speed the stream is made`() {
        // On a perfect connection: segments always on their way, the buffer wobbling as they come in.
        val r = Run(Options(canLower = true, canUseNormalBuffer = true))
        r.feed(600.0, loading = true) { 2.5 + 0.6 * Math.sin(it * 1.7) + 0.3 * Math.sin(it * 5) }
        // And while playback speeds up a little to get closer to live.
        r.feed(40.0, loading = true) { 4.5 - it * 0.05 }
        assertTrue(r.taken.isEmpty())
    }

    @Test fun `a stall while video is known to arrive too slowly is no hiccup`() {
        val r = Run(Options(canLower = true, auto = true)).healthy(20.0).feed(3.0, loading = true) { 1.5 - it * 0.5 }
        assertTrue(r.taken.isEmpty())
        r.feed(0.5, buffering = true, loading = true) { 0.0 }
        assertEquals(listOf(Step.LOWER), r.taken)
    }

    @Test fun `a slow start is cut short once video is seen arriving too slowly`() {
        val r = Run()
        // Connecting and playlists take a while, and say nothing about the quality.
        r.feed(6.0, buffering = true, loading = false) { 0.0 }
        assertTrue(r.taken.isEmpty())
        val from = r.now
        r.feed(7.0, buffering = true, loading = true) { it * 0.3 }
        assertEquals(listOf(Step.LOWER), r.taken)
        assertEquals(QualityGuard.SLOW_START_LOADING_MS, r.steps.single().second - from)
    }

    /**
     * The first run on a TV: the playlist request hung, so no segment was downloading, and the
     * guard took it for a streamer who had stopped. An overdue playlist now counts as loading.
     */
    @Test fun `a hanging playlist is the connection's fault, and still is after the reload`() {
        val r = Run().healthy(9.5)
        // The request goes out with 5s left; it only counts once it's overdue.
        r.feed(2.0, loading = false) { 5.0 - it }.feed(3.0, loading = true) { 3.0 - it }
        assertEquals(listOf(Step.LOWER), r.taken)
        r.stall(7.0)
        // The player loads the stream again, and that hangs as well.
        r.guard.interrupt()
        r.stall(14.5)
        assertEquals(listOf(Step.LOWER, Step.LOWER), r.taken)
    }

    @Test fun `goes straight to the best quality the speed carries`() {
        val ladder = listOf(160 to 230_000L, 360 to 630_000L, 480 to 1_428_000L, 720 to 3_423_000L, 1080 to 6_900_000L).map { QualityGuard.Rung(it.first, it.second) }
        assertEquals(720, QualityGuard.lowerFrom(1080, ladder, 5_000_000))
        assertEquals(480, QualityGuard.lowerFrom(1080, ladder, 2_300_000))
        assertEquals(160, QualityGuard.lowerFrom(1080, ladder, 300_000))
        // Too slow for any: the lowest. Not measured, or stuck altogether: no telling, so one down.
        assertEquals(160, QualityGuard.lowerFrom(720, ladder, 150_000))
        assertEquals(720, QualityGuard.lowerFrom(1080, ladder, null))
        assertEquals(720, QualityGuard.lowerFrom(1080, ladder, 5_000))
        assertEquals(null, QualityGuard.lowerFrom(160, ladder, 5_000))
        assertEquals(null, QualityGuard.lowerFrom(720, emptyList(), null))
    }

    // endregion

    // region recovering

    private fun lowered(): Run = Run().healthy(20.0).stall(2.0).healthy(5.0).stall(1.0).also {
        assertEquals(listOf(Step.LOWER), it.taken)
        it.steps.clear()
        it.options = Options(canLower = true, lowered = true)
    }

    @Test fun `goes back up after a good while, one step at a time`() {
        val r = lowered()
        val from = r.now
        r.healthy(119.0)
        assertTrue(r.taken.isEmpty())
        r.healthy(130.0)
        assertEquals(listOf(Step.RAISE, Step.RAISE), r.taken)
        assertTrue(r.steps[1].second - from >= 2 * QualityGuard.RAISE_MS)
    }

    @Test fun `nothing to go back up to when nothing was lowered`() {
        assertTrue(Run().healthy(3_000.0).taken.isEmpty())
    }

    @Test fun `waits longer each time going up turns out too soon`() {
        val r = lowered()
        val waits = ArrayList<Long>()
        repeat(6) {
            val from = r.now
            while (r.steps.isEmpty()) r.healthy(1.0)
            waits += r.steps.single().second - from
            r.steps.clear()
            r.healthy(12.0).stall(1.0)
            assertEquals(listOf(Step.LOWER), r.taken)
            r.steps.clear()
        }
        val minutes = waits.map { Math.round(it / 60_000.0) }
        assertEquals(listOf(2L, 4L, 8L, 16L, 16L, 16L), minutes)
    }

    @Test fun `a quality that held for a while starts the waiting over`() {
        val r = lowered()
        r.healthy(125.0).healthy(12.0).stall(1.0)
        assertEquals(listOf(Step.RAISE, Step.LOWER), r.taken)
        r.steps.clear()
        r.healthy(245.0)
        assertEquals(listOf(Step.RAISE), r.taken)
        r.options = Options(canLower = true)
        r.healthy(QualityGuard.PROVEN_MS / 1000.0)
        r.stall(1.0).healthy(12.0).stall(1.0)
        r.options = Options(canLower = true, lowered = true)
        r.steps.clear()
        r.healthy(125.0)
        assertEquals(listOf(Step.RAISE), r.taken)
    }

    @Test fun `without measured room it waits much longer, but not forever`() {
        val r = lowered()
        r.options = Options(canLower = true, lowered = true, roomToRaise = false)
        r.healthy(350.0)
        assertTrue(r.taken.isEmpty())
        r.healthy(15.0)
        assertEquals(listOf(Step.RAISE), r.taken)
    }

    @Test fun `paused time doesn't count as steady`() {
        val r = lowered().healthy(100.0)
        r.guard.interrupt()
        r.now += 600_000
        r.healthy(10.0)
        assertTrue(r.taken.isEmpty())
        r.healthy(20.0)
        assertEquals(listOf(Step.RAISE), r.taken)
    }

    @Test fun `picking a quality by hand forgets the stalls`() {
        val r = Run().healthy(20.0).stall(2.0)
        r.guard.reset()
        assertTrue(r.healthy(20.0).stall(2.0).taken.isEmpty())
    }

    @Test fun `without a sign of a weak connection a low start climbs quickly, and once lowered it doesn't`() {
        val r = Run(Options(canLower = true, canUseNormalBuffer = true, lowered = true, quickRaise = true))
        val from = r.now
        r.feed(40.0, loading = true) { 2.5 }
        assertTrue(r.taken.size >= 3 && r.taken.all { it == Step.RAISE })
        assertTrue(r.steps.first().second - from <= QualityGuard.QUICK_RAISE_MS + 500)
        // One step up too many: no further up while it isn't keeping up, but down again.
        val sofar = r.taken.count { it == Step.RAISE }
        r.feed(12.0, loading = true) { 2.5 - it * 0.2 }
        assertTrue(r.taken.count { it == Step.RAISE } <= sofar + 1)
        assertEquals(Step.LOWER, r.taken.last())
        r.options = Options(canLower = true, canUseNormalBuffer = true, lowered = true)
        r.feed(100.0, loading = true) { 2.5 }
        assertEquals(Step.LOWER, r.taken.last())
    }

    @Test fun `the streamer's hiccup in low latency lowers nothing`() {
        val r = Run(Options(canLower = true, canUseNormalBuffer = true))
        r.feed(30.0, loading = true) { 2.5 }
        // Counted against the connection until a playlist has shown otherwise, then not.
        r.feed(2.0, loading = true) { 2.5 - it }.feed(0.5, loading = false) { 0.5 }.feed(8.0, buffering = true, loading = false) { 0.0 }
        r.feed(30.0, loading = true) { 2.5 }
        assertTrue(r.taken.isEmpty())
    }

    // endregion
}
