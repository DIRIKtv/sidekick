package com.diriktv.sidekick.data

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.URLEncoder

/**
 * Reports active live viewing to Kick's viewer WebSocket (`wss://websockets.kick.com/viewer/v1/connect`)
 * so the signed-in account accumulates watch minutes and hours toward Kick Drops & Rewards.
 *
 * Follows Kick's web-client cadence:
 * - `channel_handshake` on connect and every 15 s
 * - `ping` on connect and every 30 s
 * - `user_event` (`tracking.user.watch.livestream`) on connect and every interval from
 *   `/api/internal/settings/global` (default 120 s)
 */
class WatchTracker {
    companion object {
        const val HANDSHAKE_INTERVAL_MS = 15_000L
        const val PING_INTERVAL_MS = 30_000L
        const val DEFAULT_WATCH_INTERVAL_MS = 120_000L

        fun handshakeFrame(channelId: Int): String =
            JSONObject()
                .put("type", "channel_handshake")
                .put("data", JSONObject().put("message", JSONObject().put("channelId", channelId)))
                .toString()

        fun pingFrame(): String = """{"type":"ping"}"""

        fun watchEventFrame(channelId: Int, liveStreamId: Int, vodId: String? = null): String =
            JSONObject()
                .put("type", "user_event")
                .put(
                    "data",
                    JSONObject().put(
                        "message",
                        JSONObject()
                            .put("name", "tracking.user.watch.livestream")
                            .put("channel_id", channelId)
                            .put("livestream_id", liveStreamId)
                            .apply { if (!vodId.isNullOrBlank()) put("vod_id", vodId) },
                    ),
                )
                .toString()

        fun disconnectFrame(channelId: Int): String =
            JSONObject()
                .put("type", "channel_disconnect")
                .put("data", JSONObject().put("message", JSONObject().put("channelId", channelId)))
                .toString()
    }

    private val main = Handler(Looper.getMainLooper())

    @Volatile private var generation = 0
    @Volatile private var socket: WebSocket? = null
    @Volatile private var connected = false
    @Volatile private var currentChannelId = 0
    @Volatile private var currentLiveStreamId = 0
    @Volatile private var currentVodId: String? = null
    @Volatile private var currentSlug: String? = null
    @Volatile private var watchIntervalMs = DEFAULT_WATCH_INTERVAL_MS
    private var retries = 0
    private var connectJob: Job? = null
    private var activeScope: CoroutineScope? = null

    /** True while the viewer WebSocket is open and reporting watch time for a live channel. */
    val active: Boolean get() = connected && currentChannelId > 0 && currentLiveStreamId > 0

    /** Channel slug currently being tracked, or null when idle. */
    val trackingSlug: String? get() = if (active) currentSlug else null

    private val handshakeTick = object : Runnable {
        override fun run() {
            val ws = socket ?: return
            if (!connected || currentChannelId <= 0) return
            ws.send(handshakeFrame(currentChannelId))
            main.postDelayed(this, HANDSHAKE_INTERVAL_MS)
        }
    }

    private val pingTick = object : Runnable {
        override fun run() {
            val ws = socket ?: return
            if (!connected) return
            ws.send(pingFrame())
            main.postDelayed(this, PING_INTERVAL_MS)
        }
    }

    private val watchTick = object : Runnable {
        override fun run() {
            val ws = socket ?: return
            if (!connected || currentChannelId <= 0 || currentLiveStreamId <= 0) return
            ws.send(watchEventFrame(currentChannelId, currentLiveStreamId, currentVodId))
            main.postDelayed(this, watchIntervalMs)
        }
    }

