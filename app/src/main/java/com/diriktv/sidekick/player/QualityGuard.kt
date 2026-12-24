package com.diriktv.sidekick.player

/**
 * Decides when a live stream should drop to a lower quality to keep playing, and when it may go
 * back up. It only watches samples of the buffer and answers with a [Step]; [SteadyQuality] feeds
 * it and carries the steps out. Nothing here touches the player, so it can be tested with a list
 * of samples.
 *
 * Two things lower the quality: video arriving slower than it plays with little left to play
 * (caught before it runs out), and rebuffering again and again (when it wasn't). Waiting for the
 * streamer or for Kick to have something new to send isn't the connection's fault, so it only
 * counts while a download is actually held up.
 */
internal class QualityGuard {
    /**
     * One look at the player. [behindMs] is how far the loaded video is from live: it grows when
     * segments take longer to arrive than to play, but not when playback speeds up on purpose to
     * catch up. Null when the player doesn't know. [loading]: a video segment is downloading, or a
     * playlist is overdue.
     */
    class Sample(val atMs: Long, val buffering: Boolean, val bufferMs: Long, val behindMs: Long?, val loading: Boolean)

    /** A quality the stream has. */
    class Rung(val height: Int, val bitsPerSecond: Long)

    /** What could be done about it right now. */
    class Options(
        /** There's a quality below the one playing. */
        val canLower: Boolean,
        /** It's playing in low latency, and could move to the normal buffer instead. */
        val canUseNormalBuffer: Boolean = false,
        /** There's a better quality to go up to, and the player won't by itself. */
        val lowered: Boolean = false,
        /** It's only low because it started there; nothing says the connection is weak. */
        val quickRaise: Boolean = false,
        /** The measured speed has room for the next quality up. */
        val roomToRaise: Boolean = true,
        /**
         * "Auto" picks each segment's quality from the measured speed, so a draining buffer is
         * already being dealt with; what it lacks is a memory of having rebuffered.
         */
        val auto: Boolean = false,
    )

    enum class Step { NONE, LOWER, NORMAL_BUFFER, RAISE }

    companion object {
        /** Playback this long after a start or seek before a pause to buffer counts as a stall. */
        const val SETTLE_MS = 3_000L
        /** This many stalls within [STALL_WINDOW_MS] are too many. */
        const val STALLS = 2
        const val STALL_WINDOW_MS = 60_000L
        /** One stall this long is enough by itself. Shorter than the player's own reload of a stuck stream. */
        const val LONG_STALL_MS = 6_000L
        /** A start this slow means segments take several times longer to arrive than to play... */
        const val SLOW_START_MS = 12_000L
        /** ...and this much of downloading without keeping up shows it sooner. */
        const val SLOW_START_LOADING_MS = 6_000L

        /** Video arriving slower than this share of its playing time isn't keeping up. */
        const val KEEPS_UP = 0.85
        /** How long a download has to go on to say how fast it is, and how far back that looks. */
        const val MEASURE_MS = 2_500L
        const val MEASURE_MAX_MS = 6_000L
        /** With the buffer empty this soon at that rate, there's just time for the segment on its way. */
        const val EMPTY_SOON_MS = 10_000L

        /** Longer than Kick's 6s playlist refresh, so its normal rise and fall evens out. */
        const val TREND_MS = 8_000L
        /** The start and end of the trend are averaged over this much each. */
        const val TREND_EDGE_MS = 2_000L
        /** Segments must have been downloading for this share of the trend. */
        const val BUSY_SHARE = 0.85f

        /** After a step, the segment on its way is still the old quality: give the new one time to show. */
        const val STEP_GAP_MS = 10_000L

        /** Steady playback before trying one quality up; doubles each time that turns out too soon. */
        const val RAISE_MS = 120_000L
        const val MAX_RAISE_MS = 16 * 60_000L
        /** A quality that lasted this long after going up was a good call. */
        const val PROVEN_MS = 5 * 60_000L
        /** The speed estimate can be stuck low on small segments: after this many waits, try anyway. */
        const val RAISE_ANYWAY = 3
        /** Without a sign of a weak connection, a whole [TREND_MS] of keeping up is enough. */
        const val QUICK_RAISE_MS = TREND_MS

        /** Speed beyond a quality's own bitrate it takes to play steadily. */
        private const val HEADROOM = 1.25
        /** Hardly anything arriving says the connection is stuck, not how much it can carry. */
        private const val STUCK_BPS = 100_000L

        /**
         * Where to go from [from]: straight to the best quality that [speed] carries, rather than
         * stalling at each one on the way there; just one down when the speed isn't known.
         */
        fun lowerFrom(from: Int, ladder: List<Rung>, speed: Long?): Int? {
            val below = ladder.filter { it.height < from }.sortedBy { it.height }
            if (speed == null || speed < STUCK_BPS) return below.lastOrNull()?.height
            return (below.lastOrNull { it.bitsPerSecond * HEADROOM <= speed } ?: below.firstOrNull())?.height
        }
    }

