package com.diriktv.sidekick.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import com.diriktv.sidekick.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.net.UnknownHostException
import kotlin.coroutines.resume

/**
 * "Test my connection": walks the same road a stream takes (network, addresses, Kick's API, the
 * video server, chat) and reports how each stretch went. Everything goes through [KickApi.http], so
 * it tests exactly what the app itself uses, its DNS included, and only ever talks to servers a
 * viewer's stream already uses. Cancelling the coroutine stops it, downloads and all.
 */
class ConnectionTest(context: Context, private val slug: String? = null) {
    enum class Step { INTERNET, NAMES, API, VIDEO, CHAT }
    enum class State { RUNNING, PASSED, FAILED, SKIPPED }

    companion object {
        /** Hosts every stream needs. The video servers' names come with the stream, and are looked up then. */
        private val HOSTS = listOf("kick.com", "web.kick.com", "ws-${KickApi.DEFAULT_PUSHER_CLUSTER}.pusher.com")
        /** Whatever happens, there's a verdict by now. */
        private const val TOTAL_MS = 40_000L
        private const val NAMES_MS = 8_000L
        private const val API_MS = 12_000L
        private const val VIDEO_MS = 18_000L
        private const val CHAT_MS = 8_000L
        /** The speed test stops at whichever comes first; at most about 15 seconds of a stream. */
        private const val SPEED_MS = 5_000L
        private const val SPEED_BYTES = 12L * 1024 * 1024
        private const val WEBSITE_MS = 4_000L
        private const val LOOK_UP = 12
        /** Streams to try before giving up on finding one to test with. */
        private const val CANDIDATES = 3
    }

    private val cm: ConnectivityManager? = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private var deadline = 0L

