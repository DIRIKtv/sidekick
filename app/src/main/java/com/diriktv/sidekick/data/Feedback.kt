package com.diriktv.sidekick.data

import android.os.Build
import android.os.SystemClock
import com.diriktv.sidekick.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Settings → Feedback: a bug report or a suggestion the viewer wrote, sent to Sidekick's developer
 * as Sentry "user feedback". Pressing Send says yes to that one message and nothing else, so this
 * never starts Sentry's own code ([ProblemReports] does, for viewers who turned that on): the app
 * builds the request itself, and [envelope] is everything there is in it. PRIVACY.md lists it.
 *
 * The format is https://develop.sentry.dev/sdk/telemetry/feedbacks/.
 */
object Feedback {
    enum class Kind(val tag: String) { BUG("bug"), SUGGESTION("suggestion") }

    /** What the viewer has written so far. */
    class Draft(val text: String = "", val email: String = "")

    /** One message. Trying again sends the same one, id and all, so it can be recognised as a repeat. */
    class Report(val kind: Kind, text: String, val email: String?, val crash: String?) {
        val id: String = UUID.randomUUID().toString().replace("-", "")
        val time = Date()

        /** What the developer reads: the text, then the crash if it's included. */
        val message: String = clean(text).ifEmpty { NO_TEXT }.let { t ->
            if (crash == null) t else (t + CRASH_HEADING + crash).cut(MAX_MESSAGE)
        }
    }

    sealed interface Result {
        data object Sent : Result
        /** Too many, for Sentry or for [limit]. Trying again works after [waitMs]. */
        class Wait(val waitMs: Long) : Result
        /** Sentry wasn't reached or is having trouble; worth trying again. */
        data object Failed : Result
        /** Sentry won't take it, now or later (the project is gone, say). */
        data object Refused : Result
    }

    const val MAX_TEXT = 2_000
    const val MAX_EMAIL = 100
    /** Sentry's own limit; longer messages are thrown away. */
    private const val MAX_MESSAGE = 4_096
    private const val MAX_CRASH = 1_900
    /** Lines of code kept for each error in a crash. The top ones say where it went wrong. */
    private const val MAX_FRAMES = 12
    // For the developer, not shown to the viewer as part of the app: these stay in English.
    private const val NO_TEXT = "(no description)"
    private const val CRASH_HEADING = "\n\n--- Last crash ---\n"

    private val endpoint = Endpoint.of(BuildConfig.SENTRY_DSN)
    /** Whether this build has somewhere to send feedback. Without it, GitHub is the only way. */
    val available = endpoint != null

    /** Kept until sent, so closing the screen or a failed send doesn't lose what was typed. Never written to disk. */
    val drafts = ConcurrentHashMap<Kind, Draft>()

    private val limit = FeedbackLimit(max = 5, windowMs = 60 * 60_000L)

    /** Kick's client for its connections and DNS choice, without what it adds to requests for Kick. */
    private val http by lazy {
        KickApi.http.newBuilder().apply { interceptors().clear() }
            .followRedirects(false).callTimeout(30, TimeUnit.SECONDS).build()
    }

    suspend fun send(report: Report): Result {
        val to = endpoint ?: return Result.Refused
        val wait = limit.waitMs(SystemClock.elapsedRealtime())
        if (wait > 0) return Result.Wait(wait)
        val (result, pause) = post(http, to, report)
        limit.record(SystemClock.elapsedRealtime(), sent = result == Result.Sent, pauseMs = pause)
        return result
    }

    /** Sends [report], and says how long Sentry wants to be left alone after it (usually 0). */
    internal suspend fun post(client: OkHttpClient, to: Endpoint, report: Report): Pair<Result, Long> {
        val request = Request.Builder().url(to.url)
            .header("User-Agent", CLIENT)
            .header("X-Sentry-Auth", to.auth)
            .post(envelope(report).toByteArray().toRequestBody("application/x-sentry-envelope".toMediaType()))
            .build()
        return try {
            val response = with(KickApi) { client.newCall(request).await() }
            withContext(Dispatchers.IO) { response.close() }
            val pause = retryAfterMs(response.code, response.header("Retry-After"), response.header("X-Sentry-Rate-Limits"))
            when (response.code) {
                in 200..299 -> Result.Sent
                429 -> Result.Wait(pause)
                408, in 500..599 -> Result.Failed
                else -> Result.Refused
            } to pause
        } catch (e: IOException) {
            Result.Failed to 0L
        }
    }

