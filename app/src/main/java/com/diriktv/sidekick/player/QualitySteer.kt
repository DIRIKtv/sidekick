package com.diriktv.sidekick.player

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.upstream.BandwidthMeter
import com.google.common.collect.ImmutableList
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/**
 * Changes the quality of the next segment without touching what's already buffered.
 *
 * Changing the player's track parameters (an override, a maximum size) makes ExoPlayer throw the
 * buffer away and start loading again, which is a stall of its own: no good for avoiding one. So the
 * player always gets a set of qualities to move between, and this says which of them it may use.
 */
internal class QualitySteer : AdaptiveTrackSelection.Factory() {
    /** The height the viewer chose, played whatever the measured speed; 0 = Auto. */
    @Volatile var fixed = 0
    /** Nothing taller than this for now, because the connection can't keep up; 0 = no limit. */
    @Volatile var cap = 0
    /**
     * Auto doesn't go below this by itself; 0 = no such floor. In low latency segments download as
     * they're being made, so any connection seems about as slow as the stream: left to that
     * measurement, Auto would go down again and again until it's at the lowest quality.
     */
    @Volatile var hold = 0
    /** Set while this is a preview or a multi-view tile, see [PlayerFactory.steadyPreview]. */
    var preview: SteadyPreview? = null
    /** What the player is downloading, to tell when that's too slow. */
    val loads = SegmentLoads()

    /** Whether a video of [height] may play, given that Auto would say [autoAllows]. */
    fun allows(height: Int, autoAllows: Boolean): Boolean = when {
        height <= 0 -> autoAllows
        cap in 1 until height -> false
        fixed > 0 -> height <= fixed
        else -> autoAllows || height <= hold
    }

    override fun createAdaptiveTrackSelection(
        group: TrackGroup,
        tracks: IntArray,
        type: Int,
        bandwidthMeter: BandwidthMeter,
        adaptationCheckpoints: ImmutableList<AdaptiveTrackSelection.AdaptationCheckpoint>,
    ): AdaptiveTrackSelection = object : AdaptiveTrackSelection(
        group, tracks, type, bandwidthMeter,
        DEFAULT_MIN_DURATION_FOR_QUALITY_INCREASE_MS.toLong(),
        DEFAULT_MAX_DURATION_FOR_QUALITY_DECREASE_MS.toLong(),
        DEFAULT_MIN_DURATION_TO_RETAIN_AFTER_DISCARD_MS.toLong(),
        DEFAULT_MAX_WIDTH_TO_DISCARD,
        DEFAULT_MAX_HEIGHT_TO_DISCARD,
        DEFAULT_BANDWIDTH_FRACTION,
        DEFAULT_BUFFERED_FRACTION_TO_LIVE_EDGE_FOR_QUALITY_INCREASE,
        adaptationCheckpoints,
        androidx.media3.common.util.Clock.DEFAULT,
    ) {
        // Asked from the best quality down; the first one allowed plays, or else the lowest.
        override fun canSelectFormat(format: Format, trackBitrate: Int, effectiveBitrate: Long): Boolean =
            allows(format.height, super.canSelectFormat(format, trackBitrate, effectiveBitrate))
    }
}

/**
 * Auto in low latency for the players [SteadyQuality] doesn't look after: previews and multi-view
 * tiles. Keeps them at the best quality they're meant for, and goes one down each time that turns
 * out to be too much. They're small or short-lived, so there's no going back up.
 */
internal class SteadyPreview(private val player: ExoPlayer, private val steer: QualitySteer) : Player.Listener {
    private var played = false
    /** It rebuffered, so the connection is weak. */
    var dropped = false
        private set

    init {
        player.addListener(this)
    }

    /** About to play a stream, no taller than [maxHeight]. */
    fun start(maxHeight: Int) {
        played = false
        dropped = false
        steer.hold = maxHeight
    }

    /** The space it plays in changed, and [maxHeight] with it. */
    fun resize(maxHeight: Int) {
        if (steer.hold > 0) steer.hold = if (dropped) minOf(steer.hold, maxHeight) else maxHeight
    }

    fun stop() {
        player.removeListener(this)
        steer.hold = 0
        steer.preview = null
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_READY) played = true
        if (playbackState != Player.STATE_BUFFERING || !played || steer.hold == 0) return
        val heights = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
            .flatMap { g -> (0 until g.length).filter { g.isTrackSelected(it) }.map { g.getTrackFormat(it).height } }
        val playing = player.videoFormat?.height?.takeIf { it > 0 } ?: return
        dropped = true
        steer.hold = oneDown(minOf(playing, steer.hold), heights)
    }

    companion object {
        /** The best of [heights] below [height], or the lowest there is. */
        fun oneDown(height: Int, heights: List<Int>): Int =
            heights.filter { it in 1 until height }.maxOrNull() ?: heights.filter { it > 0 }.minOrNull() ?: height
    }
}

/**
 * What the player is downloading, noticed while it arrives: a segment that's too big for the
 * connection has to be caught long before it's finished. (The player's own isLoading also covers
 * waiting for a live playlist to list something new, and its speed estimate only hears about
 * finished downloads.)
 */
