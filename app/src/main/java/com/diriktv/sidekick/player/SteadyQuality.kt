package com.diriktv.sidekick.player

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.Player
import com.diriktv.sidekick.R
import com.diriktv.sidekick.SidekickApp
import com.diriktv.sidekick.data.Network

/**
 * Keeps a live stream playing on a weak connection: feeds [QualityGuard] from the player and does
 * what it decides. Everything here is for the stream being watched only; the saved quality and the
 * low latency setting never change.
 *
 * [before] looked after this stream on the player that this one's took over from.
 *
 * Covers the live playlist and a rewind into the recording, not past broadcasts and clips.
 */
internal class SteadyQuality(private val act: PlayerActivity, before: SteadyQuality? = null) {
    private val player get() = act.player
    private val steer = PlayerFactory.steer(act.player)
    private val guard = QualityGuard()
    private val loads get() = steer.loads
    private var ladder = emptyList<QualityGuard.Rung>()
    /** The lowered quality playback was already restarted for, so it's done once. */
    private var droppedFor = 0

    /** The tallest quality allowed for now, or 0 while nothing is held back. */
    val loweredTo get() = steer.cap

    /** Low latency is set aside: it kept rebuffering even at the lowest quality. */
    var normalBuffer = false
        private set

    init {
        // Handed over from a preview: carry on from the quality it has, but look after it here.
        val held = steer.hold
        steer.preview?.let {
            if (it.dropped) weakAt = SystemClock.elapsedRealtime()
            it.stop()
        }
        player.addAnalyticsListener(loads)
        player.addListener(object : Player.Listener {
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) guard.interrupt()
            }
        })
        onQualityChosen()
        steer.hold = held
        before?.let {
            steer.cap = it.steer.cap
            normalBuffer = it.normalBuffer
        }
    }

    /** A different stream: nothing learned about the last one carries over. */
    fun reset() {
        normalBuffer = false
        ladder = emptyList()
        onQualityChosen()
    }

    /** The quality to play was settled (by the viewer, or because the TV couldn't decode a higher one). */
    fun onQualityChosen() {
        guard.reset()
        loads.forgetHeight()
        droppedFor = 0
        steer.cap = 0
        steer.hold = 0
        steer.fixed = act.qualityHeight
    }

    /** Low latency was switched on or off by hand: it gets a fresh chance. */
    fun onLatencyChosen() {
        normalBuffer = false
        guard.reset()
    }

    /** About to load the stream again, or its recording. */
    fun onLoad() {
        guard.interrupt()
        loads.clear()
    }

    /** Called twice a second. [busy]: something else has the player (an error, a reload, the end card). */
    fun tick(busy: Boolean) {
        val state = player.playbackState
        if (busy || act.audioOnly || act.mode == PlayerActivity.Mode.VOD || act.pendingSeek != null || !player.playWhenReady ||
            player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE ||
            (state != Player.STATE_READY && state != Player.STATE_BUFFERING)
        ) return guard.interrupt()

        val now = SystemClock.elapsedRealtime()
        val ladder = ladder()
        val playing = playingHeight(ladder)
        val speed = loads.speed(now)
        val lower = QualityGuard.lowerFrom(playing, ladder, speed)
        val lowLatency = act.mode == PlayerActivity.Mode.LIVE && act.lowLatencyNow
        val auto = act.qualityHeight == 0
        val holding = auto && lowLatency
        steer.hold = if (holding) maxOf(steer.hold, loads.height.takeIf { it > 0 } ?: player.videoFormat?.height ?: 0) else 0
        // Holding on isn't enough: after a preview or another stream Auto may well start out low.
        val higher = when {
            steer.cap > 0 -> ladder.firstOrNull { it.height > steer.cap }
            holding && steer.hold > 0 -> ladder.firstOrNull { it.height > steer.hold }
            else -> null
        }
        val buffer = player.totalBufferedDuration
        val offset = player.currentLiveOffset
        val step = guard.onSample(
            QualityGuard.Sample(
                atMs = now,
                buffering = state == Player.STATE_BUFFERING,
                bufferMs = buffer,
                behindMs = if (offset == C.TIME_UNSET) null else offset - buffer,
                // With no connection at all, a lower quality wouldn't load either.
                loading = loads.waiting(now) && Network.online,
            ),
            QualityGuard.Options(
                canLower = lower != null,
                // Moving to the normal buffer reloads at live, so not while rewound.
                canUseNormalBuffer = lowLatency && !act.userRewoundLive,
                lowered = higher != null,
                quickRaise = holding && weakAt.let { it == null || now - it > WEAK_FOR_MS },
                roomToRaise = lowLatency || higher == null || higher.bitsPerSecond * ROOM <= measuredSpeed(),
                // In low latency Auto can't tell, so there it's treated like a fixed quality.
                auto = auto && !holding,
            ),
        )
        when (step) {
            QualityGuard.Step.NONE -> Unit
            QualityGuard.Step.LOWER -> lower?.let {
                weakAt = now
                lowerTo(it, playing)
            }
            QualityGuard.Step.RAISE -> higher?.let { raiseTo(it, ladder, lowLatency) }
            QualityGuard.Step.NORMAL_BUFFER -> {
                normalBuffer = true
                act.controls.flashOsd(act.getString(R.string.steady_low_latency_paused), R.drawable.ic_bolt, 4000)
                act.reloadLive()
            }
        }
        if (state == Player.STATE_BUFFERING) dropOversized(now)
    }

    /**
     * Lowered too late: the picture has stopped, and a segment in the quality that was too much is
     * still trickling in. Waiting it out takes far longer than starting over at live in the lower one.
     */
    private fun dropOversized(now: Long) {
        val age = loads.segmentAgeMs(now) ?: return
        if (steer.cap == 0 || loads.height <= steer.cap || age < OVERSIZED_MS || droppedFor == steer.cap) return
        if (act.mode != PlayerActivity.Mode.LIVE || act.userRewoundLive) return
        droppedFor = steer.cap
        act.reloadLive()
    }

    private fun lowerTo(height: Int, from: Int) {
        steer.cap = height
        steer.hold = 0
        droppedFor = 0
        act.controls.flashOsd(
            act.getString(if (act.qualityHeight == 0) R.string.steady_auto_lowered else R.string.steady_lowered, "${from}p", "${height}p"),
            R.drawable.ic_hd, 4000)
    }

    /** One quality up, or to the best there's ample room for (low latency can't tell, see [tick]). */
    private fun raiseTo(next: QualityGuard.Rung, ladder: List<QualityGuard.Rung>, lowLatency: Boolean) {
        val best = if (lowLatency) null else ladder.lastOrNull { it.bitsPerSecond * AMPLE_ROOM <= measuredSpeed() }?.height
        val height = maxOf(next.height, best ?: 0)
        steer.cap = if (height >= ladder.last().height) 0 else height
        if (act.qualityHeight == 0 && lowLatency) steer.hold = height
        // Auto goes up when it sees fit, so there's nothing to announce.
        if (act.qualityHeight > 0) {
            act.controls.flashOsd(act.getString(R.string.steady_raised, "${height}p"), R.drawable.ic_hd, 3000)
        }
    }

    /**
     * Qualities the player can move between without reloading, lowest first. Remembered, because a
     * stream that's being loaded again has none until its first playlist is in.
     */
    private fun ladder(): List<QualityGuard.Rung> {
        val tracks = act.menu.videoTracks().filter { it.group.isTrackSelected(it.index) && it.format.height > 0 }
        if (tracks.isNotEmpty()) ladder = tracks.groupBy { it.format.height }.toSortedMap()
            .map { (height, same) -> QualityGuard.Rung(height, same.maxOf { it.format.bitrate }.toLong()) }
        return ladder
    }

    /** What's being downloaded, which is ahead of what's on screen; before that's known, what will be. */
    private fun playingHeight(ladder: List<QualityGuard.Rung>): Int {
        val h = loads.height.takeIf { it > 0 } ?: player.videoFormat?.height?.takeIf { it > 0 } ?: ladder.lastOrNull()?.height ?: 0
        return if (steer.cap > 0) minOf(h, steer.cap) else h
    }

    /**
     * The player's own estimate, for going up. (Not asked in low latency: segments there download
     * as they're being made, so they always look about as slow as the stream itself.)
     */
    private fun measuredSpeed() = SidekickApp.bandwidthMeter(act).bitrateEstimate

    private companion object {
        /** Speed beyond a quality's bitrate before trying it again, and before skipping ones in between. */
        const val ROOM = 1.25
        const val AMPLE_ROOM = 2.0
        /** Longer than a segment plays for. */
        const val OVERSIZED_MS = 2_500L

        /** When a stream last had to be lowered: the next one is on the same connection. */
        var weakAt: Long? = null
        const val WEAK_FOR_MS = 10 * 60_000L
    }
}
