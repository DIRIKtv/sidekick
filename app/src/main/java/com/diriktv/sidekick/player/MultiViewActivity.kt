package com.diriktv.sidekick.player

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.diriktv.sidekick.R
import com.diriktv.sidekick.ui.AppFonts
import com.diriktv.sidekick.ui.font
import com.diriktv.sidekick.data.KickApi
import com.diriktv.sidekick.data.Prefs
import com.diriktv.sidekick.ui.Nav
import com.diriktv.sidekick.ui.OptionSheet
import com.diriktv.sidekick.ui.SwirlingLoader
import com.diriktv.sidekick.ui.dp
import com.diriktv.sidekick.ui.setVisible
import kotlinx.coroutines.launch

/**
 * Two to four live streams at once. The focused tile plays sound; OK opens it full screen and
 * ☰ adds, swaps or removes streams, or switches between an even grid and one big stream with
 * the others beside it. The set is remembered, to open again from the player.
 */
class MultiViewActivity : FragmentActivity() {
    companion object {
        private const val EXTRA_SLUGS = "slugs"
        const val MAX_STREAMS = 4

        fun start(ctx: Context, slugs: List<String>) {
            ctx.startActivity(Intent(ctx, MultiViewActivity::class.java).putExtra(EXTRA_SLUGS, ArrayList(slugs)))
        }

        /** Offline, ended or failed tiles look again this often, and start by themselves once live. */
        private const val RECHECK_MS = 60_000L

        /**
         * How many videos the TV's H.264 decoder says it can play at once, or 0 when it doesn't
         * say. Many TVs manage only one or two in hardware.
         */
        fun decoderLimit(): Int = runCatching {
            android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { !it.isEncoder && it.supportedTypes.any { t -> t.equals("video/avc", true) } }
                .maxOfOrNull { it.getCapabilitiesForType("video/avc").maxSupportedInstances } ?: 0
        }.getOrDefault(0)
    }

    /** What a tile is doing, so the menu and the re-check know which ones need another go. */
    private enum class State { LOADING, PLAYING, OFFLINE, ENDED, FAILED, DECODER }

