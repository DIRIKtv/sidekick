package com.diriktv.sidekick.data

import android.content.Context
import android.os.Build
import android.os.SystemClock
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlayer
import com.diriktv.sidekick.BuildConfig
import com.diriktv.sidekick.SidekickApp
import io.sentry.Sentry
import io.sentry.SentryEvent
import io.sentry.SentryLevel
import io.sentry.android.core.SentryAndroid
import io.sentry.android.core.SentryAndroidOptions
import io.sentry.protocol.DebugImage
import io.sentry.protocol.DebugMeta
import io.sentry.protocol.Device
import io.sentry.protocol.Mechanism
import io.sentry.protocol.Message
import io.sentry.protocol.OperatingSystem
import io.sentry.protocol.SdkVersion
import io.sentry.protocol.SentryException
import io.sentry.protocol.SentryStackFrame
import io.sentry.protocol.SentryStackTrace
import io.sentry.protocol.SentryThread
import io.sentry.protocol.User
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Settings → Feedback → Send problem reports: crashes, freezes and playback that keeps failing, sent to
 * the developer through Sentry. Off until the viewer turns it on, and Sentry isn't started (so
 * can't connect) before that. What a report may hold is decided in [strip]; PRIVACY.md lists it.
 *
 * The only place that touches Sentry's code ([Feedback] talks to its server directly). Builds without
 * a DSN don't have the feature at all.
 */
object ProblemReports {
    /** Whether this build has somewhere to send reports. */
    val available = BuildConfig.SENTRY_DSN.isNotEmpty()

    /** Turned on by the viewer. Checked again at every step, so turning it off holds straight away. */
    @Volatile var enabled = false
        private set
    /** Android keeps past freezes; those from before the viewer said yes are not ours to send. */
    @Volatile private var since = 0L

    /** Starting and stopping reads and writes files, and both have to happen in order. */
    private val worker by lazy { Executors.newSingleThreadExecutor { Thread(it, "problem-reports") } }

    // A few per run of the app say as much as a hundred, and a stream that stalls once is just the internet.
    private val errors = ReportLimit(max = 3)
    private val stalls = ReportLimit(max = 3, hits = 3, windowMs = 15 * 60_000L)

    /** Not the cache folder: Clear cache would pull it from under Sentry. */
    private fun folder(context: Context) = File(context.noBackupFilesDir, "problem-reports")

    fun init(context: Context) {
        if (!available) return
        val app = context.applicationContext
        since = Prefs(app).problemReportsSince
        enabled = since > 0
        if (enabled) start(app)
        // Turned off, but the app closed before everything was deleted.
        else if (folder(app).exists()) worker.execute { stop(app) }
    }

    fun setEnabled(context: Context, on: Boolean) {
        if (!available || on == enabled) return
        val app = context.applicationContext
        since = if (on) System.currentTimeMillis() else 0
        enabled = on
        Prefs(app).problemReportsSince = since
        // A crash from while reports were on has been sent: not to be offered as new next time.
        if (!on) CrashReports.clear(app)
        worker.execute { if (enabled) start(app) else stop(app) }
    }

    private fun start(app: Context) {
        // Reporting problems must never be one.
        runCatching { if (!Sentry.isEnabled()) SentryAndroid.init(app) { configure(app, it) } }
    }

    /** Closes Sentry and deletes what hadn't been sent, with the install id it makes for itself. */
    private fun stop(app: Context) {
        runCatching { Sentry.close() }
        folder(app).deleteRecursively()
        File(app.filesDir, "INSTALLATION").delete()
    }

    /** Everything Sentry would gather by itself is off; [strip] then drops whatever still gets in. */
    private fun configure(app: Context, o: SentryAndroidOptions) {
        o.dsn = BuildConfig.SENTRY_DSN
        o.environment = BuildConfig.BUILD_TYPE
        o.cacheDirPath = folder(app).path
        o.setBeforeSend { event, hint ->
            hint.clearAttachments()
            if (enabled && event.timestamp.time >= since) strip(event) else null
        }
        o.setBeforeBreadcrumb { _, _ -> null }
        o.setTransportGate { enabled }
        // Closing doesn't wait to send what's left.
        o.shutdownTimeoutMillis = 0

        @Suppress("DEPRECATION") // its replacement turns the rest of its settings on
        o.isSendDefaultPii = false
        o.maxBreadcrumbs = 0
        o.isEnableActivityLifecycleBreadcrumbs = false
        o.isEnableAppLifecycleBreadcrumbs = false
        o.isEnableSystemEventBreadcrumbs = false
        o.isEnableAppComponentBreadcrumbs = false
        o.isEnableNetworkEventBreadcrumbs = false
        o.isEnableAnrWarningBreadcrumbs = false
        o.isEnableUserInteractionBreadcrumbs = false
        o.isEnableUserInteractionTracing = false
        o.isEnableAutoActivityLifecycleTracing = false
        o.isEnableFramesTracking = false
        o.isEnableScreenTracking = false
        o.isEnableAutoSessionTracking = false
        o.isEnableScopePersistence = false
        o.isCollectAdditionalContext = false
        o.isEnableRootCheck = false
        o.isAttachScreenshot = false
        o.isAttachViewHierarchy = false
        o.isAttachThreads = false
        o.isAttachStacktrace = false
        o.isAttachAnrThreadDump = false
        o.isAttachServerName = false
        o.isSendModules = false
        o.isSendClientReports = false
        o.isEnableNdk = false
        o.tracesSampleRate = null
        o.profileSessionSampleRate = null
        o.anrProfilingSampleRate = null
        o.sessionReplay.sessionSampleRate = null
        o.sessionReplay.onErrorSampleRate = null
        o.logs.isEnabled = false
        o.metrics.isEnabled = false
    }

