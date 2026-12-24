package com.diriktv.sidekick.data

import io.sentry.Breadcrumb
import io.sentry.JsonSerializer
import io.sentry.SentryEvent
import io.sentry.SentryLevel
import io.sentry.SentryOptions
import io.sentry.protocol.Device
import io.sentry.protocol.Mechanism
import io.sentry.protocol.Request
import io.sentry.protocol.SentryException
import io.sentry.protocol.SentryStackFrame
import io.sentry.protocol.SentryStackTrace
import io.sentry.protocol.SentryThread
import io.sentry.protocol.User
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringWriter
import java.util.Date

class ProblemReportsTest {
    private fun scrub(s: String) = ProblemReports.scrub(s)
    private fun JSONObject.fields() = keys().asSequence().toSet()

    @Test
    fun webAddressesAreRemoved() {
        assertEquals("Unable to connect to [url]", scrub("Unable to connect to https://fa723.us-west-2.playback.live-video.net/api/video/v1/x.m3u8?token=eyJhbGciOi.eyJzdWIi.c2ln"))
        assertEquals("closed: [url] after 3 tries", scrub("closed: wss://ws-us2.pusher.com/app/32cbd69e4b950bf97679?protocol=7 after 3 tries"))
        assertEquals("Failed at [url]", scrub("Failed at HTTPS://KICK.COM/some_streamer"))
        assertEquals("no scheme for [url]", scrub("no scheme for kick.com/some_streamer"))
        assertEquals("from [url]", scrub("from %68ttps%3A%2F%2Fkick.com%2Fsome_streamer"))
        assertEquals("GET [path] failed", scrub("GET /api/v2/channels/some_streamer/livestream failed"))
        assertEquals("open failed: [path] ENOENT", scrub("open failed: /data/user/0/com.diriktv.sidekick/cache/some_streamer ENOENT"))
    }

    @Test
    fun ipAddressesAreRemoved() {
        assertEquals("failed to connect to [url] (port 443) from /[ip] (port 41234) after 10000ms",
            scrub("failed to connect to kick.com/104.18.2.3 (port 443) from /192.168.1.23 (port 41234) after 10000ms"))
        assertEquals("bind failed on [ip]", scrub("bind failed on 192.168.1.23:8793"))
        for (ip in listOf("2606:4700::6812:203", "fe80::1c2d:3e4f%wlan0", "2001:db8:0:1:2:3:4:5", "::1", "::ffff:192.168.1.23")) {
            val out = scrub("no route to $ip today")
            assertFalse(out, Regex("192|2606|fe80|db8|6812|::1").containsMatchIn(out))
        }
    }

    @Test
    fun secretsAreRemoved() {
        for (s in listOf(
            "Unexpected char 0x0a in Authorization value: Bearer 123456|AbCdEf",
            "session_token=123456%7CAbCdEfGh1 rejected",
            "bad header Bearer 123456|AbCdEf",
            "Cookie: kick_session=AbCdEf123456",
            "token 123456|AbCdEfGhIjKlMnOpQrStUv",
            "jwt eyJhbGciOiJI.AbCdEfGh.123456",
        )) scrub(s).let { assertFalse(it, it.contains("123456") || it.contains("AbCdEf")) }
        assertEquals("mail [email]", scrub("mail someone@example.com"))
    }

    @Test
    fun whatAParserWasReadingIsRemoved() {
        assertEquals("Value [text] of type java.lang.String cannot be converted to JSONObject",
            scrub("Value hello from chat of type java.lang.String cannot be converted to JSONObject"))
        // So long that the end, which would say it was a value, is never looked at.
        assertEquals("Value [text]", scrub("Value " + "chat message ".repeat(1000) + "of type java.lang.String cannot be converted"))
        assertEquals("Unterminated object at character 12 of [text]", scrub("Unterminated object at character 12 of {content: my\nchat message"))
        assertEquals("For input string: [text]", scrub("For input string: \"he said \"hi\" to me\""))
        assertEquals("Expected [text]", scrub("Expected \"cut off chat mess"))
        assertEquals(300, scrub("x ".repeat(1000)).length)
    }

    /** The message is there to help find the bug, so ordinary ones have to survive. */
    @Test
    fun ordinaryMessagesStay() {
        for (s in listOf(
            "Attempt to invoke virtual method 'int java.lang.String.length()' on a null object reference",
            "Index 5 out of bounds for length 3",
            "Unable to start activity ComponentInfo{com.diriktv.sidekick/com.diriktv.sidekick.player.PlayerActivity}",
            "No virtual method setQuality(I)V in class Landroidx/media3/common/Player; or its super classes",
            "Only the original thread that created a view hierarchy can touch its views.",
            "android.app.ForegroundServiceDidNotStartInTimeException",
            "Response code: 403",
            "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED",
        )) assertEquals(s, scrub(s))
    }