    private inner class Tile(var slug: String) {
        val frame = FrameLayout(this@MultiViewActivity)
        val video = PlayerView(this@MultiViewActivity)
        val label = TextView(this@MultiViewActivity)
        val status = TextView(this@MultiViewActivity)
        val loader = SwirlingLoader(this@MultiViewActivity)
        var player: ExoPlayer? = null
        var channel: com.diriktv.sidekick.data.ChannelInfo? = null
        var name = slug
        var retries = 0
        var state = State.LOADING
        /** When this tile last stopped working (offline, ended, failed), for [RECHECK_MS]. */
        var since = 0L

        init {
            video.useController = false
            video.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            video.setShutterBackgroundColor(0xFF000000.toInt())
            video.isFocusable = false
            frame.addView(video, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            frame.addView(loader, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER))
            status.setTextColor(getColor(R.color.text_secondary))
            status.textSize = 15f
            status.setPadding(dp(16), 0, dp(16), 0)
            status.font(AppFonts.Weight.REGULAR)
            status.gravity = Gravity.CENTER
            frame.addView(status, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            label.setTextColor(0xFFFFFFFF.toInt())
            label.textSize = 13f
            label.font(AppFonts.Weight.MEDIUM)
            label.setBackgroundResource(R.drawable.bg_chip_dark)
            label.setPadding(dp(8), dp(4), dp(8), dp(4))
            label.compoundDrawablePadding = dp(6)
            frame.addView(label, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
                setMargins(dp(10), dp(10), dp(10), dp(10))
            })
            frame.isFocusable = true
            frame.foreground = GradientDrawable().apply { setStroke(dp(3), 0x00000000); cornerRadius = dp(6).toFloat() }
            frame.setOnFocusChangeListener { _, has -> onTileFocus(this, has) }
            frame.setOnClickListener { openFull(this) }
        }

        /** The quality cap this tile plays at: smaller tiles need less. */
        fun cap(): Int = when {
            bigLayout && tiles.firstOrNull() === this -> 1080
            bigLayout -> 360
            tiles.size <= 2 -> 720
            else -> 480
        }

        /** The other tiles changed (one added or removed, the layout switched): adjust the cap in place, without restarting. */
        fun recap() {
            player?.let { p ->
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setMaxVideoSize(Int.MAX_VALUE, cap()).build()
                PlayerFactory.resizePreview(p, cap())
            }
        }

        fun start() {
            release()
            state = State.LOADING
            loader.setVisible(true)
            status.text = ""
            val lowLatency = Prefs(this@MultiViewActivity).lowLatency
            // No audio focus: the tiles would only take it from each other.
            val p = PlayerFactory.create(this@MultiViewActivity, maxHeight = cap(),
                leveler = LoudnessLeveler(Prefs(this@MultiViewActivity).loudnessEq), audioFocus = false)
            PlayerFactory.setLowLatency(p, lowLatency)
            PlayerFactory.steadyPreview(p, cap(), lowLatency)
            player = p
            video.player = p
            p.volume = if (frame.hasFocus()) 1f else 0f
            p.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    loader.setVisible(playbackState == Player.STATE_BUFFERING)
                    if (playbackState == Player.STATE_READY) {
                        retries = 0
                        state = State.PLAYING
                        status.text = ""
                    }
                    if (playbackState == Player.STATE_ENDED) showStatus(State.ENDED, getString(R.string.stream_ended))
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                        p.seekToDefaultPosition(); p.prepare(); return
                    }
                    // The TV ran out of video decoders: retrying won't help while the others play.
                    if (error.errorCode in 4000..4999 && tiles.count { it !== this@Tile && it.state == State.PLAYING } > 0) {
                        release()
                        val playing = tiles.count { it.state == State.PLAYING }
                        decoderLimitSeen = playing
                        return showStatus(State.DECODER,
                            resources.getQuantityString(R.plurals.multiview_decoder_limit, playing, playing))
                    }
                    if (++retries <= 3) frame.postDelayed({ if (player === p) start() }, 2000L * retries)
                    else showStatus(State.FAILED, getString(R.string.multiview_problem))
                }
            })
            lifecycleScope.launch {
                val c = runCatching { KickApi.channel(slug, maxAgeMs = 0) }.getOrNull()
                if (player !== p) return@launch
                channel = c
                name = c?.username ?: slug
                updateLabel()
                val url = c?.playbackUrl
                if (c == null) return@launch showStatus(State.FAILED, getString(R.string.multiview_load_error, slug))
                if (!c.isLive || url == null) return@launch showStatus(State.OFFLINE, getString(R.string.multiview_offline, c.username))
                p.setMediaItem(PlayerFactory.item(url, PlayerFactory.liveConfig(lowLatency), lowLatency = lowLatency))
                p.prepare()
                p.play()
                if (frame.hasFocus()) syncWatchTracker()
            }
        }

        fun showStatus(newState: State, text: String) {
            state = newState
            since = System.currentTimeMillis()
            loader.setVisible(false)
            status.text = text
        }

        fun updateLabel() {
            label.text = name
            val audible = frame.hasFocus()
            label.setCompoundDrawablesRelativeWithIntrinsicBounds(if (audible) R.drawable.ic_volume else 0, 0, 0, 0)
            label.compoundDrawableTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.kick_green))
        }

        fun release() {
            video.player = null
            player?.release()
            player = null
        }
    }

    private lateinit var grid: FrameLayout
    private val tiles = ArrayList<Tile>()
    private val sheet by lazy { OptionSheet(this) }
    private var stopped = false
    private lateinit var prefs: Prefs
    private val watchTracker = com.diriktv.sidekick.data.WatchTracker()
    /** One big stream (the first tile) with the others in a column beside it, instead of an even grid. */
    private var bigLayout = false
    /** Streams that played at once before the decoder ran out, if that happened here. */
    private var decoderLimitSeen = 0

    private val recheck = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            tiles.filter { it.state in setOf(State.OFFLINE, State.ENDED, State.FAILED) && now - it.since >= RECHECK_MS }
                .forEach { it.retries = 0; it.start() }
            grid.postDelayed(this, 15_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.diriktv.sidekick.ui.AppFonts.install(this)
        window.setBackgroundDrawableResource(android.R.color.black)
        grid = FrameLayout(this).apply { keepScreenOn = true; setBackgroundColor(0xFF000000.toInt()) }
        setContentView(grid)
        prefs = Prefs(this)
        bigLayout = prefs.multiViewBig
        val slugs = intent.getStringArrayListExtra(EXTRA_SLUGS).orEmpty().distinctBy { it.lowercase() }.take(MAX_STREAMS)
        if (slugs.isEmpty()) return finish()
        slugs.forEach { addTile(it, focus = false) }
        grid.post { tiles.firstOrNull()?.frame?.requestFocus() }
        hint()
    }

    private fun hint() {
        val t = TextView(this).apply {
            setText(R.string.multiview_hint)
            setTextColor(0xCCFFFFFF.toInt())
            textSize = 13f
            font(AppFonts.Weight.REGULAR)
            setBackgroundResource(R.drawable.bg_osd)
            setPadding(dp(18), dp(10), dp(18), dp(10))
        }
        grid.addView(t, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = dp(18)
        })
        t.postDelayed({ t.animate().alpha(0f).setDuration(400).withEndAction { grid.removeView(t) }.start() }, 6000)
    }

    /** [slug] is one of the streams on screen. */
    fun shows(slug: String) = tiles.any { it.slug.equals(slug, true) }

    private fun addTile(slug: String, focus: Boolean) {
        val tile = Tile(slug)
        tiles += tile
        grid.addView(tile.frame, 0)
        layoutTiles()
        // Only the new tile starts; the others keep playing and just take the new quality cap.
        tile.start()
        tiles.forEach { if (it !== tile) it.recap() }
        if (focus) tile.frame.requestFocus()
        remember()
    }

    private fun removeTile(tile: Tile) {
        val idx = tiles.indexOf(tile)
        tile.release()
        grid.removeView(tile.frame)
        tiles.remove(tile)
        if (tiles.size == 1) return openFull(tiles[0])
        layoutTiles()
        tiles.forEach { it.recap() }
        // A decoder freed up: a tile that couldn't get one tries again.
        tiles.filter { it.state == State.DECODER }.take(1).forEach { it.retries = 0; it.start() }
        tiles.getOrNull(idx.coerceAtMost(tiles.size - 1))?.frame?.requestFocus()
        remember()
    }

    /** Saves the set (and layout) so the player can offer it again. */
    private fun remember() {
        prefs.lastMultiView = tiles.map { it.slug }
        prefs.multiViewBig = bigLayout
    }

    /**
     * Two side by side, three or four in a 2×2 grid, each 16:9 and centered; or, in the big
     * layout, the first tile large on the left and the others stacked beside it.
     */
    private fun layoutTiles() {
        grid.post {
            val w = grid.width
            val h = grid.height
            if (w == 0 || h == 0) return@post layoutTiles()
            val gap = dp(6)
            if (bigLayout && tiles.size >= 2) {
                val others = tiles.size - 1
                // The side column: small tiles stacked, as wide as fits beside a 16:9 big tile.
                val smallH = (h - gap * (others + 1)) / others.coerceAtLeast(3)
                val smallW = smallH * 16 / 9
                val bigW = minOf(w - smallW - gap * 3, (h - gap * 2) * 16 / 9)
                val bigH = bigW * 9 / 16
                val left = (w - (bigW + gap + smallW)) / 2
                tiles.forEachIndexed { i, t ->
                    t.frame.layoutParams = if (i == 0) {
                        FrameLayout.LayoutParams(bigW, bigH).apply { leftMargin = left; topMargin = (h - bigH) / 2 }
                    } else {
                        val colH = smallH * others + gap * (others - 1)
                        FrameLayout.LayoutParams(smallW, smallH).apply {
                            leftMargin = left + bigW + gap
                            topMargin = (h - colH) / 2 + (i - 1) * (smallH + gap)
                        }
                    }
                }
                grid.requestLayout()
                return@post
            }
            val cols = 2
            val rows = if (tiles.size <= 2) 1 else 2
            val cellW = minOf((w - gap * (cols + 1)) / cols, ((h - gap * (rows + 1)) / rows) * 16 / 9)
            val cellH = cellW * 9 / 16
            val left = (w - (cellW * cols + gap * (cols - 1))) / 2
            val top = (h - (cellH * rows + gap * (rows - 1))) / 2
            tiles.forEachIndexed { i, t ->
                val r = i / cols
                // A lone tile on the bottom row sits centered.
                val lastAlone = tiles.size == 3 && i == 2
                val c = i % cols
                val x = if (lastAlone) (w - cellW) / 2 else left + c * (cellW + gap)
                t.frame.layoutParams = FrameLayout.LayoutParams(cellW, cellH).apply {
                    leftMargin = x
                    topMargin = top + r * (cellH + gap)
                }
            }
            grid.requestLayout()
        }
    }

    private fun onTileFocus(tile: Tile, has: Boolean) {
        (tile.frame.foreground as GradientDrawable).setStroke(dp(3), if (has) getColor(R.color.kick_green) else 0x00000000)
        tile.player?.volume = if (has) 1f else 0f
        tile.updateLabel()
        if (has) syncWatchTracker()
    }

    private fun syncWatchTracker() {
        val c = focusedTile()?.channel
        if (!stopped && !isFinishing && prefs.dropsAutoTrack && c != null && c.isLive) {
            watchTracker.start(lifecycleScope, c)
        } else {
            watchTracker.stop()
        }
    }

    private fun openFull(tile: Tile) {
        Nav.watchLive(this, tile.slug)
        finish()
    }

    private fun focusedTile() = tiles.firstOrNull { it.frame.hasFocus() } ?: tiles.firstOrNull()

    /** Why adding another stream might not work on this TV, if there's reason to think so. */
    private fun addWarning(): String? {
        val limit = decoderLimitSeen.takeIf { it > 0 } ?: decoderLimit().takeIf { it in 1..3 }
        return when {
            limit != null && tiles.size >= limit -> resources.getQuantityString(R.plurals.multiview_limit_warning, limit, limit)
            tiles.size >= 2 -> getString(R.string.multiview_quality_warning)
            else -> null
        }
    }

    private fun setBigLayout(on: Boolean) {
        bigLayout = on
        layoutTiles()
        tiles.forEach { it.recap() }
        remember()
    }

    private fun showMenu() {
        val tile = focusedTile() ?: return
        sheet.show(OptionSheet.Page(getString(R.string.multiview), eyebrow = resources.getQuantityString(R.plurals.multiview_streams, tiles.size, tiles.size), subtitle = tile.name) {
            buildList {
                if (tiles.size < MAX_STREAMS) {
                    add(OptionSheet.Item(getString(R.string.multiview_add), sub = addWarning(),
                        icon = R.drawable.ic_multiview, submenu = true) {
                        it.push(StreamPicker.page(this@MultiViewActivity, it, getString(R.string.multiview_add), exclude = tiles.map { t -> t.slug }.toSet()) { s ->
                            addTile(s.slug, focus = true)
                        })
                    })
                }
                add(OptionSheet.Item(getString(R.string.multiview_swap, tile.name), sub = getString(R.string.multiview_swap_about), icon = R.drawable.ic_refresh, submenu = true) {
                    it.push(StreamPicker.page(this@MultiViewActivity, it, getString(R.string.multiview_swap_title, tile.name), exclude = tiles.map { t -> t.slug }.toSet()) { s ->
                        tile.slug = s.slug
                        tile.name = s.slug
                        tile.retries = 0
                        tile.start()
                    })
                })
                add(OptionSheet.Item(getString(R.string.multiview_full_screen, tile.name), icon = R.drawable.ic_play) { it.dismiss(); openFull(tile) })
                if (bigLayout && tiles.firstOrNull() !== tile) {
                    add(OptionSheet.Item(getString(R.string.multiview_make_big, tile.name), icon = R.drawable.ic_layout) {
                        it.dismiss()
                        tiles.remove(tile)
                        tiles.add(0, tile)
                        setBigLayout(true)
                        tile.frame.requestFocus()
                    })
                }
                add(OptionSheet.Item(getString(R.string.multiview_layout), sub = getString(if (bigLayout) R.string.multiview_layout_big_about else R.string.multiview_layout_grid_about),
                    value = getString(if (bigLayout) R.string.multiview_layout_big else R.string.multiview_layout_grid), icon = R.drawable.ic_layout) {
                    // The focused stream becomes the big one.
                    if (!bigLayout && tiles.firstOrNull() !== tile) { tiles.remove(tile); tiles.add(0, tile) }
                    setBigLayout(!bigLayout)
                    it.refresh()
                })
                add(OptionSheet.Item(getString(if (tiles.size > 2) R.string.multiview_remove else R.string.multiview_remove_last, tile.name),
                    icon = R.drawable.ic_close) {
                    it.dismiss()
                    removeTile(tile)
                })
            }
        })
    }

    override fun onStart() {
        super.onStart()
        if (stopped) {
            stopped = false
            tiles.forEach { it.start() }
        }
        grid.removeCallbacks(recheck)
        grid.postDelayed(recheck, 15_000)
    }

    override fun onStop() {
        super.onStop()
        watchTracker.stop()
        // Live streams can't usefully pause; start fresh at the live edge when we come back.
        tiles.forEach { it.release() }
        stopped = true
        grid.removeCallbacks(recheck)
    }

    override fun onDestroy() {
        super.onDestroy()
        watchTracker.stop()
        tiles.forEach { it.release() }
    }

    // Overriding Activity.dispatchKeyEvent is standard; lint trips on AndroidX's restricted override of it.
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_UP) showMenu()
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