    /** Where a DSN ("https://key@host/project") says to post, and as whom. */
    internal class Endpoint(val url: HttpUrl, val auth: String) {
        companion object {
            fun of(dsn: String): Endpoint? {
                val u = dsn.toHttpUrlOrNull() ?: return null
                val path = u.pathSegments.filter { it.isNotEmpty() }
                val project = path.lastOrNull() ?: return null
                if (u.username.isEmpty()) return null
                val url = HttpUrl.Builder().scheme(u.scheme).host(u.host).port(u.port).apply {
                    path.dropLast(1).forEach { addPathSegment(it) }
                }.addPathSegment("api").addPathSegment(project).addPathSegment("envelope").addPathSegment("").build()
                val secret = if (u.password.isEmpty()) "" else ",sentry_secret=${u.password}"
                return Endpoint(url, "Sentry sentry_version=7,sentry_client=$CLIENT,sentry_key=${u.username}$secret")
            }
        }
    }

    private const val CLIENT = "sidekick/${BuildConfig.VERSION_NAME}"

    /**
     * The whole request: a line about the envelope, a line about its one item, and the item.
     * Nothing else is ever sent, so anything added here belongs in PRIVACY.md too.
     */
    internal fun envelope(
        report: Report,
        maker: String? = Build.MANUFACTURER,
        model: String? = Build.MODEL,
        android: String? = Build.VERSION.RELEASE,
    ): String {
        val item = JSONObject()
            .put("event_id", report.id)
            .put("timestamp", report.time.time / 1000)
            .put("platform", "java")
            .put("release", "${BuildConfig.APPLICATION_ID}@${BuildConfig.VERSION_NAME}+${BuildConfig.VERSION_CODE}")
            .put("tags", JSONObject().put("feedback_type", report.kind.tag))
            // Without an address here, Sentry works out a rough location from the one that connected.
            .put("user", JSONObject().put("ip_address", "0.0.0.0"))
            .put("contexts", JSONObject()
                .put("feedback", JSONObject().put("message", report.message).put("contact_email", report.email))
                .put("device", JSONObject().put("manufacturer", maker).put("model", model))
                .put("os", JSONObject().put("name", "Android").put("version", android)))
            .toString()
        val length = item.toByteArray().size
        return JSONObject().put("event_id", report.id).toString() + "\n" +
            JSONObject().put("type", "feedback").put("length", length) + "\n" + item + "\n"
    }

    /** How long an answer says to wait before the next message; Sentry can say so even when it took this one. */
    internal fun retryAfterMs(code: Int, retryAfter: String?, limits: String?): Long {
        fun ms(seconds: String?) = ((seconds?.trim()?.toDoubleOrNull() ?: 60.0) * 1000).toLong().coerceIn(1_000L, 24 * 60 * 60_000L)
        // "60:error;feedback:organization, 2700::key": seconds, then what they're for (nothing: everything).
        val asked = limits?.split(',')?.map { it.trim().split(':') }
            ?.filter { it.size > 1 && (it[1].isEmpty() || "feedback" in it[1].split(';')) }?.maxOfOrNull { ms(it[0]) }
        return asked ?: if (code == 429) ms(retryAfter) else 0
    }

    /** What was typed, without stray spaces and control characters, and no longer than allowed. */
    internal fun clean(text: String): String =
        text.replace("\r\n", "\n").filter { it == '\n' || !it.isISOControl() }.trim().cut(MAX_TEXT)

    /** The first [max] characters, without half an emoji at the end. */
    private fun String.cut(max: Int) = take(max).let { if (it.length < length && it.last().isHighSurrogate()) it.dropLast(1) else it }

    /** Good enough to write back to. Only a typo check: the address isn't verified. */
    internal fun validEmail(email: String) = email.length <= MAX_EMAIL && EMAIL.matches(email)

    private val EMAIL = Regex("[^\\s@]+@[^\\s@.]+(\\.[^\\s@.]+)+")

    private val TIME = Regex("^Crashed (\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d)")
    private val FRAME = Regex("^\\s*at ([\\w.$<>-]+)\\((Native Method|Unknown Source|[\\w$-]*(?:\\.(?:java|kt))?)(:\\d+)?\\)$")
    private val MORE = Regex("^\\s*\\.\\.\\. \\d+ more$")
    private val ERROR = Regex("^\\s*(Caused by: |Suppressed: )?([\\w$]+(?:\\.[\\w$]+)+)(?:: (.*))?$", RegexOption.DOT_MATCHES_ALL)
    private val MAPPING = Regex("r8-map-id-[0-9a-f]{7,64}")

