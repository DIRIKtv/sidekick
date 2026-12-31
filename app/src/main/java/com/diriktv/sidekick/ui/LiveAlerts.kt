package com.diriktv.sidekick.ui

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.diriktv.sidekick.R
import com.diriktv.sidekick.data.DropReward
import com.diriktv.sidekick.data.Drops
import com.diriktv.sidekick.data.Follows
import com.diriktv.sidekick.data.KickApi
import com.diriktv.sidekick.data.LiveStream
import com.diriktv.sidekick.data.Prefs
import com.diriktv.sidekick.player.MultiViewActivity
import com.diriktv.sidekick.player.PlayerActivity
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * Go-live alerts, and the card they come on. While the app is open it rechecks followed channels every few minutes and
 * shows a banner when one goes live: ▶❚❚ opens it (OK in the player), and in the player it's also
 * at the top of ☰. A banner waits while a menu, a dialog or the player's controls are up, which
 * would cover it or take its button, and until you're done signing in. Alerts can be muted per channel.
 * The player says on the same card that a Kick Drop is ready to claim (see [dropsReady]).
 */
object LiveAlerts : Application.ActivityLifecycleCallbacks {
    private const val DROPS = "drops:"
    private const val INTERVAL_MS = 3 * 60_000L
    private const val FIRST_CHECK_MS = 15_000L
    private const val BANNER_MS = 12_000L
    private const val RECENT_MS = 5 * 60_000L
    /** On screen this long, a banner has been seen: it doesn't come back once something covers it. */
    private const val SEEN_MS = 6_000L
    /** How often a banner's turn, and whether anything is in its way, is looked at. */
    private const val TICK_MS = 200L
    /** A button pressed this soon was meant for what was there before the banner. */
    private const val KEY_GUARD_MS = 700L
    /** "Just went live" is only true of a stream this young. */
    private const val JUST_LIVE_MS = 10 * 60_000L
    private const val BANNER_WIDTH_DP = 400
    private const val SLIDE_DP = 60
    /** Around the banner for its shadow. */
    private const val SHADOW_DP = 24
    /** About 5% of a TV screen in from the edges, where overscan can't reach. */
    private const val SAFE_SIDE_DP = 48
    private const val SAFE_TOP_DP = 32
    /** How far the avatar's rings spread past it. */
    private const val RING_SPREAD_DP = 14

    private lateinit var app: Application
    private val main = Handler(Looper.getMainLooper())
    private val scope = MainScope()
    private var resumed: WeakReference<Activity>? = null
    private val wrapped = WeakHashMap<Activity, Boolean>()

    /** Live follows at the last check; null until the first check sets the baseline. */
    private var known: Set<String>? = null
    private var knownVersion = -1
    private var lastCheck = 0L
    private var scheduled = false
    private var checking = false

    private var recent: LiveStream? = null
    private var recentAt = 0L
    /** What a card says, and what its button does. */
    private class Card(
        /** The same thing isn't announced twice while its card waits. */
        val key: String,
        val eyebrow: Int,
        val title: (TextView, Int) -> CharSequence,
        val about: String,
        val button: (Activity) -> Int,
        val picture: (ImageView) -> Unit,
        /** False once there's no point any more, or on a screen it isn't for. */
        val fits: (Activity) -> Boolean = { true },
        /** Once it's been up long enough to read, or its button was pressed. */
        val onSeen: () -> Unit = {},
        val open: (Activity) -> Unit,
    ) {
        val expires = SystemClock.uptimeMillis() + RECENT_MS
        var left = BANNER_MS
    }

    /** Cards to show, one at a time; the first is on screen if [banner] is. */
    private val waiting = ArrayDeque<Card>()
    private var card: Card? = null
    private var banner: WeakReference<View>? = null
    private var bannerOn: WeakReference<Activity>? = null
    private var shownAt = 0L
    private var tickedAt = 0L
    /** The banner's button is down. */
    private var pressed = false
    private val tick = Runnable { step() }
    private val poll = Runnable { scheduled = false; check() }

    fun init(app: Application) {
        this.app = app
        app.registerActivityLifecycleCallbacks(this)
    }

    /** The latest alert from the last few minutes, unless it's the channel being watched. */
    fun recent(exclude: String?): LiveStream? = recent
        ?.takeIf { System.currentTimeMillis() - recentAt < RECENT_MS && !it.slug.equals(exclude, true) }

    private fun schedule() {
        if (scheduled) return
        scheduled = true
        val delay = if (lastCheck == 0L) FIRST_CHECK_MS else (lastCheck + INTERVAL_MS - System.currentTimeMillis()).coerceAtLeast(2_000)
        main.postDelayed(poll, delay)
    }

