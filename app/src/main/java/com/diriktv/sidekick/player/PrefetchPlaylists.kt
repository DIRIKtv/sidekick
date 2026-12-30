package com.diriktv.sidekick.player

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistParserFactory
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.ParsingLoadable
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * Low latency for Kick's live streams.
 *
 * Kick's video service (Amazon IVS) lists, after the finished segments of a live playlist, the
 * next one or two as `#EXT-X-PREFETCH:<url>`: segments still being made, which download as they're
 * produced. ExoPlayer doesn't know that tag, so it can only start a segment once it's finished and
 * has to stay a few segments behind. Rewritten as ordinary segments, the player can fetch them
 * early and sit a couple of seconds from live. A prefetch segment keeps its address when it
 * becomes a finished one in the next playlist, so nothing is fetched twice.
 */
internal object PrefetchPlaylists {
    /** How a media item should play, as its tag (see [PlayerFactory.item]). */
    data class PlayTag(
        /** Live, with the prefetch segments. */
        val lowLatency: Boolean,
        /** Just the sound, see [soundOnly]. */
        val audioOnly: Boolean,
    )

    /** What Kick's video service calls a live stream's sound without the picture. */
    private const val AUDIO_ONLY = "audio_only"
    private const val STREAM_INF = "#EXT-X-STREAM-INF:"
    private val BANDWIDTH = Regex("[:,]BANDWIDTH=(\\d+)")

    /** [url], a live stream's address, asking for its sound-only version to be listed too. */
    fun withAudioOnly(url: String) = "$url${if ('?' in url) '&' else '?'}allow_$AUDIO_ONLY=true"

    /**
     * A list of qualities with one left, for playing only the sound: Kick's sound-only version of a
     * live stream, which ExoPlayer would never pick next to ones with a picture. Recordings don't
     * have that, so there it's the smallest one, and the player leaves out its picture. Anything
     * but a list of qualities comes back as it was.
     */
    fun soundOnly(playlist: String): String {
        val lines = playlist.lines()
        val keep = lines.filter { it.startsWith(STREAM_INF) }
            .minByOrNull { if (it.contains("VIDEO=\"$AUDIO_ONLY\"")) 0L else BANDWIDTH.find(it)?.groupValues?.get(1)?.toLongOrNull() ?: Long.MAX_VALUE }
            ?: return playlist
        val out = ArrayList<String>()
        var skipping = false
        for (line in lines) {
            // A quality is its description followed by its address.
            if (line.startsWith(STREAM_INF)) skipping = line != keep
            if (!skipping) out += line
            else if (line.isNotBlank() && !line.startsWith("#")) skipping = false
        }
        return out.joinToString("\n")
    }

    private const val PREFETCH = "#EXT-X-PREFETCH:"
    private const val TARGET_DURATION = "#EXT-X-TARGETDURATION:"
    private const val PROGRAM_DATE_TIME = "#EXT-X-PROGRAM-DATE-TIME:"
    private const val ENDLIST = "#EXT-X-ENDLIST"
    private const val INDEPENDENT = "#EXT-X-INDEPENDENT-SEGMENTS"
    /** Only in the live playlists of Kick's video service. */
    private const val IVS_LIVE = "#EXT-X-NET-LIVE-VIDEO"