    /**
     * A crash saved by [CrashReports], cut down to when it was, which errors, and where in the code.
     * The errors' messages go through the same cleaning as a problem report's, and the thread's name
     * is left out (OkHttp's hold the address they're loading).
     */
    internal fun crashDetails(saved: String): String {
        val lines = saved.lines()
        val out = StringBuilder(TIME.find(lines.first())?.value ?: "Crashed")
        // Which mapping file makes the code's names readable; once, rather than on every line.
        MAPPING.find(saved)?.let { out.append("\nMapping: ").append(it.value) }
        val message = ArrayList<String>()
        var frames = 0
        // An error's message can run over several lines, and is cleaned as one text.
        fun endError() {
            if (message.isEmpty()) return
            val text = message.joinToString("\n")
            val m = ERROR.matchEntire(text)
            out.append('\n')
            if (m == null) out.append(ProblemReports.scrub(text)) else {
                out.append(m.groupValues[1]).append(m.groupValues[2])
                if (m.groupValues[3].isNotEmpty()) out.append(": ").append(ProblemReports.scrub(m.groupValues[3]))
            }
            message.clear()
            frames = 0
        }
        for (line in lines.drop(1)) {
            val frame = FRAME.matchEntire(line)
            when {
                frame != null -> {
                    endError()
                    val (code, file, number) = frame.destructured
                    if (++frames <= MAX_FRAMES) out.append("\n at ").append(code).append('(')
                        .append(if (file.startsWith("r8-map-id-")) "SourceFile" else file).append(number).append(')')
                    else if (frames == MAX_FRAMES + 1) out.append("\n ...")
                }
                MORE.matches(line) -> endError()
                line.isNotBlank() -> {
                    // A new error rather than the rest of the last one's message.
                    if (line.trimStart().let { it.startsWith("Caused by: ") || it.startsWith("Suppressed: ") }) endError()
                    message += line
                }
            }
        }
        endError()
        return out.toString().cut(MAX_CRASH)
    }

    /** Long addresses make dense QR codes that phone cameras struggle with. */
    private const val MAX_GITHUB = 1_400

    /**
     * A new GitHub issue with what's known filled in, for viewers who'd rather post there and for
     * when sending from the app isn't possible. Nothing is posted until they submit it.
     */
    fun githubUrl(kind: Kind, text: String, crash: String?, device: String): String {
        val url = "https://github.com/${Updater.REPO}/issues/new".toHttpUrl().newBuilder()
        val written = clean(text)
        when (kind) {
            Kind.SUGGESTION -> url.addQueryParameter("template", "feature_request.yml")
                .addQueryParameter("idea", written.cut(MAX_GITHUB))
            Kind.BUG -> {
                val what = written.ifEmpty { if (crash != null) "Sidekick closed unexpectedly." else "" }.cut(if (crash != null) 500 else MAX_GITHUB)
                url.addQueryParameter("template", "bug_report.yml")
                    .addQueryParameter("title", if (written.isEmpty() && crash != null) "Crash: ${errorName(crash)}" else "")
                    .addQueryParameter("what", if (crash == null) what else "$what\n\n```\n${crash.cut(MAX_GITHUB - what.length)}\n```")
                    .addQueryParameter("version", BuildConfig.VERSION_NAME)
                    .addQueryParameter("model", device)
            }
        }
        return url.build().toString()
    }

    /** "IllegalStateException" from [crashDetails]. */
    private fun errorName(crash: String) = crash.lines().drop(1).firstNotNullOfOrNull { ERROR.matchEntire(it) }
        ?.groupValues?.get(2)?.substringAfterLast('.') ?: "Sidekick closed"
}

/**
 * At most [max] messages sent per [windowMs], and none while Sentry asked for a pause. Failed
 * sends don't count, so a flaky connection can't use them up. Times come from a clock that only goes forward.
 */
internal class FeedbackLimit(private val max: Int, private val windowMs: Long) {
    private val sent = ArrayDeque<Long>()
    private var pausedUntil = 0L

    /** 0 when one can be sent now. */
    @Synchronized fun waitMs(now: Long): Long {
        while (sent.isNotEmpty() && now - sent.first() >= windowMs) sent.removeFirst()
        val full = if (sent.size >= max) sent.first() + windowMs - now else 0
        return maxOf(full, pausedUntil - now, 0)
    }

    @Synchronized fun record(now: Long, sent: Boolean, pauseMs: Long) {
        if (sent) this.sent.addLast(now)
        if (pauseMs > 0) pausedUntil = maxOf(pausedUntil, now + pauseMs)
    }
}
