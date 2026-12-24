package com.diriktv.sidekick.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DropsTest {
    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("kick/$name")!!.bufferedReader().readText()

    @Test
    fun parsesRealCampaignsFixture() {
        val list = KickParse.dropCampaigns(fixture("drops_campaigns.json"))
        assertEquals(3, list.size)

        val active = list.filter { it.isActive }
        assertEquals(2, active.size)

        // Category-wide campaign (empty channelSlugs matches any live stream in that category).
        val sunset = list.first { it.name == "Sunset Drop" }
        assertTrue(sunset.channelSlugs.isEmpty())
        assertTrue(sunset.categoryId > 0)
        assertTrue(sunset.matchesChannel("anyone", sunset.categoryId))
        assertFalse(sunset.matchesChannel("anyone", sunset.categoryId + 1))
        val r0 = sunset.rewards.first()
        assertTrue(r0.imageUrl!!.startsWith(KickParse.DROPS_CDN))

        // Channel-restricted campaign matches only participating slugs (case-insensitive).
        val fortnite = list.first { it.name.contains("Fortnite") }
        assertTrue(fortnite.channelSlugs.isNotEmpty())
        assertTrue(fortnite.matchesChannel(fortnite.channelSlugs.first().uppercase(), 0))
        assertFalse(fortnite.matchesChannel("not-participating-slug", fortnite.categoryId))
        // Rewards sorted by required watch minutes ascending.
        assertEquals(fortnite.rewards.sortedBy { it.requiredMinutes }, fortnite.rewards)

        // Expired campaign does not match live channels.
        val expired = list.first { !it.isActive }
        assertFalse(expired.matchesChannel("valorant", expired.categoryId))
    }

    @Test
    fun parsesRealDropLivestreamsFixture() {
        val streams = KickParse.dropLivestreams(fixture("drops_livestreams.json"))
        assertTrue(streams.isNotEmpty())
        streams.forEach { s ->
            assertTrue(s.slug.isNotEmpty())
            assertTrue(s.username.isNotEmpty())
            assertTrue(s.viewers > 0)
            assertNotNull(s.thumbnail)
        }
    }

    @Test
    fun mergesKickProgressUnitsAndClaimState() {
        val campaigns = KickParse.dropCampaigns(fixture("drops_campaigns.json"))
        val fortnite = campaigns.first { it.name.contains("Fortnite") }
        val rSmall = fortnite.rewards[0] // 120m or smallest
        val rBig = fortnite.rewards.last()

        val progressJson = """
            {
              "data": [
                {
                  "id": "${fortnite.id}",
                  "status": "in_progress",
                  "progress_units": ${rSmall.requiredMinutes},
                  "user_app_connected": true,
                  "rewards": [
                    { "id": "${rSmall.id}", "progress": 1.0, "claimed": false },
                    { "id": "${rBig.id}", "progress": 0.33, "claimed": false }
                  ]
                }
              ],
              "message": "Success"
            }
        """.trimIndent()

        val merged = KickParse.mergeDropProgress(campaigns, progressJson)
        val updated = merged.first { it.id == fortnite.id }
        assertEquals(rSmall.requiredMinutes, updated.progressMinutes)
        assertEquals(true, updated.accountConnected)
        assertEquals(1, updated.claimableCount)

        val uSmall = updated.rewards.first { it.id == rSmall.id }
        assertTrue(uSmall.readyToClaim)
        assertEquals(100, uSmall.percent)
        assertEquals(0, uSmall.remainingMinutes)

        val uBig = updated.rewards.first { it.id == rBig.id }
        assertFalse(uBig.readyToClaim)
        assertEquals(rSmall.requiredMinutes, uBig.watchedMinutes)
    }

    @Test
    fun claimedRewardsAreNotMarkedReadyToClaim() {
        val r = DropReward("r1", "Skin", null, requiredMinutes = 120, watchedMinutes = 120, progress = 1.0, claimed = true)
        assertFalse(r.readyToClaim)
        assertEquals(100, r.percent)
        val c = DropCampaign("c1", "Camp", "active", 1, "Rust", rewards = listOf(r), progressMinutes = 120)
        assertTrue(c.allClaimed)
        assertEquals(0, c.claimableCount)
    }

    @Test
    fun watchEventIntervalClampsAndFallsBackSafely() {
        assertEquals(120_000L, KickParse.watchEventIntervalMs("""{"events":{"tracking.user.watch.livestream":{"interval":120}}}"""))
        assertEquals(30_000L, KickParse.watchEventIntervalMs("""{"events":{"tracking.user.watch.livestream":{"interval":5}}}"""))
        assertEquals(300_000L, KickParse.watchEventIntervalMs("""{"events":{"tracking.user.watch.livestream":{"interval":999}}}"""))
        assertEquals(120_000L, KickParse.watchEventIntervalMs("""{}"""))
        assertEquals(120_000L, KickParse.watchEventIntervalMs("not-json"))
    }

    @Test
    fun watchTrackerFramesMatchKickViewerProtocol() {
        val handshake = JSONObject(WatchTracker.handshakeFrame(28453599))
        assertEquals("channel_handshake", handshake.getString("type"))
        assertEquals(28453599, handshake.getJSONObject("data").getJSONObject("message").getInt("channelId"))

        val ping = JSONObject(WatchTracker.pingFrame())
        assertEquals("ping", ping.getString("type"))

        val watch = JSONObject(WatchTracker.watchEventFrame(28453599, 144498037, "vod-uuid-1"))
        assertEquals("user_event", watch.getString("type"))
        val msg = watch.getJSONObject("data").getJSONObject("message")
        assertEquals("tracking.user.watch.livestream", msg.getString("name"))
        assertEquals(28453599, msg.getInt("channel_id"))
        assertEquals(144498037, msg.getInt("livestream_id"))
        assertEquals("vod-uuid-1", msg.getString("vod_id"))

        val watchNoVod = JSONObject(WatchTracker.watchEventFrame(28453599, 144498037))
        assertFalse(watchNoVod.getJSONObject("data").getJSONObject("message").has("vod_id"))

        val disc = JSONObject(WatchTracker.disconnectFrame(28453599))
        assertEquals("channel_disconnect", disc.getString("type"))
        assertEquals(28453599, disc.getJSONObject("data").getJSONObject("message").getInt("channelId"))
    }

    @Test
    fun formatsMinutesCleanly() {
        assertEquals("30m", DropCampaign.formatMinutes(30).english())
        assertEquals("1h", DropCampaign.formatMinutes(60).english())
        assertEquals("2h 30m", DropCampaign.formatMinutes(150).english())
        assertEquals("0m", DropCampaign.formatMinutes(-5).english())
    }

    @Test
    fun channelParserExtractsLiveStreamAndCategoryIds() {
        val json = """
            {
              "id": 28453599,
              "user_id": 123,
              "slug": "tester",
              "user": { "username": "Tester" },
              "livestream": {
                "id": 144498037,
                "is_live": true,
                "session_title": "Drops enabled!",
                "viewer_count": 500,
                "vod_id": "abc-123",
                "categories": [{ "id": 64, "name": "VALORANT" }]
              }
            }
        """.trimIndent()
        val ch = KickParse.channel(json)
        assertEquals(28453599, ch.id)
        assertEquals(144498037, ch.liveStreamId)
        assertEquals(64, ch.liveCategoryId)
        assertEquals("abc-123", ch.liveVodId)
    }
}