    private val trend = ArrayDeque<Sample>()
    private val stalls = ArrayDeque<Long>()
    /** While downloading without a break: when, and how much video had arrived by then. */
    private val run = ArrayDeque<Pair<Long, Long>>()
    private var runSince = 0L
    private var last: Sample? = null
    /** Time spent playing since the last start or seek, until it's [SETTLE_MS]. */
    private var playedMs = 0L
    private var bufferingSince: Long? = null
    private var stallCounted = false
    private var lastStepAt: Long? = null
    private var lastRaiseAt: Long? = null
    /** Time spent playing since the last stall or step. */
    private var steadyMs = 0L
    private var raiseWaitMs = RAISE_MS

    /**
     * Playback was started, sought, paused or reloaded: the buffering that follows is expected.
     * What's known about the connection stays.
     */
    fun interrupt() {
        trend.clear()
        run.clear()
        last = null
        playedMs = 0
        bufferingSince = null
        stallCounted = false
    }

    /** Forgets everything: a different stream, or a quality picked by hand. */
    fun reset() {
        interrupt()
        stalls.clear()
        lastStepAt = null
        lastRaiseAt = null
        steadyMs = 0
        raiseWaitMs = RAISE_MS
    }

    fun onSample(s: Sample, o: Options): Step {
        val sincePrevious = last?.let { s.atMs - it.atMs } ?: 0L
        val wasPlaying = last?.buffering == false
        measure(s, last)
        last = s
        while (stalls.isNotEmpty() && s.atMs - stalls.first() > STALL_WINDOW_MS) stalls.removeFirst()
        return if (s.buffering) onBuffering(s, o) else onPlaying(s, o, if (wasPlaying) sincePrevious else 0L)
    }

    private fun onBuffering(s: Sample, o: Options): Step {
        trend.clear()
        val since = bufferingSince ?: s.atMs.also { bufferingSince = it }
        val waited = s.atMs - since
        if (playedMs < SETTLE_MS) {
            // Starting up or seeking, which is meant to buffer, unless it hardly gets anywhere.
            val tooSlow = tooSlow() && s.atMs - runSince >= SLOW_START_LOADING_MS
            return if (s.loading && (waited >= SLOW_START_MS || tooSlow) && mayStep(s.atMs)) weaken(s.atMs, o) else Step.NONE
        }
        steadyMs = 0
        if (!s.loading || !mayStep(s.atMs)) return Step.NONE
        if (!stallCounted) {
            stallCounted = true
            stalls += s.atMs
            // Not a hiccup if it had been coming. (Low latency holds too little to tell those apart.)
            if (!o.canUseNormalBuffer && tooSlow()) return weaken(s.atMs, o)
        }
        return if (stalls.size >= STALLS || waited >= LONG_STALL_MS) weaken(s.atMs, o) else Step.NONE
    }

