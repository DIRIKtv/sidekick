package com.diriktv.sidekick.data

import com.diriktv.sidekick.data.ConnectionResults.Api
import com.diriktv.sidekick.data.ConnectionResults.Names
import com.diriktv.sidekick.data.ConnectionResults.Quality
import com.diriktv.sidekick.data.ConnectionResults.Video
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionVerdictTest {
    /** What Kick offers for a typical 1080p60 stream. */
    private val qualities = listOf(Quality(1080, 6_900_000), Quality(720, 3_423_000), Quality(480, 1_428_000), Quality(360, 630_000), Quality(160, 230_000))
    private fun speed(mbps: Double) = Video.Measured((mbps * 1e6).toLong(), qualities)
    private fun verdict(
        network: Boolean = true, internet: Boolean = network, names: Names = Names.FOUND, api: Api = Api.OK,
        video: Video = speed(40.0), chat: Boolean = true, website: Long? = 30_000_000,
    ) = connectionVerdict(ConnectionResults(network, internet, names, api, video, chat, website))

    @Test fun `all good`() {
        val v = verdict()
        assertEquals("Your connection looks good, fast enough for 1080p.", v.title.english())
        assertTrue(v.good)
        assertTrue(v.advice.english().contains("40 Mbps"))
        assertFalse(v.suggestsDns)
    }

    @Test fun `no network at all`() = assertEquals("Your TV isn't connected to the internet.", verdict(network = false).title.english())

    @Test fun `a slow video server names a quality that fits`() {
        val v = verdict(video = speed(2.5))
        assertEquals("Your internet is fine, but Kick's video server is slow from here.", v.title.english())
        assertEquals("Try 480p. Video arrives at 2.5 Mbps, and 1080p needs about 10 Mbps.", v.advice.english())
        assertFalse(v.good)
    }

    @Test fun `slow everywhere is not blamed on Kick, nor is an untested connection`() {
        assertEquals("Your internet connection is slow right now.", verdict(video = speed(2.5), website = 3_000_000).title.english())
        assertEquals("Video from Kick is arriving slowly.", verdict(video = speed(2.5), website = null).title.english())
    }

    @Test fun `too slow for anything`() = assertTrue(verdict(video = speed(0.2)).advice.english().contains("even for the lowest quality"))

    @Test fun `everything failing depends on whether the internet itself works`() {
        fun dead(internet: Boolean, names: Names) = verdict(internet = internet, names = names, api = Api.UNREACHABLE, video = Video.Untested, chat = false)
        assertEquals("Your TV is on your network, but the internet isn't reaching it.", dead(false, Names.NONE_FOUND).title.english())
        assertEquals("Your internet works, but your DNS server can't find Kick.", dead(true, Names.NONE_FOUND).title.english())
        assertTrue(dead(true, Names.NONE_FOUND).suggestsDns)
        assertEquals("Your internet works, but none of Kick's servers can be reached from here.", dead(true, Names.FOUND).title.english())
    }

    @Test fun `a check Android couldn't make doesn't matter when Kick answers`() = assertTrue(verdict(internet = false).good)

    @Test fun `missing names point at DNS, whichever they are`() {
        for (v in listOf(verdict(names = Names.SOME_MISSING, chat = false), verdict(video = Video.NameNotFound))) {
            assertTrue(v.suggestsDns)
            assertEquals("Try another DNS server in Settings → Playback.", v.advice.english())
        }
    }

    @Test fun `trouble at Kick's end is not the viewer's to fix`() {
        assertEquals("Your internet is fine, but Kick is turning this TV away for now.", verdict(api = Api.TURNED_AWAY, video = Video.Untested).title.english())
        assertEquals("Your internet is fine, but Kick is having trouble.", verdict(api = Api.TROUBLE, video = Video.Untested).title.english())
    }

    @Test fun `parts of Kick not answering`() {
        assertEquals("Your internet is fine, but Kick's video server isn't answering.", verdict(video = Video.Unreachable).title.english())
        assertEquals("Your internet works, but Kick's website isn't answering.", verdict(api = Api.UNREACHABLE, video = Video.Untested).title.english())
        assertEquals("Video is fine, but the chat server isn't answering.", verdict(chat = false).title.english())
    }

    @Test fun `slow video matters more than chat`() = assertTrue(verdict(video = speed(2.5), chat = false).title.english().contains("video server is slow"))

    @Test fun `suggesting DNS and the button for it go together`() {
        for (names in Names.entries) for (api in Api.entries) for (chat in listOf(true, false)) for (internet in listOf(true, false))
            for (video in listOf(Video.Untested, Video.NameNotFound, Video.Unreachable, speed(1.0), speed(50.0))) {
                val v = verdict(internet = internet, names = names, api = api, video = video, chat = chat)
                assertEquals(v.toString(), v.suggestsDns, v.advice.english().contains("DNS server in Settings"))
                assertTrue(v.toString(), v.title.english().endsWith(".") && v.advice.english().endsWith("."))
            }
    }

    @Test fun `reads the qualities and segments out of Kick's playlists`() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=6899769,RESOLUTION=1920x1080,CODECS="avc1.64002A,mp4a.40.2",VIDEO="chunked",FRAME-RATE=60.000
            https://video.example/v1/playlist/a.m3u8
            #EXT-X-MEDIA:TYPE=VIDEO,GROUP-ID="480p30",NAME="480p"
            #EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=1,BANDWIDTH=1427999,RESOLUTION=852x480
            low/b.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=160000,CODECS="mp4a.40.2"
            https://video.example/v1/playlist/sound.m3u8
        """.trimIndent()
        assertEquals(listOf(
            HlsText.Variant(1080, 6_899_769, "https://video.example/v1/playlist/a.m3u8"),
            HlsText.Variant(480, 1_427_999, "https://video.example/api/low/b.m3u8"),
        ), HlsText.variants("https://video.example/api/master.m3u8", master))
        val media = "#EXTM3U\n#EXTINF:2.000,live\nhttps://seg.example/1.ts\n#EXTINF:2.000,live\n2.ts\n#EXT-X-PREFETCH:https://seg.example/3.ts\n"
        assertEquals(listOf("https://seg.example/1.ts", "https://video.example/2.ts"), HlsText.segments("https://video.example/m.m3u8", media))
    }
}