    /** An event stuffed with everything Sentry could add comes out with the listed fields only. */
    @Test
    fun onlyListedFieldsAreSent() {
        val mapId = "ed591c819f6bff19a92a844fd913b03355f33b0aa3e32b6baf81196b37c6320a"
        val frame = SentryStackFrame().apply {
            module = "com.diriktv.sidekick.a"; function = "b"; filename = "r8-map-id-$mapId"; lineno = 12
            vars = mapOf("slug" to "SECRET"); `package` = "/data/app/SECRET/base.apk"; contextLine = "SECRET"
        }
        val event = SentryEvent(Date(1_000)).apply {
            level = SentryLevel.FATAL
            release = "com.diriktv.sidekick@1.12.0+11200"
            serverName = "SECRET"
            transaction = "SECRET"
            logger = "SECRET"
            user = User().apply { id = "SECRET"; username = "SECRET"; ipAddress = "{{auto}}" }
            request = Request().apply { url = "https://kick.com/SECRET" }
            breadcrumbs = mutableListOf(Breadcrumb("SECRET"))
            unknown = mutableMapOf("new_field" to "SECRET")
            setExtra("extra", "SECRET")
            setTag("installerStore", "SECRET")
            setTag("mode", "LIVE")
            setModule("SECRET", "1")
            contexts.setDevice(Device().apply { id = "SECRET"; name = "SECRET"; locale = "SECRET"; model = "SECRET" })
            contexts.put("another", "SECRET")
            exceptions = listOf(SentryException().apply {
                type = "IOException"; module = "java.io"; value = "https://kick.com/SECRET"
                mechanism = Mechanism().apply { type = "UncaughtExceptionHandler"; isHandled = false; data = mapOf("x" to "SECRET") }
                stacktrace = SentryStackTrace(listOf(frame)).apply { registers = mapOf("r0" to "SECRET") }
            })
            threads = listOf(
                SentryThread().apply { id = 1; name = "main"; isMain = true },
                SentryThread().apply { id = 2; name = "OkHttp https://SECRET/..."; stacktrace = SentryStackTrace(listOf(frame)) },
            )
        }
        val out = ProblemReports.strip(event)
        val json = StringWriter().also { JsonSerializer(SentryOptions()).serialize(out, it) }.toString()
        assertFalse(json, json.contains("SECRET"))

        val o = JSONObject(json)
        val allowed = setOf("event_id", "timestamp", "level", "platform", "release", "exception", "threads", "contexts", "tags", "user", "debug_meta")
        assertEquals(emptySet<String>(), o.fields() - allowed)
        assertEquals(event.eventId, out.eventId) // the crash handler waits for this very report to be saved
        assertEquals(setOf("device", "os"), o.getJSONObject("contexts").fields())
        assertEquals(setOf("mode"), o.getJSONObject("tags").fields())
        assertEquals("{\"ip_address\":\"0.0.0.0\"}", o.getJSONObject("user").toString())
        val sent = out.exceptions!!.single()
        assertEquals("[url]", sent.value)
        assertEquals(12, sent.stacktrace!!.frames!!.single().lineno)
        assertEquals(false, sent.mechanism!!.isHandled)
        assertEquals("main", out.threads!![0].name)
        assertNull(out.threads!![1].name)
        assertEquals(ProblemReports.mappingUuid("r8-map-id-$mapId"), out.debugMeta!!.images!!.single().uuid)
    }

    @Test
    fun mappingIsNamedOnlyByReleaseBuilds() {
        assertNull(ProblemReports.mappingUuid("PlayerActivity.kt"))
        assertNull(ProblemReports.mappingUuid(null))
        assertEquals(java.util.UUID.nameUUIDFromBytes("ab12".toByteArray()).toString(), ProblemReports.mappingUuid("r8-map-id-AB12"))
    }

    @Test
    fun repeatedStallsAreReportedAFewTimes() {
        val limit = ReportLimit(max = 2, hits = 3, windowMs = 100)
        assertEquals(listOf(false, false, true), listOf(0L, 10, 20).map(limit::allow))
        // Counting starts over, and stalls far apart don't add up.
        assertEquals(listOf(false, false, false, false), listOf(30L, 40, 200, 210).map(limit::allow))
        assertTrue(limit.allow(220))
        assertFalse(listOf(230L, 231, 232, 233).any(limit::allow))
        val once = ReportLimit(max = 1)
        assertTrue(once.allow(0))
        assertFalse(once.allow(1_000_000))
    }

    @Test
    fun theSettingIsNeverInABackup() {
        assertFalse(Backup.included("problem_reports_since"))
        assertFalse(Backup.included("problem_reports_offered"))
        assertTrue(Backup.included("favorites"))
    }
}
