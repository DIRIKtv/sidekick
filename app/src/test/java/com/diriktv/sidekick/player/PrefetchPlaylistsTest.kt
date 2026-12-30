package com.diriktv.sidekick.player

import androidx.media3.common.C
import com.diriktv.sidekick.data.KickApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PrefetchPlaylistsTest {
    // Trimmed from a real Kick (IVS) live media playlist.
    private val live = """
        #EXTM3U
        #EXT-X-VERSION:3
        #EXT-X-TARGETDURATION:6
        #EXT-X-MEDIA-SEQUENCE:3474
        #EXT-X-PROGRAM-DATE-TIME:2026-11-12T15:25:47.234Z
        #EXTINF:2.000,live
        https://example.live-video.net/v1/segment/a.ts
        #EXT-X-PROGRAM-DATE-TIME:2026-11-12T15:25:49.234Z
        #EXTINF:1.968,live
        https://example.live-video.net/v1/segment/b.ts
        #EXT-X-PREFETCH:https://example.live-video.net/v1/segment/c.ts
        #EXT-X-PREFETCH:https://example.live-video.net/v1/segment/d.ts
    """.trimIndent()

    @Test
    fun prefetchHintsBecomeSegmentsAndTargetDurationMatchesCadence() {
        val out = PrefetchPlaylists.rewrite(live).lines()
        assertFalse(out.any { it.startsWith("#EXT-X-PREFETCH") })
        // IVS declares TARGETDURATION:6 even though segments are 2s; trim to 2s so reloads don't stall.
        assertTrue(out.contains("#EXT-X-TARGETDURATION:2"))
        val c = out.indexOf("https://example.live-video.net/v1/segment/c.ts")
        val d = out.indexOf("https://example.live-video.net/v1/segment/d.ts")
        assertEquals("#EXTINF:1.968,live", out[c - 1])
        assertEquals("#EXTINF:1.968,live", out[d - 1])
        assertEquals(4, out.count { it.startsWith("#EXTINF") })
    }

    @Test
    fun outlierLastSegmentDoesNotInflatePrefetchDuration() {
        val withOutlier = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXTINF:2.000,live
            s1.ts
            #EXTINF:2.000,live
            s2.ts
            #EXTINF:2.885,live
            s3.ts
            #EXT-X-PREFETCH:p1.ts
            #EXT-X-PREFETCH:p2.ts
        """.trimIndent()
        val out = PrefetchPlaylists.rewrite(withOutlier).lines()
        assertTrue(out.contains("#EXT-X-TARGETDURATION:2"))
        val p1 = out.indexOf("p1.ts")
        assertEquals("#EXTINF:2.000,live", out[p1 - 1])
    }

    @Test
    fun clockSkewShiftsProgramDateTimeInBothDirections() {
        // TV clock 90 seconds fast (+90_000ms) -> playlist timestamps shift +90s to match TV clock.
        val fast = PrefetchPlaylists.rewrite(live, clockSkewMs = 90_000L).lines()
        assertTrue(fast.contains("#EXT-X-PROGRAM-DATE-TIME:2026-11-12T15:27:17.234Z"))

        // TV clock 75 seconds slow (-75_000ms) -> playlist timestamps shift -75s.
        val slow = PrefetchPlaylists.rewrite(live, clockSkewMs = -75_000L).lines()
        assertTrue(slow.contains("#EXT-X-PROGRAM-DATE-TIME:2026-11-12T15:24:32.234Z"))

        // Normal-latency mode still applies clock skew without rewriting prefetch or target duration.
        val normal = PrefetchPlaylists.rewrite(live, clockSkewMs = 60_000L, lowLatency = false).lines()
        assertTrue(normal.contains("#EXT-X-TARGETDURATION:6"))
        assertTrue(normal.any { it.startsWith("#EXT-X-PREFETCH:") })
        assertTrue(normal.contains("#EXT-X-PROGRAM-DATE-TIME:2026-11-12T15:26:47.234Z"))
    }

    @Test
    fun vodPlaylistsAreUntouched() {
        val vod = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:4.0,\nseg1.ts\n#EXT-X-ENDLIST\n"
        assertSame(vod, PrefetchPlaylists.rewrite(vod))
        assertSame(vod, PrefetchPlaylists.rewrite(vod, clockSkewMs = 60_000L))
    }

    @Test
    fun liveConfigCapsMaxOffsetForBothModes() {
        val low = PlayerFactory.liveConfig(lowLatency = true)
        assertEquals(PlayerFactory.LOW_LATENCY_TARGET_MS, low.targetOffsetMs)
        assertEquals(PlayerFactory.LOW_LATENCY_MIN_OFFSET_MS, low.minOffsetMs)
        assertEquals(PlayerFactory.LOW_LATENCY_MAX_OFFSET_MS, low.maxOffsetMs)
        assertTrue(low.maxOffsetMs in 1L..10_000L)
        assertTrue(low.maxPlaybackSpeed >= 1.08f)

        val normal = PlayerFactory.liveConfig(lowLatency = false)
        assertTrue(normal.maxOffsetMs != C.TIME_UNSET && normal.maxOffsetMs <= 25_000L)
    }

    @Test
    fun driftActionRecoversStalledLowLatencyStreamsWithoutInterruptingManualRewind() {
        // Normal low-latency offset -> no jump.
        assertEquals(PlayerFactory.DriftAction.NONE,
            PlayerFactory.driftAction(4_000L, 3_000L, lowLatency = true, userRewound = false))
        // Moderate drift (15s) with healthy target -> seek to live edge.
        assertEquals(PlayerFactory.DriftAction.SEEK_LIVE,
            PlayerFactory.driftAction(15_000L, 3_000L, lowLatency = true, userRewound = false))
        // Moderate drift with ratcheted HlsMediaSource target (14s) -> reload source fresh.
        assertEquals(PlayerFactory.DriftAction.RELOAD_LIVE,
            PlayerFactory.driftAction(15_000L, 14_000L, lowLatency = true, userRewound = false))
        // Huge drift (over a minute behind) -> reload source fresh.
        assertEquals(PlayerFactory.DriftAction.RELOAD_LIVE,
            PlayerFactory.driftAction(70_000L, 3_000L, lowLatency = true, userRewound = false))
        // User intentionally rewound or low-latency is off -> never jump.
        assertEquals(PlayerFactory.DriftAction.NONE,
            PlayerFactory.driftAction(70_000L, 3_000L, lowLatency = true, userRewound = true))
        assertEquals(PlayerFactory.DriftAction.NONE,
            PlayerFactory.driftAction(70_000L, 3_000L, lowLatency = false, userRewound = false))
    }

    @Test
    fun clockSkewThresholdIgnoresSmallJitterAndCatchesLargeDrift() {
        val server = 1_797_635_800_000L
        assertEquals(0L, KickApi.computeClockSkew(server, server + 1_500L))
        assertEquals(0L, KickApi.computeClockSkew(server, server - 2_900L))
        assertEquals(75_000L, KickApi.computeClockSkew(server, server + 75_000L))
        assertEquals(-90_000L, KickApi.computeClockSkew(server, server - 90_000L))
    }

    @Test
    fun livePlaylistsSaySegmentsAreIndependent() {
        // Without it ExoPlayer won't change quality while less than a segment is buffered.
        for (low in listOf(true, false)) {
            val out = PrefetchPlaylists.rewrite(live, lowLatency = low).lines()
            assertEquals("#EXTM3U", out[0])
            assertEquals("#EXT-X-INDEPENDENT-SEGMENTS", out[1])
            assertEquals(1, out.count { it == "#EXT-X-INDEPENDENT-SEGMENTS" })
        }
        // Normal latency changes nothing else.
        assertEquals(live, PrefetchPlaylists.rewrite(live, lowLatency = false).replace("#EXT-X-INDEPENDENT-SEGMENTS\n", "").trimEnd())
        val near = live.replace(Regex("#EXT-X-PREFETCH.*\n?"), "#EXT-X-NET-LIVE-VIDEO-LIVE-SEQUENCE:3474\n")
        assertTrue(PrefetchPlaylists.rewrite(near, lowLatency = false).contains("#EXT-X-INDEPENDENT-SEGMENTS"))
        // A finished recording, or one from somewhere else, is left alone.
        for (other in listOf(near + "#EXT-X-ENDLIST", "#EXTM3U\n#EXTINF:2.000,\na.ts\n")) {
            assertSame(other, PrefetchPlaylists.rewrite(other, lowLatency = false))
        }
    }

    // Trimmed from a real Kick (IVS) live master playlist, asked for with its sound-only version.
    private val master = """
        #EXTM3U
        #EXT-X-SESSION-DATA:DATA-ID="NODE",VALUE="video-edge"
        #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="720p60",NAME="720p60",AUTOSELECT=YES,DEFAULT=YES
        #EXT-X-STREAM-INF:BANDWIDTH=3422999,RESOLUTION=1280x720,CODECS="avc1.4D401F,mp4a.40.2",VIDEO="720p60",FRAME-RATE=60.000
        https://example.live-video.net/v1/playlist/720.m3u8
        #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="audio_only",NAME="audio_only",AUTOSELECT=NO,DEFAULT=NO
        #EXT-X-STREAM-INF:BANDWIDTH=160000,CODECS="mp4a.40.2",VIDEO="audio_only"
        https://example.live-video.net/v1/playlist/audio.m3u8
        #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="160p30",NAME="160p",AUTOSELECT=YES,DEFAULT=YES
        #EXT-X-STREAM-INF:BANDWIDTH=230000,RESOLUTION=284x160,CODECS="avc1.4D401F,mp4a.40.2",VIDEO="160p30",FRAME-RATE=30.000
        https://example.live-video.net/v1/playlist/160.m3u8
    """.trimIndent()

    @Test
    fun audioOnlyLeavesJustTheSound() {
        val out = PrefetchPlaylists.soundOnly(master).lines()
        assertEquals("#EXTM3U", out.first())
        assertEquals(listOf("https://example.live-video.net/v1/playlist/audio.m3u8"), out.filter { it.startsWith("https") })
        assertEquals(1, out.count { it.startsWith("#EXT-X-STREAM-INF") })
    }

    @Test
    fun recordingsKeepTheirSmallestVersion() {
        val out = PrefetchPlaylists.soundOnly(master.replace("BANDWIDTH=160000,", "AVERAGE-BANDWIDTH=1,BANDWIDTH=900000,").replace("audio_only", "360p30")).lines()
        assertEquals(listOf("https://example.live-video.net/v1/playlist/160.m3u8"), out.filter { it.startsWith("https") })
    }

    @Test
    fun segmentListsHaveNothingToTakeOut() = assertSame(live, PrefetchPlaylists.soundOnly(live))

    @Test
    fun soundOnlyVersionIsAskedForNextToWhatTheAddressAlreadyHas() {
        assertEquals("https://a.b/c.m3u8?token=x&allow_audio_only=true", PrefetchPlaylists.withAudioOnly("https://a.b/c.m3u8?token=x"))
        assertEquals("https://a.b/c.m3u8?allow_audio_only=true", PrefetchPlaylists.withAudioOnly("https://a.b/c.m3u8"))
    }
}