    /**
     * Rewrites a live Kick (IVS) media playlist for low-latency playback:
     * 1. Turns each `#EXT-X-PREFETCH:<url>` hint into a normal segment using the playlist's
     *    typical (median) segment duration (ignoring outlier segments).
     * 2. Lowers `#EXT-X-TARGETDURATION` to match the real segment cadence (IVS sends 2s segments
     *    but declares `TARGETDURATION:6`, which otherwise makes ExoPlayer wait 6s between reloads
     *    and starve the low-latency buffer).
     * 3. When [clockSkewMs] (`deviceNow - serverNow`) is non-zero, shifts `#EXT-X-PROGRAM-DATE-TIME`
     *    by `+clockSkewMs` so Media3's live-edge calculation (`deviceNow - playlistEnd`) stays true
     *    even on TV boxes whose system clock is off by minutes.
     * 4. Says that every segment starts with a keyframe, which is true but Kick doesn't mention.
     *    Without that ExoPlayer changes quality by loading the last segment again in the new one,
     *    and gives up on changing when that segment is already playing: just when the buffer is so
     *    low that a lower quality is needed.
     */
    fun rewrite(playlist: String, clockSkewMs: Long = 0L, lowLatency: Boolean = true): String {
        val hasPrefetch = lowLatency && playlist.contains(PREFETCH)
        val isLive = !playlist.contains(ENDLIST)
        val shiftClock = isLive && clockSkewMs != 0L && playlist.contains(PROGRAM_DATE_TIME)
        val addIndependent = isLive && !playlist.contains(INDEPENDENT) && (playlist.contains(IVS_LIVE) || playlist.contains(PREFETCH))
        if (!hasPrefetch && !(lowLatency && isLive) && !shiftClock && !addIndependent) return playlist

        val durations = ArrayList<Pair<Double, String>>()
        if (lowLatency) {
            for (line in playlist.lineSequence()) {
                if (line.startsWith("#EXTINF:")) {
                    val raw = line.removePrefix("#EXTINF:").substringBefore(',').trim()
                    val sec = raw.toDoubleOrNull()
                    if (sec != null && sec > 0.0) durations += sec to raw
                }
            }
        }
        if (!hasPrefetch && durations.isEmpty() && !shiftClock && !addIndependent) return playlist

        val typical = if (durations.isNotEmpty()) {
            durations.sortedBy { it.first }[(durations.size - 1) / 2]
        } else {
            2.0 to "2.000"
        }
        val targetSecs = kotlin.math.round(typical.first).toInt().coerceAtLeast(1)

        var changed = hasPrefetch || addIndependent
        val out = StringBuilder(playlist.length + 64)
        for (line in playlist.lineSequence()) {
            when {
                addIndependent && line.trimEnd() == "#EXTM3U" -> out.append(line).append('\n').append(INDEPENDENT).append('\n')
                lowLatency && isLive && durations.isNotEmpty() && line.startsWith(TARGET_DURATION) -> {
                    val declared = line.removePrefix(TARGET_DURATION).trim().toIntOrNull()
                    if (declared != null && declared > targetSecs) {
                        out.append(TARGET_DURATION).append(targetSecs).append('\n')
                        changed = true
                    } else {
                        out.append(line).append('\n')
                    }
                }
                hasPrefetch && line.startsWith(PREFETCH) -> {
                    out.append("#EXTINF:").append(typical.second).append(",live\n")
                    out.append(line.removePrefix(PREFETCH).trim()).append('\n')
                }
                shiftClock && line.startsWith(PROGRAM_DATE_TIME) -> {
                    val shifted = shiftIsoTimestamp(line.removePrefix(PROGRAM_DATE_TIME).trim(), clockSkewMs)
                    if (shifted != null) {
                        out.append(PROGRAM_DATE_TIME).append(shifted).append('\n')
                        changed = true
                    } else {
                        out.append(line).append('\n')
                    }
                }
                else -> out.append(line).append('\n')
            }
        }
        return if (changed) out.toString() else playlist
    }

