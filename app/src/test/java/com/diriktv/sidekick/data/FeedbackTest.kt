package com.diriktv.sidekick.data

import com.diriktv.sidekick.BuildConfig
import com.diriktv.sidekick.data.Feedback.Kind
import com.diriktv.sidekick.data.Feedback.Result
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedbackTest {
    private fun JSONObject.fields() = keys().asSequence().toSet()
    private fun JSONObject.texts() = fields().associateWith { getString(it) }
    private fun report(text: String = "Chat stops", kind: Kind = Kind.BUG, email: String? = null, crash: String? = null) =
        Feedback.Report(kind, text, email, crash)
    private fun envelope(r: Feedback.Report) = Feedback.envelope(r, "Sony", "BRAVIA 4K", "12")

    @Test
    fun envelopeHoldsExactlyWhatPrivacyMdLists() {
        val r = report("Chat stops \"working\" 📺\nafter an hour", email = "a@b.tv")
        val parts = envelope(r).split("\n")
        assertEquals("header, item header, item, end", 4, parts.size)
        assertEquals("", parts[3])
        assertEquals(setOf("event_id"), JSONObject(parts[0]).fields())
        val head = JSONObject(parts[1])
        assertEquals(setOf("type", "length"), head.fields())
        assertEquals("feedback", head.getString("type"))
        assertEquals(parts[2].toByteArray().size, head.getInt("length"))

        val item = JSONObject(parts[2])
        assertEquals(setOf("event_id", "timestamp", "platform", "release", "tags", "user", "contexts"), item.fields())
        assertTrue(Regex("[0-9a-f]{32}").matches(item.getString("event_id")))
        assertEquals(JSONObject(parts[0]).getString("event_id"), item.getString("event_id"))
        assertEquals(r.time.time / 1000, item.getLong("timestamp"))
        assertEquals("java", item.getString("platform"))
        assertEquals("${BuildConfig.APPLICATION_ID}@${BuildConfig.VERSION_NAME}+${BuildConfig.VERSION_CODE}", item.getString("release"))
        assertEquals("""{"feedback_type":"bug"}""", item.getJSONObject("tags").toString())
        assertEquals("""{"ip_address":"0.0.0.0"}""", item.getJSONObject("user").toString())
        val contexts = item.getJSONObject("contexts")
        assertEquals(setOf("feedback", "device", "os"), contexts.fields())
        contexts.getJSONObject("feedback").let {
            assertEquals(setOf("message", "contact_email"), it.fields())
            assertEquals("Chat stops \"working\" 📺\nafter an hour", it.getString("message"))
            assertEquals("a@b.tv", it.getString("contact_email"))
        }
        assertEquals(mapOf("manufacturer" to "Sony", "model" to "BRAVIA 4K"), contexts.getJSONObject("device").texts())
        assertEquals(mapOf("name" to "Android", "version" to "12"), contexts.getJSONObject("os").texts())
    }

    @Test
    fun suggestionWithoutAnEmail() {
        val item = JSONObject(envelope(report(kind = Kind.SUGGESTION)).split("\n")[2])
        assertEquals("suggestion", item.getJSONObject("tags").getString("feedback_type"))
        assertEquals(setOf("message"), item.getJSONObject("contexts").getJSONObject("feedback").fields())
    }

    @Test
    fun textIsCleanedAndLimited() {
        assertEquals("a\nb", Feedback.clean("  a\r\nb\u0000\u0007 \n"))
        assertEquals(Feedback.MAX_TEXT, Feedback.clean("x".repeat(9_000)).length)
        // Never half an emoji.
        assertEquals("x".repeat(Feedback.MAX_TEXT - 1), Feedback.clean("x".repeat(Feedback.MAX_TEXT - 1) + "📺"))
        assertEquals("(no description)", report("  \n ").message)
        val long = report("x".repeat(9_000), crash = "y".repeat(9_000)).message
        assertEquals(4_096, long.length)
        assertTrue(long.contains("\n\n--- Last crash ---\nyyy"))
    }

    @Test
    fun emails() {
        for (ok in listOf("a@b.tv", "first.last+tag@mail.example.co.uk")) assertTrue(ok, Feedback.validEmail(ok))
        for (bad in listOf("", "a", "a@b", "a b@c.tv", "a@b..tv", "@b.tv", "a@b.tv\nx", "a".repeat(100) + "@b.tv")) assertFalse(bad, Feedback.validEmail(bad))
    }

    private val crash = """
        Crashed 2026-12-20 21:04 on thread OkHttp https://kick.com/some_streamer
        java.lang.IllegalStateException: Bad answer from https://kick.com/some_streamer?token=abc
        from 192.168.1.23 for "secret words"
        ${"\t"}at a.b.c(r8-map-id-0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef:12)
        ${"\t"}at com.diriktv.sidekick.data.KickApi${'$'}fetch${'$'}1.invokeSuspend(r8-map-id-0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef:340)
        ${"\t"}at java.lang.reflect.Method.invoke(Native Method)
        ${"\t"}at android.app.ActivityThread.main(ActivityThread.java:8000)
        Caused by: java.net.UnknownHostException: Unable to resolve host "some_streamer.kick.com"
        ${"\t"}at java.net.InetAddress.getByName(Unknown Source:4)
        ${"\t"}... 12 more
    """.trimIndent() + "\n"

    @Test
    fun crashKeepsTheCodeAndLosesTheRest() {
        assertEquals("""
            Crashed 2026-12-20 21:04
            Mapping: r8-map-id-0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef
            java.lang.IllegalStateException: Bad answer from [url]
            from [ip] for [text]
             at a.b.c(SourceFile:12)
             at com.diriktv.sidekick.data.KickApi${'$'}fetch${'$'}1.invokeSuspend(SourceFile:340)
             at java.lang.reflect.Method.invoke(Native Method)
             at android.app.ActivityThread.main(ActivityThread.java:8000)
            Caused by: java.net.UnknownHostException: Unable to resolve host [text]
             at java.net.InetAddress.getByName(Unknown Source:4)
        """.trimIndent(), Feedback.crashDetails(crash))
    }

    @Test
    fun longCrashKeepsItsCause() {
        fun frames(n: Int) = (1..n).joinToString("") { "\tat com.example.Deep.call$it(Deep.kt:$it)\n" }
        val out = Feedback.crashDetails("Crashed 2026-12-20 21:04 on thread main\njava.lang.StackOverflowError\n${frames(900)}Caused by: a.b: x\n${frames(3)}")
        assertTrue(out, out.contains("call12(") && !out.contains("call13(") && out.contains("\nCaused by: a.b: x\n at com.example.Deep.call1("))
        assertTrue(out.length <= 1_900)
        // Not in the shape expected: cleaned as a whole.
        assertEquals("Crashed\nsee [url]", Feedback.crashDetails("?\nsee https://kick.com/x"))
        assertEquals("Crashed", Feedback.crashDetails(""))
    }

    @Test
    fun whereToSend() {
        val e = Feedback.Endpoint.of("https://abc123@o1.ingest.us.sentry.io/42")!!
        assertEquals("https://o1.ingest.us.sentry.io/api/42/envelope/", e.url.toString())
        assertEquals("Sentry sentry_version=7,sentry_client=sidekick/${BuildConfig.VERSION_NAME},sentry_key=abc123", e.auth)
        val own = Feedback.Endpoint.of("http://k:s@192.0.2.1:9000/some/path/7")!!
        assertEquals("http://192.0.2.1:9000/some/path/api/7/envelope/", own.url.toString())
        assertTrue(own.auth.endsWith(",sentry_key=k,sentry_secret=s"))
        // No DSN, or not one: the app then only offers GitHub.
        for (none in listOf("", "nonsense", "https://o1.ingest.sentry.io/42", "https://abc@o1.ingest.sentry.io/")) assertNull(none, Feedback.Endpoint.of(none))
    }

    @Test
    fun waitsAsLongAsAsked() {
        fun ms(code: Int, after: String? = null, limits: String? = null) = Feedback.retryAfterMs(code, after, limits)
        assertEquals(0, ms(200))
        assertEquals(120_000, ms(429, "120"))
        assertEquals(60_000, ms(429))
        assertEquals(60_000, ms(429, "Wed, 21 Oct 2026 07:28:00 GMT"))
        assertEquals(2_700_000, ms(429, "5", "60:error;feedback:organization, 2700::key"))
        assertEquals(60_000, ms(200, null, "60:feedback:key"))
        assertEquals(0, ms(200, null, "60:error;transaction:key"))
        assertEquals(30_000, ms(429, "30", "60:error:key"))
        assertEquals(24 * 60 * 60_000L, ms(429, "99999999"))
    }

    @Test
    fun fiveAnHour() {
        val limit = FeedbackLimit(max = 2, windowMs = 1_000)
        assertEquals(0, limit.waitMs(0))
        limit.record(0, sent = true, pauseMs = 0)
        limit.record(50, sent = false, pauseMs = 0) // failures don't count
        assertEquals(0, limit.waitMs(100))
        limit.record(100, sent = true, pauseMs = 0)
        assertEquals(800, limit.waitMs(200))
        assertEquals(0, limit.waitMs(1_000))
        limit.record(1_000, sent = false, pauseMs = 5_000)
        assertEquals(4_000, limit.waitMs(2_000))
    }

    /** A stand-in for Sentry that answers [code] and remembers the last request. */
    private class FakeSentry(var code: Int = 200, var headers: String = "") {
        var head = ""
        var body = ""
        val server = LocalHttp.Server("fake-sentry") { s ->
            val input = s.getInputStream()
            val h = StringBuilder()
            while (!h.endsWith("\r\n\r\n")) h.append(input.read().toChar())
            head = h.toString()
            val bytes = ByteArray(Regex("Content-Length: (\\d+)").find(head)!!.groupValues[1].toInt())
            java.io.DataInputStream(input).readFully(bytes)
            body = String(bytes)
            s.getOutputStream().write("HTTP/1.1 $code X\r\nContent-Length: 2\r\n${headers}Connection: close\r\n\r\n{}".toByteArray())
        }.also { check(it.start(listOf(0))) }
        val endpoint = Feedback.Endpoint.of("http://publickey@127.0.0.1:${server.port}/42")!!
    }

    @Test
    fun postsTheEnvelope() = runBlocking {
        val sentry = FakeSentry()
        val r = report("Too quiet", Kind.SUGGESTION)
        try {
            assertEquals(Result.Sent to 0L, Feedback.post(OkHttpClient(), sentry.endpoint, r))
            assertEquals("POST /api/42/envelope/ HTTP/1.1", sentry.head.lines().first())
            val headers = sentry.head.lines().drop(1).filter { it.isNotBlank() }.associate { it.substringBefore(':').lowercase() to it.substringAfter(": ").trim() }
            assertEquals(setOf("user-agent", "x-sentry-auth", "content-type", "content-length", "host", "connection", "accept-encoding"), headers.keys)
            assertEquals("application/x-sentry-envelope", headers["content-type"])
            assertEquals("sidekick/${BuildConfig.VERSION_NAME}", headers["user-agent"])
            assertEquals(sentry.endpoint.auth, headers["x-sentry-auth"])
            assertEquals(r.id, JSONObject(sentry.body.lines()[2]).getString("event_id"))

            suspend fun answer(code: Int, headers: String = ""): Pair<Result, Long> {
                sentry.code = code
                sentry.headers = headers
                return Feedback.post(OkHttpClient(), sentry.endpoint, r)
            }
            answer(429, "Retry-After: 90\r\n").let { (result, pause) ->
                assertEquals(90_000, (result as Result.Wait).waitMs)
                assertEquals(90_000, pause)
            }
            assertEquals(Result.Failed, answer(503).first)
            for (code in listOf(400, 401, 403, 404, 413)) assertEquals(Result.Refused, answer(code).first)
            assertEquals(Result.Sent to 60_000L, answer(200, "X-Sentry-Rate-Limits: 60:feedback:key\r\n"))
        } finally {
            sentry.server.stop()
        }
        // Nobody there.
        assertEquals(Result.Failed to 0L, Feedback.post(OkHttpClient(), sentry.endpoint, r))
    }

    @Test
    fun githubLinkIsFilledIn() {
        val idea = Feedback.githubUrl(Kind.SUGGESTION, "a & b\n#c", null, "Sony").toHttpUrl()
        assertEquals("feature_request.yml", idea.queryParameter("template"))
        assertEquals("a & b\n#c", idea.queryParameter("idea"))
        val bug = Feedback.githubUrl(Kind.BUG, "", Feedback.crashDetails(crash), "Sony BRAVIA").toHttpUrl()
        assertEquals("Crash: IllegalStateException", bug.queryParameter("title"))
        assertEquals("Sony BRAVIA", bug.queryParameter("model"))
        assertEquals(BuildConfig.VERSION_NAME, bug.queryParameter("version"))
        assertTrue(bug.queryParameter("what")!!.startsWith("Sidekick closed unexpectedly.\n\n```\nCrashed 2026-12-20"))
        assertTrue(Feedback.githubUrl(Kind.BUG, "x".repeat(9_000), "y".repeat(9_000), "z").length < 2_000)
    }

    @Test
    fun phonePageEscapesWhatItIsGiven() {
        val out = PhonePage.fill("<p>{{a}}</p><i>{{RAW}}</i>var T={{STRINGS}}",
            mapOf("a" to "<b>\"it's\" & {{RAW}}</b>", "b" to "</script>\u2028"), mapOf("RAW" to PhonePage.escape("</textarea>{{a}}")))
        assertTrue(out, out.startsWith("<p>&lt;b&gt;&quot;it&#39;s&quot; &amp; {{RAW}}&lt;/b&gt;</p><i>&lt;/textarea&gt;{{a}}</i>var T={"))
        val json = out.substringAfter("var T=")
        assertFalse(json.contains('<') || json.contains('\u2028'))
        assertEquals("</script>\u2028", JSONObject(json).getString("b"))
        assertNotNull(Regex("""\{\{STRINGS\}\}""").find(FeedbackPhone.PAGE))
    }
}