    /**
     * Begins (or updates) watch-time tracking for [channel]. No-op if already tracking the same
     * live broadcast; stops cleanly if the user is signed out or the channel isn't live.
     */
    fun start(scope: CoroutineScope, channel: ChannelInfo) {
        if (!Follows.signedIn || Follows.sessionExpired || !channel.isLive ||
            channel.id <= 0 || channel.liveStreamId <= 0
        ) {
            stop()
            return
        }
        val sameStream = currentChannelId == channel.id && currentLiveStreamId == channel.liveStreamId
        if (sameStream && (connected || connectJob?.isActive == true)) {
            if (!channel.liveVodId.isNullOrBlank()) currentVodId = channel.liveVodId
            return
        }
        stop()
        activeScope = scope
        currentChannelId = channel.id
        currentLiveStreamId = channel.liveStreamId
        currentVodId = channel.liveVodId
        currentSlug = channel.slug
        retries = 0
        val gen = ++generation
        open(scope, gen, channel.slug, delayMs = 0L)
    }

    private fun open(scope: CoroutineScope, gen: Int, slug: String, delayMs: Long) {
        connectJob?.cancel()
        connectJob = scope.launch {
            if (delayMs > 0) delay(delayMs)
            if (gen != generation) return@launch
            val interval = runCatching { KickApi.watchEventIntervalMs() }.getOrDefault(DEFAULT_WATCH_INTERVAL_MS)
            if (gen != generation) return@launch
            watchIntervalMs = interval
            if (currentVodId.isNullOrBlank()) {
                currentVodId = runCatching { KickApi.channelVodId(slug) }.getOrNull()
                if (gen != generation) return@launch
            }
            val token = try {
                KickApi.viewerToken()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                scheduleReconnect(gen, slug)
                return@launch
            }
            if (gen != generation) return@launch
            val encoded = runCatching { URLEncoder.encode(token, "UTF-8") }.getOrDefault(token)
            val req = Request.Builder()
                .url("wss://websockets.kick.com/viewer/v1/connect?token=$encoded")
                .header("Origin", "https://kick.com")
                .header("User-Agent", KickApi.userAgent)
                .build()
            val ws = KickApi.http.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (gen != generation) {
                        webSocket.close(1000, null)
                        return
                    }
                    connected = true
                    retries = 0
                    main.post {
                        if (gen != generation || socket !== webSocket) return@post
                        startTimers(webSocket)
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    onDrop(webSocket, gen, slug)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    onDrop(webSocket, gen, slug)
                }
            })
            if (gen != generation) {
                ws.close(1000, null)
            } else {
                socket = ws
            }
        }
    }

    private fun startTimers(ws: WebSocket) {
        clearTimers()
        if (currentChannelId <= 0 || currentLiveStreamId <= 0) return
        ws.send(handshakeFrame(currentChannelId))
        ws.send(pingFrame())
        ws.send(watchEventFrame(currentChannelId, currentLiveStreamId, currentVodId))
        main.postDelayed(handshakeTick, HANDSHAKE_INTERVAL_MS)
        main.postDelayed(pingTick, PING_INTERVAL_MS)
        main.postDelayed(watchTick, watchIntervalMs)
    }

    private fun clearTimers() {
        main.removeCallbacks(handshakeTick)
        main.removeCallbacks(pingTick)
        main.removeCallbacks(watchTick)
    }

    private fun onDrop(ws: WebSocket, gen: Int, slug: String) {
        if (gen != generation || socket !== ws) return
        connected = false
        socket = null
        clearTimers()
        scheduleReconnect(gen, slug)
    }

    private fun scheduleReconnect(gen: Int, slug: String) {
        if (gen != generation || !Follows.signedIn || Follows.sessionExpired) return
        val scope = activeScope ?: return
        val backoff = (2_000L shl retries.coerceAtMost(4)).coerceAtMost(30_000L)
        retries++
        open(scope, gen, slug, delayMs = backoff)
    }

    /** Stops reporting watch time and closes the viewer WebSocket cleanly. */
    fun stop() {
        generation++
        connectJob?.cancel()
        connectJob = null
        clearTimers()
        val ws = socket
        val chId = currentChannelId
        socket = null
        connected = false
        currentChannelId = 0
        currentLiveStreamId = 0
        currentVodId = null
        currentSlug = null
        activeScope = null
        if (ws != null) {
            if (chId > 0) runCatching { ws.send(disconnectFrame(chId)) }
            runCatching { ws.close(1000, null) }
        }
    }
}