    /** Playback gave up on [error], after its own retries. */
    fun playbackError(context: Context, mode: String, lowLatency: Boolean, player: ExoPlayer, error: PlaybackException) {
        if (!enabled || !errors.allow(SystemClock.elapsedRealtime())) return
        // Only the code: the error's message can hold the stream's address.
        send(context, mode, lowLatency, player, "Playback error ${error.errorCodeName}", error.errorCode)
    }

    /** Live playback froze and was reloaded. Reported once it keeps happening. */
    fun stalled(context: Context, mode: String, lowLatency: Boolean, player: ExoPlayer) {
        if (!enabled || !stalls.allow(SystemClock.elapsedRealtime())) return
        send(context, mode, lowLatency, player, "Playback keeps stalling", null)
    }

    private fun send(context: Context, mode: String, lowLatency: Boolean, player: ExoPlayer, title: String, code: Int?) {
        val video = player.videoFormat
        val event = SentryEvent().apply {
            level = SentryLevel.WARNING
            message = Message().apply { formatted = title }
            fingerprints = listOf(title)
            setTag("mode", mode)
            setTag("quality", video?.let { "${it.height}p${if (it.frameRate > 0) it.frameRate.toInt() else ""}" } ?: "unknown")
            setTag("codec", video?.codecs ?: "unknown")
            setTag("low_latency", lowLatency.toString())
            setTag("buffer_s", String.format(Locale.US, "%.1f", player.totalBufferedDuration / 1000f))
            setTag("bandwidth_mbps", String.format(Locale.US, "%.1f", SidekickApp.bandwidthMeter(context).bitrateEstimate / 1e6))
            if (code != null) setTag("error_code", code.toString())
        }
        worker.execute { runCatching { if (enabled) Sentry.captureEvent(event) } }
    }

    private val TAGS = listOf("mode", "quality", "codec", "low_latency", "buffer_s", "bandwidth_mbps", "error_code")

    /**
     * The report that is actually sent: a new one with only the fields listed here copied over, so
     * anything Sentry adds to its events, now or in a later version, stays on the TV.
     */
    internal fun strip(e: SentryEvent): SentryEvent = SentryEvent(e.timestamp).apply {
        eventId = e.eventId
        level = e.level
        platform = e.platform
        release = e.release
        dist = e.dist
        environment = e.environment
        fingerprints = e.fingerprints
        sdk = e.sdk?.let { SdkVersion(it.name, it.version) }
        message = e.message?.let { m -> Message().apply { formatted = scrub(m.formatted ?: m.message ?: "") } }
        TAGS.forEach { k -> e.getTag(k)?.let { setTag(k, it) } }
        contexts.setDevice(Device().apply { manufacturer = Build.MANUFACTURER; model = Build.MODEL })
        contexts.setOperatingSystem(OperatingSystem().apply { name = "Android"; version = Build.VERSION.RELEASE })
        // Without an address here, Sentry works out a rough location from the one that connected.
        user = User().apply { ipAddress = "0.0.0.0" }
        exceptions = e.exceptions?.map { x ->
            SentryException().apply {
                type = x.type
                module = x.module
                value = x.value?.let { scrub(it) }
                threadId = x.threadId
                stacktrace = strip(x.stacktrace)
                mechanism = x.mechanism?.let { m ->
                    Mechanism().apply {
                        type = m.type
                        isHandled = m.isHandled
                        synthetic = m.synthetic
                        exceptionId = m.exceptionId
                        parentId = m.parentId
                    }
                }
            }
        }
        threads = e.threads?.map { t ->
            SentryThread().apply {
                id = t.id
                // Other threads are named by whoever made them: OkHttp's hold the address they're loading.
                name = t.name?.takeIf { it == "main" }
                state = t.state
                isMain = t.isMain
                isCurrent = t.isCurrent
                isCrashed = t.isCrashed
                stacktrace = strip(t.stacktrace)
            }
        }
        val frames = (exceptions.orEmpty().map { it.stacktrace } + threads.orEmpty().map { it.stacktrace }).flatMap { it?.frames.orEmpty() }
        frames.firstNotNullOfOrNull { mappingUuid(it.filename) }?.let { id ->
            debugMeta = DebugMeta().apply { images = listOf(DebugImage().apply { type = DebugImage.PROGUARD; uuid = id }) }
        }
    }