    /** Shifts an ISO-8601 UTC timestamp (`yyyy-MM-dd'T'HH:mm:ss[.SSS]Z`) by [deltaMs]. */
    internal fun shiftIsoTimestamp(raw: String, deltaMs: Long): String? {
        if (!raw.endsWith("Z")) return null
        val noZ = raw.dropLast(1)
        val dot = noZ.indexOf('.')
        val base = if (dot >= 0) noZ.substring(0, dot) else noZ
        val fracMs = if (dot >= 0) noZ.substring(dot + 1).take(3).padEnd(3, '0').toIntOrNull() ?: return null else 0
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }
        val baseMs = runCatching { fmt.parse(base)?.time }.getOrNull() ?: return null
        val shifted = baseMs + fracMs + deltaMs
        val sec = Math.floorDiv(shifted, 1000L) * 1000L
        val ms = Math.floorMod(shifted, 1000L)
        return String.format(java.util.Locale.US, "%s.%03dZ", fmt.format(java.util.Date(sec)), ms)
    }

    /** Parses playlists as usual, after [rewrite] with a session-pinned [clockSkewMs]. */
    private class Factory(private val lowLatency: Boolean, private val clockSkewMs: Long, private val audioOnly: Boolean) : HlsPlaylistParserFactory {
        private val default = DefaultHlsPlaylistParserFactory()

        override fun createPlaylistParser(): ParsingLoadable.Parser<HlsPlaylist> = wrap(default.createPlaylistParser())

        override fun createPlaylistParser(
            multivariantPlaylist: HlsMultivariantPlaylist,
            previousMediaPlaylist: HlsMediaPlaylist?,
        ): ParsingLoadable.Parser<HlsPlaylist> = wrap(default.createPlaylistParser(multivariantPlaylist, previousMediaPlaylist))

        private fun wrap(inner: ParsingLoadable.Parser<HlsPlaylist>) = ParsingLoadable.Parser { uri: Uri, input: InputStream ->
            val text = input.readBytes().toString(Charsets.UTF_8).let { if (audioOnly) soundOnly(it) else it }
            inner.parse(uri, ByteArrayInputStream(rewrite(text, clockSkewMs = clockSkewMs, lowLatency = lowLatency).toByteArray(Charsets.UTF_8)))
        }
    }

    /**
     * Builds media sources the usual way, except:
     * - Items tagged [PlayTag.lowLatency] get an HLS source that reads prefetch segments, trims
     *   oversized target durations, and compensates for TV clock skew.
     * - Items tagged [PlayTag.audioOnly] get just the sound (see [soundOnly]).
     * - Other live streams compensate for TV clock skew too, and can change quality at any time.
     */
    class SourceFactory(private val dataSource: DataSource.Factory) : MediaSource.Factory {
        private val default = DefaultMediaSourceFactory(dataSource)
        private var drmProvider: DrmSessionManagerProvider? = null
        private var errorPolicy: LoadErrorHandlingPolicy? = null

        override fun setDrmSessionManagerProvider(drmSessionManagerProvider: DrmSessionManagerProvider): MediaSource.Factory {
            drmProvider = drmSessionManagerProvider
            default.setDrmSessionManagerProvider(drmSessionManagerProvider)
            return this
        }

        override fun setLoadErrorHandlingPolicy(loadErrorHandlingPolicy: LoadErrorHandlingPolicy): MediaSource.Factory {
            errorPolicy = loadErrorHandlingPolicy
            default.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
            return this
        }

        override fun getSupportedTypes(): IntArray = default.supportedTypes

        override fun createMediaSource(mediaItem: MediaItem): MediaSource {
            val local = mediaItem.localConfiguration
            val isHls = local != null && local.mimeType == MimeTypes.APPLICATION_M3U8
            val tag = local?.tag as? PlayTag
            val lowLatency = isHls && tag?.lowLatency == true
            // Pin the clock skew once per MediaSource so playlist timestamps never jitter mid-stream.
            val skew = com.diriktv.sidekick.data.KickApi.serverClockSkewMs
            val live = mediaItem.liveConfiguration.targetOffsetMs != androidx.media3.common.C.TIME_UNSET
            val audioOnly = tag?.audioOnly == true
            if (!isHls || (!live && !audioOnly && skew == 0L)) return default.createMediaSource(mediaItem)
            return HlsMediaSource.Factory(dataSource)
                .setPlaylistParserFactory(Factory(lowLatency = lowLatency, clockSkewMs = skew, audioOnly = audioOnly))
                .apply {
                    drmProvider?.let { setDrmSessionManagerProvider(it) }
                    errorPolicy?.let { setLoadErrorHandlingPolicy(it) }
                }
                .createMediaSource(mediaItem)
        }
    }
}