    private fun check() {
        if (resumed?.get() == null || checking) return
        if (!Prefs(app).liveAlerts) {
            // Start over when they're turned back on, so it doesn't announce everyone at once.
            known = null
            lastCheck = System.currentTimeMillis()
            schedule()
            return
        }
        checking = true
        scope.launch {
            val live = runCatching { Follows.liveNow(app, maxAgeMs = INTERVAL_MS - 15_000) }.getOrNull()
            checking = false
            lastCheck = System.currentTimeMillis()
            if (live != null) {
                val slugs = live.map { it.slug.lowercase() }.toSet()
                val before = known
                // A changed follow list resets the baseline (no alert for someone you just followed).
                if (before != null && knownVersion == Follows.version) {
                    val watching = PlayerActivity.currentSlug
                    val muted = Prefs(app).mutedAlerts
                    val fresh = live.filter {
                        it.slug.lowercase() !in before && !it.slug.equals(watching, true) && it.slug.lowercase() !in muted && justStarted(it)
                    }
                    if (fresh.isNotEmpty()) announce(fresh)
                }
                known = slugs
                knownVersion = Follows.version
            }
            if (resumed?.get() != null) schedule()
        }
    }

    /**
     * New to the list isn't always new: a lookup that failed last time, or hours in the
     * background, also bring in streams that have been on for a while.
     */
    private fun justStarted(s: LiveStream) =
        Fmt.parseUtc(s.startTime)?.let { KickApi.serverNowMs() - it < JUST_LIVE_MS } ?: true

    private fun announce(streams: List<LiveStream>) {
        val s = streams.first()
        recent = s
        recentAt = System.currentTimeMillis()
        enqueue(Card(
            key = "live:${s.slug.lowercase()}",
            eyebrow = R.string.alert_went_live,
            title = { v, room -> named(v, room, s.username, streams.size, R.plurals.alert_and_more) },
            about = Fmt.join(app, listOfNotNull(s.category, Fmt.cleanTitle(s.title)).filter { it.isNotBlank() }),
            button = { if (it is PlayerActivity) R.string.alert_watch_ok else R.string.alert_watch_play },
            picture = { it.loadAvatar(s.avatar, s.username) },
            fits = { !s.slug.equals(PlayerActivity.currentSlug, true) && (it as? MultiViewActivity)?.shows(s.slug) != true },
            open = { Nav.watchLive(it, s.slug) },
        ))
    }