    /** Where in the code it happened, and nothing about the values there. */
    private fun strip(trace: SentryStackTrace?): SentryStackTrace? = trace?.let { s ->
        SentryStackTrace(s.frames?.map { f ->
            SentryStackFrame().apply {
                module = f.module
                function = f.function
                filename = f.filename?.substringAfterLast('/')
                lineno = f.lineno
                isInApp = f.isInApp
                isNative = f.isNative
            }
        }).apply { snapshot = s.snapshot }
    }

    /**
     * Which mapping file makes a release build's stack trace readable. R8 puts the mapping's id
     * where the source file's name goes; the UUID is made from it the way Sentry's own tools do
     * (`./gradlew dist` prints the same one), so nothing has to be agreed on before the build.
     */
    internal fun mappingUuid(sourceFile: String?): String? = sourceFile?.takeIf { it.startsWith(R8_MAP_ID) }
        ?.let { UUID.nameUUIDFromBytes(it.removePrefix(R8_MAP_ID).lowercase().toByteArray()).toString() }

    private const val R8_MAP_ID = "r8-map-id-"

    private const val MAX_MESSAGE = 300
    /** Looked at, at most: a parser's error can quote a whole page. */
    private const val MAX_READ = 4_000

    private val SCRUB by lazy {
        listOf( // in this order: an address goes whole before its parts are looked at
            // Quoted text and the input a parser stopped at: a chat message, a name, a whole answer from Kick.
            Regex("\".*\"", RegexOption.DOT_MATCHES_ALL) to "[text]",
            Regex("\".*", RegexOption.DOT_MATCHES_ALL) to "[text]",
            Regex("(at character \\d+ of ).*", RegexOption.DOT_MATCHES_ALL) to "$1[text]",
            Regex("\\bValue (?:.*(?= of type\\b)|.*)", RegexOption.DOT_MATCHES_ALL) to "Value [text]",
            Regex("\\b(value|input|query|slug|channel|user(?:name)?): .*", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)) to "$1: [text]",
            // Addresses: whole, percent-encoded, without the https, and e-mail.
            Regex("[a-z][a-z0-9+.-]*://\\S*", RegexOption.IGNORE_CASE) to "[url]",
            Regex("\\S*%3A%2F%2F\\S*", RegexOption.IGNORE_CASE) to "[url]",
            Regex("[\\w.+-]+@[\\w-]+(\\.[\\w-]+)*\\.[a-z]{2,}\\b", RegexOption.IGNORE_CASE) to "[email]",
            Regex("(?<![\\w.])([a-z0-9_-]+\\.)+(com|net|org|tv|io|app|live|video|local|lan|home)(?![\\w.-])(:\\d+)?([/?]\\S*)?", RegexOption.IGNORE_CASE) to "[url]",
            // Paths, of a request or of a file on the TV.
            Regex("(?<![\\w;)])/[^\\s/]+/\\S*") to "[path]",
            // Secrets, by name and by look (long, with digits; class names have dots and no digits).
            Regex("\\b(bearer|basic)\\s+\\S+", RegexOption.IGNORE_CASE) to "[token]",
            Regex("\\b([\\w-]*(?:token|auth\\w*|cookie|password|secret|session\\w*|signature|sig|key))\\s*[=:]\\s*\\S+", RegexOption.IGNORE_CASE) to "$1=[token]",
            Regex("\\beyJ[\\w-]+(\\.[\\w-]+)*") to "[token]",
            Regex("(?<![\\w|%+=-])(?=[\\w|%+=-]*\\d)[\\w|%+=-]{20,}") to "[token]",
            // IPv4, then IPv6.
            Regex("\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?") to "[ip]",
            Regex("(?<![\\w:])(?:[0-9a-f]{0,4}:){2,7}[0-9a-f]{0,4}(%\\w+)?(?![\\w:])", RegexOption.IGNORE_CASE) to "[ip]",
        )
    }

    /**
     * An exception's message without what it may quote: web addresses, tokens, IP addresses, file
     * paths and any text it was given. OkHttp, Media3 and JSON errors put all of these in theirs.
     */
    internal fun scrub(message: String): String =
        SCRUB.fold(message.take(MAX_READ)) { text, (what, with) -> what.replace(text, with) }.take(MAX_MESSAGE)
}

/**
 * Lets through [max] reports per run of the app, each only once [hits] problems have come within
 * [windowMs] of each other. Times are in milliseconds, from a clock that only goes forward.
 */
internal class ReportLimit(private val max: Int, private val hits: Int = 1, private val windowMs: Long = Long.MAX_VALUE) {
    private val times = ArrayDeque<Long>()
    private var sent = 0

    fun allow(now: Long): Boolean {
        if (sent >= max) return false
        times.addLast(now)
        while (now - times.first() > windowMs) times.removeFirst()
        if (times.size < hits) return false
        times.clear()
        sent++
        return true
    }
}