    /** Runs the checks in order, telling [onStep] (on the caller's thread) as each starts and ends. */
    suspend fun run(onStep: (Step, State, UiText?) -> Unit): ConnectionResults {
        deadline = SystemClock.elapsedRealtime() + TOTAL_MS

        onStep(Step.INTERNET, State.RUNNING, null)
        val caps = runCatching { cm?.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
        val network = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        if (!network) {
            onStep(Step.INTERNET, State.FAILED, uiText(R.string.test_not_connected))
            Step.entries.drop(1).forEach { onStep(it, State.SKIPPED, null) }
            return ConnectionResults(network = false)
        }
        val internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        // Android's check can be blocked while Kick isn't, so without it this waits for the other checks.
        if (internet) onStep(Step.INTERNET, State.PASSED, uiText(R.string.test_connected))

        onStep(Step.NAMES, State.RUNNING, null)
        // So it asks the DNS server now, not what it answered earlier.
        withContext(Dispatchers.IO) { AppDns.startOver() }
        val names = names()
        onStep(Step.NAMES, if (names == ConnectionResults.Names.FOUND) State.PASSED else State.FAILED, uiText(when (names) {
            ConnectionResults.Names.FOUND -> R.string.test_found
            ConnectionResults.Names.SOME_MISSING -> R.string.test_some_missing
            ConnectionResults.Names.NONE_FOUND -> R.string.test_not_found
        }))

        onStep(Step.API, State.RUNNING, null)
        val started = SystemClock.elapsedRealtime()
        val (api, live) = api()
        val answeredIn = SystemClock.elapsedRealtime() - started
        onStep(Step.API, if (api == ConnectionResults.Api.OK) State.PASSED else State.FAILED, when (api) {
            ConnectionResults.Api.OK -> uiText(R.string.unit_seconds_decimal, answeredIn / 1000f)
            ConnectionResults.Api.TURNED_AWAY -> uiText(R.string.test_turned_away)
            ConnectionResults.Api.TROUBLE -> uiText(R.string.test_error)
            ConnectionResults.Api.UNREACHABLE -> uiText(R.string.test_no_answer)
        })

        onStep(Step.VIDEO, State.RUNNING, null)
        val video = video(live.map { it.slug })
        val fastEnough = video is ConnectionResults.Video.Measured && (video.qualities.isEmpty() ||
            comfortableQuality(video.bitsPerSecond, video.qualities)?.height == video.qualities.maxOf { it.height })
        // Slow video: is it the video server, or everything?
        val website = if (video is ConnectionResults.Video.Measured && !fastEnough) websiteSpeed(live) else null
        when (video) {
            is ConnectionResults.Video.Measured ->
                onStep(Step.VIDEO, if (fastEnough) State.PASSED else State.FAILED, mbps(video.bitsPerSecond))
            ConnectionResults.Video.Untested -> onStep(Step.VIDEO, State.SKIPPED, null)
            ConnectionResults.Video.NameNotFound -> onStep(Step.VIDEO, State.FAILED, uiText(R.string.test_not_found))
            ConnectionResults.Video.Unreachable -> onStep(Step.VIDEO, State.FAILED, uiText(R.string.test_no_answer))
        }

        onStep(Step.CHAT, State.RUNNING, null)
        val chat = limited(CHAT_MS) { chat() } == true
        onStep(Step.CHAT, if (chat) State.PASSED else State.FAILED, uiText(if (chat) R.string.test_connected else R.string.test_no_answer))

        if (!internet) {
            val answered = chat || api != ConnectionResults.Api.UNREACHABLE || video is ConnectionResults.Video.Measured
            onStep(Step.INTERNET, if (answered) State.PASSED else State.FAILED, uiText(if (answered) R.string.test_connected else R.string.test_no_answer))
        }
        return ConnectionResults(true, internet, names, api, video, chat, website)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Runs [block] for at most [ms], or what's left of the whole test; null when time ran out. It
     * runs apart from the test, so a request that's slow to give up can't hold the test up.
     */
    private suspend fun <T> limited(ms: Long, block: suspend () -> T): T? {
        val left = minOf(ms, deadline - SystemClock.elapsedRealtime())
        if (left <= 0) return null
        val work = scope.async { block() }
        return try {
            withTimeoutOrNull(left) { work.await() }
        } finally {
            work.cancel()
        }
    }

    // region checks

    private suspend fun names(): ConnectionResults.Names {
        val found = coroutineScope {
            HOSTS.map { host -> async { limited(NAMES_MS) { lookUp(host) } == true } }.awaitAll()
        }
        return when {
            found.all { it } -> ConnectionResults.Names.FOUND
            found.none { it } -> ConnectionResults.Names.NONE_FOUND
            else -> ConnectionResults.Names.SOME_MISSING
        }
    }

    /** On a thread of its own: a lookup can't be interrupted, so when time runs out it's left behind. */
    private suspend fun lookUp(host: String): Boolean = suspendCancellableCoroutine { cont ->
        Thread({
            val ok = runCatching {
                // Servers that block a name often answer with an address that goes nowhere.
                KickApi.http.dns.lookup(host).any { !it.isAnyLocalAddress && !it.isLoopbackAddress }
            }.getOrDefault(false)
            cont.resume(ok)
        }, "dns-test").apply { isDaemon = true }.start()
    }

    /** Whether Kick's API answers, and what's live right now. */
    private suspend fun api(): Pair<ConnectionResults.Api, List<LiveStream>> = try {
        val live = limited(API_MS) { KickApi.livestreams(limit = LOOK_UP) }
        if (live == null) ConnectionResults.Api.UNREACHABLE to emptyList()
        else ConnectionResults.Api.OK to live.items
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val kind = (e as? KickException)?.kind
        when {
            kind == KickException.Kind.BLOCKED || kind == KickException.Kind.RATE_LIMITED -> ConnectionResults.Api.TURNED_AWAY
            KickErrors.isOffline(e) -> ConnectionResults.Api.UNREACHABLE
            else -> ConnectionResults.Api.TROUBLE
        } to emptyList()
    }

    /**
     * Downloads finished segments of a live stream (the one being watched, if there is one) at its
     * best quality, as the player would, and times them.
     */
    private suspend fun video(live: List<String>): ConnectionResults.Video {
        val meter = Meter()
        qualities = null
        asked = false
        val outcome = try {
            limited(VIDEO_MS) {
                val url = playbackUrl(live) ?: return@limited ConnectionResults.Video.Untested
                asked = true
                val variants = HlsText.variants(url, text(url))
                qualities = variants.map { ConnectionResults.Quality(it.height, it.bitsPerSecond) }
                val best = variants.maxByOrNull { it.bitsPerSecond } ?: return@limited ConnectionResults.Video.Untested
                for (segment in HlsText.segments(best.url, text(best.url))) {
                    if (meter.done) break
                    call(segment).read { meter.read(it) }
                }
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnknownHostException) {
            ConnectionResults.Video.NameNotFound
        } catch (e: Exception) {
            // Stopped part-way: what did arrive still says how fast it was.
            ConnectionResults.Video.Unreachable
        }
        // Slow enough to run out of time is a result too, not a failure to measure.
        val speed = meter.bitsPerSecond()
        return when {
            speed != null -> ConnectionResults.Video.Measured(speed, qualities.orEmpty())
            outcome != null -> outcome
            // Out of time: that's the video server's doing only if there was a stream to ask it for.
            asked -> ConnectionResults.Video.Unreachable
            else -> ConnectionResults.Video.Untested
        }
    }

    // Set while the video check runs apart from the test, and read by the test even if it never finished.
    @Volatile private var qualities: List<ConnectionResults.Quality>? = null
    @Volatile private var asked = false

    /** How fast stream thumbnails come from Kick's website: small, but enough to compare slow video with. */
    private suspend fun websiteSpeed(live: List<LiveStream>): Long? {
        val meter = Meter()
        limited(WEBSITE_MS) {
            for (url in live.mapNotNull { it.thumbnail }) {
                if (meter.done) break
                runCatching { call(url).read { meter.read(it) } }
            }
        }
        return meter.bitsPerSecond(minMs = 1)
    }

    /** The playlist of the stream being watched, or else of one that's live now. */
    private suspend fun playbackUrl(live: List<String>): String? {
        for (s in (listOfNotNull(slug?.takeIf { it.isNotEmpty() }) + live.take(CANDIDATES)).distinct()) {
            val c = try {
                KickApi.channel(s, maxAgeMs = 5 * 60_000L)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                continue
            }
            if (c.isLive && c.playbackUrl != null) return c.playbackUrl
        }
        return null
    }

    /** Only the handshake: nothing is subscribed to. */
    private suspend fun chat(): Boolean = suspendCancellableCoroutine { cont ->
        val url = "wss://ws-${KickApi.DEFAULT_PUSHER_CLUSTER}.pusher.com/app/${KickApi.DEFAULT_PUSHER_KEY}?protocol=7&client=js&version=8.4.0&flash=false"
        val socket = KickApi.http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.close(1000, null)
                if (cont.isActive) cont.resume(true)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (cont.isActive) cont.resume(false)
            }
        })
        cont.invokeOnCancellation { socket.cancel() }
    }