internal class SegmentLoads : AnalyticsListener, TransferListener {
    private var segment: Long? = null
    private var segmentSince = 0L
    /** Playlists on their way, and since when. */
    private val playlists = HashMap<Long, Long>()
    private val received = AtomicLong()
    /** When a segment last got any bytes. */
    @Volatile private var segmentBytesAt = 0L
    /** When the latest playlist that came back promptly was asked for. */
    private var playlistFineAt: Long? = null
    /** How much of [received] there was when the current segment was asked for. */
    private var receivedBefore = 0L
    /** Bytes received so far at moments of the current run of segments, oldest first. */
    private val progress = ArrayDeque<Pair<Long, Long>>()
    private var idleSince = 0L

    /** How tall the last video segment asked for is. */
    var height = 0
        private set

    companion object {
        /** A playlist is a few kilobytes: one that takes this long is stuck behind a bad connection. */
        const val PLAYLIST_LATE_MS = 2_000L
        /** No connection that still works is silent this long in the middle of a segment. */
        const val SILENT_MS = 1_000L
        private const val PROMPT_MS = 1_000L

        /**
         * Low latency asks for segments before they're made, so when the streamer's own upload
         * hiccups, one stays open with nothing coming. The connection is fine if a playlist asked
         * for since then ([playlistFineAt]) came straight back: were it slow, both would crawl.
         */
        fun streamerIsLate(now: Long, silentSince: Long, playlistFineAt: Long?): Boolean =
            now - silentSince >= SILENT_MS && playlistFineAt != null && playlistFineAt >= silentSince
        /** Segments closer together than this are one run: playlists come in between. */
        private const val RUN_GAP_MS = 400L
        /** The speed is measured over at least, and at most, this much of a run. */
        private const val MIN_MEASURE_MS = 1_500L
        private const val MAX_MEASURE_MS = 6_000L
    }

    fun clear() {
        segment = null
        playlists.clear()
        progress.clear()
        idleSince = 0L
        playlistFineAt = null
    }

    /** A different stream, or a different quality chosen for it. */
    fun forgetHeight() {
        height = 0
    }

    /** How long the video segment on its way has taken so far, or null when there is none. */
    fun segmentAgeMs(now: Long): Long? = if (segment == null) null else now - segmentSince

    /** Whether the player is waiting for the connection, rather than for the streamer. */
    fun waiting(now: Long): Boolean {
        if (playlists.values.any { now - it >= PLAYLIST_LATE_MS }) return true
        if (segment == null) return now - idleSince < RUN_GAP_MS
        return !streamerIsLate(now, maxOf(segmentSince, segmentBytesAt), playlistFineAt)
    }

    /** Bits per second over the last few seconds of segments; null until there's enough to tell. Call it regularly. */
    fun speed(now: Long): Long? {
        if (segment == null && now - idleSince > RUN_GAP_MS) progress.clear()
        val total = received.get()
        // From the first byte on: getting an answer at all takes a while too, but says nothing about speed.
        if (progress.isNotEmpty() || (segment != null && total > receivedBefore)) progress += now to total
        while (progress.size > 1 && now - progress.first().first > MAX_MEASURE_MS) progress.removeFirst()
        val (since, had) = progress.firstOrNull() ?: return null
        return if (now - since < MIN_MEASURE_MS) null else (total - had) * 8_000 / (now - since)
    }

    private fun isVideo(d: MediaLoadData) = d.dataType == C.DATA_TYPE_MEDIA && d.trackType != C.TRACK_TYPE_TEXT && d.trackType != C.TRACK_TYPE_AUDIO

    override fun onLoadStarted(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData, retryCount: Int) {
        val now = SystemClock.elapsedRealtime()
        if (isVideo(mediaLoadData)) {
            if (now - idleSince > RUN_GAP_MS && segment == null) progress.clear()
            // Segments load one at a time, so a new one also stands in for an ending that was never heard.
            segment = loadEventInfo.loadTaskId
            segmentSince = now
            receivedBefore = received.get()
            height = mediaLoadData.trackFormat?.height?.takeIf { it > 0 } ?: height
        } else if (mediaLoadData.dataType == C.DATA_TYPE_MANIFEST) {
            playlists.getOrPut(loadEventInfo.loadTaskId) { now }
        }
    }

    override fun onLoadCompleted(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData) {
        playlists[loadEventInfo.loadTaskId]?.let { if (SystemClock.elapsedRealtime() - it <= PROMPT_MS) playlistFineAt = it }
        ended(loadEventInfo)
    }

    override fun onLoadCanceled(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData) = ended(loadEventInfo)

    override fun onLoadError(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData, error: IOException, wasCanceled: Boolean) =
        ended(loadEventInfo)

    private fun ended(info: LoadEventInfo) {
        playlists.remove(info.loadTaskId)
        if (info.loadTaskId != segment) return
        segment = null
        idleSince = SystemClock.elapsedRealtime()
    }

    // On the downloading threads.
    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
        received.addAndGet(bytesTransferred.toLong())
        if (dataSpec.uri.path?.endsWith(".m3u8") != true) segmentBytesAt = SystemClock.elapsedRealtime()
    }

    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
}