    private fun onPlaying(s: Sample, o: Options, playedFor: Long): Step {
        bufferingSince = null
        stallCounted = false
        playedMs += playedFor
        steadyMs += playedFor
        if (playedMs < SETTLE_MS) return Step.NONE
        trend += s
        while (s.atMs - trend.first().atMs > TREND_MS) trend.removeFirst()
        if (!o.auto && mayStep(s.atMs) && (runningOut(o.canUseNormalBuffer) || (!o.canUseNormalBuffer && emptySoon(s)))) return weaken(s.atMs, o)
        val wait = when {
            o.quickRaise -> QUICK_RAISE_MS
            o.roomToRaise -> raiseWaitMs
            else -> raiseWaitMs * RAISE_ANYWAY
        }
        if (!o.lowered || steadyMs < wait || (o.quickRaise && tooSlow())) return Step.NONE
        lastRaiseAt = s.atMs
        stepped(s.atMs)
        return Step.RAISE
    }

    /**
     * Follows how much video arrives: how much closer to live it gets, or what's buffered plus what
     * was played. (Not bytes and the stream's stated bitrate: a quiet picture takes far fewer.)
     */
    private fun measure(s: Sample, before: Sample?) {
        if (!s.loading) return run.clear()
        if (before == null || run.isEmpty()) {
            run.clear()
            runSince = s.atMs
            run += s.atMs to 0L
            return
        }
        val time = s.atMs - before.atMs
        val arrived = if (s.behindMs != null && before.behindMs != null) time - (s.behindMs - before.behindMs)
        else s.bufferMs - before.bufferMs + if (before.buffering) 0L else time
        run += s.atMs to run.last().second + arrived
        while (s.atMs - run.first().first > MEASURE_MAX_MS) run.removeFirst()
    }

    /** Seconds of video arriving per second of downloading; null when there's too little to tell. */
    private fun arriving(): Double? {
        val (since, had) = run.firstOrNull() ?: return null
        val (now, has) = run.last()
        return if (now - since < MEASURE_MS) null else (has - had).toDouble() / (now - since)
    }

    private fun tooSlow() = arriving().let { it != null && it < KEEPS_UP }

    private fun emptySoon(s: Sample): Boolean {
        val rate = arriving() ?: return false
        return rate < KEEPS_UP && s.bufferMs / (1 - rate) <= EMPTY_SOON_MS
    }

    private fun mayStep(now: Long) = lastStepAt.let { it == null || now - it >= STEP_GAP_MS }

    /**
     * Whether the buffer has been shrinking, with segments downloading all the while, fast enough
     * to be empty within seconds. Low latency only ever holds a couple of seconds, so there less of
     * a drop counts, but closer to running out.
     */
    private fun runningOut(lowLatency: Boolean): Boolean {
        val end = trend.last().atMs
        val start = trend.first().atMs
        if (end - start < TREND_MS - 1_000L) return false
        if (trend.count { it.loading } < trend.size * BUSY_SHARE) return false
        val early = trend.filter { it.atMs - start <= TREND_EDGE_MS }
        val late = trend.filter { end - it.atMs <= TREND_EDGE_MS }
        fun List<Sample>.buffer() = map { it.bufferMs }.average()
        val drained = early.buffer() - late.buffer()
        val fellBehind = if (trend.all { it.behindMs != null }) {
            late.map { it.behindMs!! }.average() - early.map { it.behindMs!! }.average()
        } else drained
        val lost = minOf(drained, fellBehind)
        if (lost < if (lowLatency) 1_000 else 2_000) return false
        val overMs = late.map { it.atMs }.average() - early.map { it.atMs }.average()
        return late.buffer() / (lost / overMs) <= if (lowLatency) 6_000 else 12_000
    }

    /** The connection isn't keeping up: the next thing to try, if there's one left. */
    private fun weaken(now: Long, o: Options): Step {
        val step = when {
            o.canLower -> Step.LOWER
            o.canUseNormalBuffer -> Step.NORMAL_BUFFER
            else -> return Step.NONE
        }
        lastRaiseAt?.let { raised ->
            raiseWaitMs = if (now - raised < PROVEN_MS) minOf(raiseWaitMs * 2, MAX_RAISE_MS) else RAISE_MS
            lastRaiseAt = null
        }
        stepped(now)
        return step
    }

    private fun stepped(now: Long) {
        lastStepAt = now
        steadyMs = 0
        trend.clear()
        stalls.clear()
        // Known to be weak (or being tried out): one more stall soon after is enough to go down.
        stalls += now
    }
}