    // endregion

    /** Counts what arrives, from the first byte so that connecting doesn't count, until it has seen enough. */
    private class Meter {
        @Volatile private var bytes = 0L
        @Volatile private var startedAt = 0L
        @Volatile private var lastAt = 0L
        @Volatile var done = false
            private set

        fun read(resp: Response) {
            val buffer = ByteArray(32 * 1024)
            val input = resp.body.byteStream()
            while (!done) {
                val n = input.read(buffer)
                if (n < 0) return
                val now = SystemClock.elapsedRealtime()
                if (startedAt == 0L) startedAt = now
                bytes += n
                lastAt = now
                done = now - startedAt >= SPEED_MS || bytes >= SPEED_BYTES
            }
        }

        /** Null when too little arrived to tell. A download that hung counts the time it hung for. */
        fun bitsPerSecond(minMs: Long = 200): Long? {
            if (startedAt == 0L) return null
            val ms = (if (done) lastAt else SystemClock.elapsedRealtime()) - startedAt
            return if (ms < minMs) null else bytes * 8_000 / ms
        }
    }

    private fun call(url: String): Call = KickApi.http.newCall(Request.Builder().url(url).build())

    private suspend fun text(url: String): String = call(url).read { it.body.string() }

    /** Sends the call and hands a good answer to [use]; cancelling stops it even half-way through the body. */
    private suspend fun <T> Call.read(use: (Response) -> T): T = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { runCatching { cancel() } }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = cont.resumeWith(Result.failure(e))
            override fun onResponse(call: Call, response: Response) = cont.resumeWith(runCatching {
                response.use {
                    if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
                    use(it)
                }
            })
        })
    }
}

/** The little of the HLS format the speed test needs. */
internal object HlsText {
    data class Variant(val height: Int, val bitsPerSecond: Long, val url: String)

    private val BANDWIDTH = Regex("""[:,]BANDWIDTH=(\d+)""")
    private val HEIGHT = Regex("""RESOLUTION=\d+x(\d+)""")

    private fun resolve(base: String, url: String) = base.toHttpUrlOrNull()?.resolve(url)?.toString() ?: url

    /** The qualities a stream's main playlist offers; those without a size (sound only) are left out. */
    fun variants(base: String, playlist: String): List<Variant> {
        val lines = playlist.lines().map { it.trim() }
        return lines.mapIndexedNotNull { i, line ->
            if (!line.startsWith("#EXT-X-STREAM-INF:")) return@mapIndexedNotNull null
            val height = HEIGHT.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: return@mapIndexedNotNull null
            val rate = BANDWIDTH.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: return@mapIndexedNotNull null
            val url = lines.drop(i + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return@mapIndexedNotNull null
            Variant(height, rate, resolve(base, url))
        }
    }

    /** The finished segments of a quality's playlist (not the ones still being made, which arrive no faster than live). */
    fun segments(base: String, playlist: String): List<String> =
        playlist.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.map { resolve(base, it) }
}