    /**
     * Kick Drops finished while watching and waiting to be claimed: OK goes to them ([open]).
     * [onSeen] once the viewer has had time to see it.
     */
    fun dropsReady(act: PlayerActivity, rewards: List<DropReward>, onSeen: () -> Unit, open: () -> Unit) {
        val first = rewards.firstOrNull() ?: return
        val ids = rewards.map { it.id }.toSet()
        // Says it better than one that hasn't had its turn yet.
        waiting.removeAll { it.key.startsWith(DROPS) && it !== card }
        enqueue(Card(
            key = "$DROPS$ids",
            eyebrow = R.string.drop_ready,
            title = { v, room -> named(v, room, first.title.resolve(act), rewards.size, R.plurals.drop_and_more) },
            about = act.getString(R.string.drop_ready_about),
            button = { R.string.drop_ready_ok },
            picture = {
                it.setImageResource(R.drawable.ic_gift)
                it.imageTintList = android.content.res.ColorStateList.valueOf(0xFF0B0E0F.toInt())
                it.background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(act.getColor(R.color.kick_green))
                }
                it.setPadding(act.dp(16), act.dp(16), act.dp(16), act.dp(16))
            },
            // Not once they've been claimed, here or on the phone.
            fits = { it === act && Drops.readyRewards().any { (_, r) -> r.id in ids } },
            onSeen = onSeen,
            open = { open() },
        ))
    }

    /** "ann", or "ann and 2 more" for [count] of them. A name too long for [room] is what gets shortened, not the rest. */
    private fun named(v: TextView, room: Int, first: String, count: Int, more: Int): CharSequence {
        if (count < 2) return first
        fun line(name: CharSequence) = v.resources.getQuantityString(more, count - 1, name, count - 1)
        val whole = line(first)
        val over = v.paint.measureText(whole) - room
        if (over <= 0) return whole
        val name = v.paint.measureText(first) - over - v.context.dp(4)
        return line(TextUtils.ellipsize(first, v.paint, name.coerceAtLeast(0f), TextUtils.TruncateAt.END))
    }

    // region turns

    private fun enqueue(c: Card) {
        if (waiting.any { it.key == c.key }) return
        waiting += c
        step()
    }

    private fun done(c: Card) {
        waiting.remove(c)
        c.onSeen()
    }

    /** The banner is over [act]'s top corner. */
    fun covers(act: Activity) = banner?.get() != null && bannerOn?.get() === act

    /** Nothing is in front of [act], or about to take the banner's button. */
    private fun clear(act: Activity) = act.hasWindowFocus() && when (act) {
        is PlayerActivity -> !act.inPip && act.quietForAlert
        // It would sit on the code to scan.
        is LoginActivity -> false
        else -> true
    }

    /** Shows the next card once it can be seen, and takes it away when its time is up or something comes in front. */
    private fun step() {
        main.removeCallbacks(tick)
        val now = SystemClock.uptimeMillis()
        val act = resumed?.get()
        val showing = card?.takeIf { banner?.get() != null }
        if (showing != null) {
            showing.left -= now - tickedAt
            val free = act != null && bannerOn?.get() === act && clear(act)
            if (!free || showing.left <= 0) {
                if (showing.left <= BANNER_MS - SEEN_MS) done(showing)
                dismissBanner(animate = act != null)
            }
        }
        tickedAt = now
        waiting.removeAll { now > it.expires && it !== card }
        // Picks up again in onActivityResumed.
        if (act == null || waiting.isEmpty()) return
        if (banner?.get() == null && clear(act)) waiting.firstOrNull { it.fits(act) }?.let { showBanner(act, it) }
        main.postDelayed(tick, TICK_MS)
    }

    // endregion

    // region banner

    private fun showBanner(act: Activity, c: Card) {
        card = c
        shownAt = SystemClock.uptimeMillis()
        pressed = false
        // A fixed width, so the card is the same size whatever the names and titles are (sized to
        // its text, it came out narrow with the title cut to a few letters). Narrower only on a
        // screen too small for it.
        val screen = act.resources.displayMetrics.widthPixels
        val width = minOf(act.dp(BANNER_WIDTH_DP), screen - act.dp(SAFE_SIDE_DP) * 2)
        val v = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
            background = android.graphics.drawable.GradientDrawable().apply {
                // Solid: chat or the picture showing through makes it hard to read.
                setColor(act.getColor(R.color.glass_solid) or 0xFF000000.toInt())
                cornerRadius = act.dp(20).toFloat()
                setStroke(act.dp(1), act.getColor(R.color.kick_green_dim))
            }
            // The left padding leaves room for the avatar's rings, which the card would clip.
            setPadding(act.dp(RING_SPREAD_DP + 8), act.dp(16), act.dp(22), act.dp(18))
            elevation = act.dp(12).toFloat()
            isFocusable = false
        }
        // The picture sends out a few green rings as the alert arrives, like a beacon.
        val avatar = FrameLayout(act).apply { clipChildren = false }
        avatar.addView(PulseRing(act, act.dp(RING_SPREAD_DP).toFloat()), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        avatar.addView(ImageView(act).apply(c.picture), FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        v.clipChildren = false
        v.clipToPadding = false
        v.addView(avatar, LinearLayout.LayoutParams(act.dp(64), act.dp(64)).apply { marginEnd = act.dp(18) })
        val texts = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val line = { LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) }
        texts.addView(TextView(act).apply {
            setText(c.eyebrow)
            setTextColor(act.getColor(R.color.kick_green))
            textSize = 12f
            letterSpacing = Fmt.spacing(context, 0.08f)
            font(AppFonts.Weight.MEDIUM)
            room()
        }, line())
        texts.addView(TextView(act).apply {
            setTextColor(act.getColor(R.color.text_primary))
            textSize = 20f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            font(AppFonts.Weight.MEDIUM)
            text = c.title(this, width - v.paddingLeft - v.paddingRight - act.dp(64 + 18))
            room()
        }, line())
        if (c.about.isNotEmpty()) texts.addView(TextView(act).apply {
            text = c.about
            setTextColor(act.getColor(R.color.text_secondary))
            textSize = 14f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            font(AppFonts.Weight.REGULAR)
            room()
        }, line())
        // What to press, drawn as a button.
        texts.addView(TextView(act).apply {
            setText(c.button(act))
            setTextColor(0xFF000000.toInt())
            textSize = 13f
            font(AppFonts.Weight.BOLD)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(act.getColor(R.color.kick_green)); cornerRadius = act.dp(14).toFloat()
            }
            setPadding(act.dp(12), act.dp(5), act.dp(12), act.dp(5))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = act.dp(10) })
        v.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val decor = act.window.decorView as? FrameLayout ?: return
        // Inside the TV's safe area: many TVs crop the outer few percent of the picture. The card
        // slides in within a slot that counts as drawn all over: what's drawn over the player's
        // video is worked out before the card has moved, and the rest of it would stay invisible.
        val slot = FrameLayout(act).apply {
            setWillNotDraw(false)
            clipChildren = false
            clipToPadding = false
            setPadding(act.dp(SHADOW_DP), act.dp(SAFE_TOP_DP), act.dp(SAFE_SIDE_DP), act.dp(SHADOW_DP))
            addView(v, FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        decor.addView(slot, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))
        banner = WeakReference(v)
        bannerOn = WeakReference(act)
        // The corner clock makes room.
        (act as? PlayerActivity)?.controls?.updateIdleClock()
        if (!act.motionOff()) {
            v.alpha = 0f
            v.translationX = act.dp(SLIDE_DP).toFloat()
            v.animate().alpha(1f).translationX(0f).setDuration(320)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f)).start()
        }
    }

    /**
     * Pins a line to the picture's side whatever script it's in, with the gap above it inside: the
     * marks on tall Arabic letters reach up there, and would be cut off.
     */
    private fun TextView.room() {
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        setPadding(0, context.dp(2), 0, 0)
    }

    private fun dismissBanner(animate: Boolean) {
        val v = banner?.get() ?: return
        banner = null
        card = null
        val slot = v.parent as? View ?: return
        val decor = slot.parent as? ViewGroup ?: return
        if (animate) {
            v.animate().alpha(0f).translationX(v.width / 3f).setDuration(220).withEndAction { decor.removeView(slot) }.start()
        } else {
            decor.removeView(slot)
        }
    }

    /**
     * The banner's button: ▶❚❚ opens the announced stream (or drops) while it's up. In the player, where ▶❚❚
     * pauses, it's OK instead, but only while nothing else is on screen (OK would otherwise
     * bring up the controls).
     */
    private fun handleKey(act: Activity, event: KeyEvent): Boolean {
        val ok = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
        val play = event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY
        if (!(if (act is PlayerActivity) ok else play)) return false
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.repeatCount > 0) return pressed
            pressed = covers(act) && clear(act) && SystemClock.uptimeMillis() - shownAt > KEY_GUARD_MS
            return pressed
        }
        // Only a press that began on the banner: letting go of OK after it closed something doesn't count.
        if (!pressed) return false
        pressed = false
        val c = card?.takeIf { covers(act) } ?: return true
        done(c)
        dismissBanner(animate = false)
        c.open(act)
        return true
    }

    // endregion

    // region lifecycle

    override fun onActivityResumed(activity: Activity) {
        resumed = WeakReference(activity)
        if (wrapped.put(activity, true) == null) {
            val original = activity.window.callback
            activity.window.callback = object : Window.Callback by original {
                override fun dispatchKeyEvent(event: KeyEvent): Boolean =
                    handleKey(activity, event) || original.dispatchKeyEvent(event)
            }
        }
        schedule()
        main.removeCallbacks(tick)
        // Once it has settled in, so a card doesn't come in along with the screen.
        if (waiting.isNotEmpty()) main.postDelayed(tick, KEY_GUARD_MS)
    }

    override fun onActivityPaused(activity: Activity) {
        if (resumed?.get() === activity) resumed = null
        // Carries on over the next screen, unless it's been up long enough.
        if (covers(activity)) step()
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {
        wrapped.remove(activity)
        if (activity is PlayerActivity) waiting.removeAll { it.key.startsWith(DROPS) }
    }

    // endregion
}

/** Green rings spreading from behind an avatar, three times over, then still. */
private class PulseRing(context: android.content.Context, private val spread: Float) : android.view.View(context) {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE
        strokeWidth = context.dp(2).toFloat()
        color = context.getColor(R.color.kick_green)
    }
    private val born = android.os.SystemClock.uptimeMillis()

    override fun onDraw(canvas: android.graphics.Canvas) {
        if (context.motionOff()) return
        val age = android.os.SystemClock.uptimeMillis() - born - 250
        if (age < 0) { postInvalidateOnAnimation(); return }
        val r0 = width / 2f
        var running = false
        for (i in 0 until 3) {
            val t = (age - i * 420L) / 900f
            if (t < 0f) { running = true; continue }
            if (t > 1f) continue
            running = true
            paint.alpha = (220 * (1 - t)).toInt()
            canvas.drawCircle(width / 2f, height / 2f, r0 + spread * (1 - (1 - t) * (1 - t)), paint)
        }
        if (running) postInvalidateOnAnimation()
    }
}
