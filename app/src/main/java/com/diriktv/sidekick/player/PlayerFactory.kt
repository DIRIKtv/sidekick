package com.diriktv.sidekick.player

import android.content.Context
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLivePlaybackSpeedControl
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.DefaultAllocator
import com.diriktv.sidekick.SidekickApp
import com.diriktv.sidekick.data.KickApi

/** Builds players and media items the same way for the full-screen player and multi-view. */
object PlayerFactory {
    /** Plain media playback, so the TV and other apps know what kind of sound this is. */
    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
        .build()

    /**
     * [maxHeight] caps the video quality (multi-view tiles don't need source); 0 = no cap.
     * [leveler] evens out loudness; keep a reference to switch it on and off while playing.
     * [audioFocus]: the player takes audio focus, so it pauses when another app starts playing
     * and turns down for a notification. Off for muted previews and multi-view tiles (which
     * would otherwise pause each other).
     * [preview] starts with a small buffer (see [BufferControl]); switch it to full with [fullBuffer].
     */
    fun create(
        context: Context,
        maxHeight: Int = 0,
        leveler: LoudnessLeveler? = null,
        audioFocus: Boolean = true,
        preview: Boolean = false,
    ): ExoPlayer {
        val steer = QualitySteer()
        val dataSource = OkHttpDataSource.Factory(KickApi.http).setTransferListener(steer.loads)
        val loadControl = BufferControl(preview)
        val renderers = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
                DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(listOfNotNull<AudioProcessor>(leveler).toTypedArray())
                    .build()
        }.setEnableDecoderFallback(true) // a decoder that fails to start hands over to the next one on the TV
        val liveSpeed = DefaultLivePlaybackSpeedControl.Builder()
            // Media3's default 0.999 smoothing has an ~11-minute half-life, so a single stall pins
            // live offset high for many minutes; 0.95 still smooths jitter but recovers in seconds.
            .setMinPossibleLiveOffsetSmoothingFactor(0.95f)
            .setMinUpdateIntervalMs(500L)
            .setMaxLiveOffsetErrorMsForUnitSpeed(100L)
            .setTargetLiveOffsetIncrementOnRebufferMs(500L)
            .build()
        val player = ExoPlayer.Builder(context, renderers)
            .setTrackSelector(DefaultTrackSelector(context, steer))
            .setMediaSourceFactory(PrefetchPlaylists.SourceFactory(dataSource))
            .setBandwidthMeter(SidekickApp.bandwidthMeter(context))
            .setLoadControl(loadControl)
            .setLivePlaybackSpeedControl(liveSpeed)
            .setAudioAttributes(audioAttributes, audioFocus)
            .setHandleAudioBecomingNoisy(audioFocus)
            .build()
        controls[player] = loadControl
        steers[player] = steer
        // Captions start off; the full-screen player turns them on if the viewer wants them.
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .apply { if (maxHeight > 0) setMaxVideoSize(Int.MAX_VALUE, maxHeight) }
            .build()
        return player
    }

    private val controls = java.util.WeakHashMap<ExoPlayer, BufferControl>()
    private val steers = java.util.WeakHashMap<ExoPlayer, QualitySteer>()

    /** Changes the quality of [player] (made by [create]) without reloading what's buffered. */
    internal fun steer(player: ExoPlayer): QualitySteer = steers.getOrPut(player) { QualitySteer() }

    /**
     * [player] is a preview or a multi-view tile about to play a stream no taller than [maxHeight].
     * In low latency, Auto needs help not to end up at the lowest quality (see [QualitySteer.hold]).
     */
    fun steadyPreview(player: ExoPlayer, maxHeight: Int, lowLatency: Boolean) {
        val steer = steer(player)
        if (lowLatency) (steer.preview ?: SteadyPreview(player, steer).also { steer.preview = it }).start(maxHeight)
        else steer.preview?.stop()
    }

    /** The preview or tile [player] now has room for [maxHeight]. */
    fun resizePreview(player: ExoPlayer, maxHeight: Int) {
        steer(player).preview?.resize(maxHeight)
    }

    /**
     * A preview player became the full-screen one: it now keeps the appropriate buffer for
     * [lowLatency], and takes audio focus like any other player.
     */
    fun promote(player: ExoPlayer, lowLatency: Boolean = false) {
        controls[player]?.apply {
            this.lowLatency = lowLatency
            full = true
        }
        player.setAudioAttributes(audioAttributes, true)
        player.setHandleAudioBecomingNoisy(true)
    }

    /** Switches the player's buffer policy between tight low-latency live and normal buffering. */
    fun setLowLatency(player: ExoPlayer, lowLatency: Boolean) {
        controls[player]?.lowLatency = lowLatency
    }

    /**
     * Kick serves everything as HLS except the odd progressive clip. [lowLatency] live streams
     * also read the playlist's prefetch segments (see [PrefetchPlaylists]). [audioOnly] is
     * just the sound, or as little else as Kick has (see [PrefetchPlaylists.soundOnly]).
     */
    fun item(
        url: String,
        live: MediaItem.LiveConfiguration? = null,
        metadata: MediaMetadata? = null,
        lowLatency: Boolean = false,
        audioOnly: Boolean = false,
    ): MediaItem =
        MediaItem.Builder().setUri(if (audioOnly && live != null) PrefetchPlaylists.withAudioOnly(url) else url)
            .apply { if (!url.substringBefore('?').endsWith(".mp4")) setMimeType(MimeTypes.APPLICATION_M3U8) }
            .apply { live?.let { setLiveConfiguration(it) } }
            .apply { metadata?.let { setMediaMetadata(it) } }
            .apply { if (live != null || audioOnly) setTag(PrefetchPlaylists.PlayTag(lowLatency, audioOnly)) }
            .build()

    /**
     * Kick's segments are 2s. Normally the player stays well back, so a slow segment never
     * stalls it; "Low latency" reads the segments still being made and sits a couple from live.
     * Both modes cap [MediaItem.LiveConfiguration.maxOffsetMs] so rebuffers can't ratchet target
     * latency upward forever.
     */
    fun liveConfig(lowLatency: Boolean): MediaItem.LiveConfiguration =
        MediaItem.LiveConfiguration.Builder()
            .setTargetOffsetMs(if (lowLatency) LOW_LATENCY_TARGET_MS else 12_000L)
            .setMinOffsetMs(if (lowLatency) LOW_LATENCY_MIN_OFFSET_MS else 6_000L)
            .setMaxOffsetMs(if (lowLatency) LOW_LATENCY_MAX_OFFSET_MS else 20_000L)
            .setMinPlaybackSpeed(if (lowLatency) 0.96f else 0.97f)
            .setMaxPlaybackSpeed(if (lowLatency) 1.10f else 1.05f)
            .build()

    /** How far behind live "Low latency" aims. */
    const val LOW_LATENCY_TARGET_MS = 3_000L
    const val LOW_LATENCY_MIN_OFFSET_MS = 1_500L
    /** Upper bound on ExoPlayer's adaptive live target in low-latency mode. */
    const val LOW_LATENCY_MAX_OFFSET_MS = 6_000L
    /** Beyond this lag in low-latency mode (when not manually rewound), snap back to live. */
    const val LOW_LATENCY_CATCHUP_MS = 12_000L
    /** Beyond this lag (or if HlsMediaSource ratcheted its target), reload the live source fresh. */
    const val LOW_LATENCY_RELOAD_MS = 30_000L

    enum class DriftAction { NONE, SEEK_LIVE, RELOAD_LIVE }

    /**
     * Decides whether a low-latency live stream has drifted far enough behind live to need a
     * jump or reload (for example after a temporary stall, Wi-Fi dip or HlsMediaSource target ratchet).
     */
    fun driftAction(
        liveOffsetMs: Long,
        sourceTargetOffsetMs: Long,
        lowLatency: Boolean,
        userRewound: Boolean,
    ): DriftAction {
        if (!lowLatency || userRewound || liveOffsetMs == C.TIME_UNSET) return DriftAction.NONE
        val ratcheted = sourceTargetOffsetMs != C.TIME_UNSET && sourceTargetOffsetMs > LOW_LATENCY_MAX_OFFSET_MS + 2_000L
        return when {
            liveOffsetMs >= LOW_LATENCY_RELOAD_MS || (ratcheted && liveOffsetMs >= LOW_LATENCY_CATCHUP_MS) -> DriftAction.RELOAD_LIVE
            liveOffsetMs >= LOW_LATENCY_CATCHUP_MS -> DriftAction.SEEK_LIVE
            else -> DriftAction.NONE
        }
    }

    /**
     * Buffer policy:
     * - Focus previews keep only a few seconds so browsing doesn't download a minute per card.
     * - Low-latency live streams cap buffering at 8s and resume after 1.5s, so a hiccup cannot
     *   build up a 50-second RAM backlog or force multi-segment waits after every rebuffer.
     * - Normal live, DVR and VOD keep a healthy 20-50s buffer.
     */
    private class BufferControl(preview: Boolean) : LoadControl {
        private val allocator = DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE)
        private val normal = DefaultLoadControl.Builder()
            .setAllocator(allocator)
            .setBufferDurationsMs(20_000, 50_000, 1_500, 3_000)
            .build()
        private val tight = DefaultLoadControl.Builder()
            .setAllocator(allocator)
            .setBufferDurationsMs(3_000, 8_000, 1_000, 1_500)
            .build()

        @Volatile var full = !preview
        @Volatile var lowLatency = false

        private fun active(): DefaultLoadControl = if (full && lowLatency) tight else normal

        override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean =
            if (!full && parameters.bufferedDurationUs >= PREVIEW_BUFFER_US) false
            else active().shouldContinueLoading(parameters)

        override fun onPrepared(playerId: PlayerId) { normal.onPrepared(playerId); tight.onPrepared(playerId) }
        override fun onTracksSelected(parameters: LoadControl.Parameters, trackGroups: TrackGroupArray, trackSelections: Array<out ExoTrackSelection?>) {
            normal.onTracksSelected(parameters, trackGroups, trackSelections)
            tight.onTracksSelected(parameters, trackGroups, trackSelections)
        }
        override fun onStopped(playerId: PlayerId) { normal.onStopped(playerId); tight.onStopped(playerId) }
        override fun onReleased(playerId: PlayerId) { normal.onReleased(playerId); tight.onReleased(playerId) }
        override fun getAllocator(playerId: PlayerId): Allocator = normal.getAllocator(playerId)
        override fun getBackBufferDurationUs(playerId: PlayerId) = normal.getBackBufferDurationUs(playerId)
        override fun retainBackBufferFromKeyframe(playerId: PlayerId) = normal.retainBackBufferFromKeyframe(playerId)
        override fun shouldStartPlayback(parameters: LoadControl.Parameters) = active().shouldStartPlayback(parameters)
        override fun shouldContinuePreloading(playerId: PlayerId, timeline: Timeline, mediaPeriodId: MediaSource.MediaPeriodId, bufferedDurationUs: Long) =
            active().shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)

        companion object {
            const val PREVIEW_BUFFER_US = 6_000_000L
        }
    }
}
