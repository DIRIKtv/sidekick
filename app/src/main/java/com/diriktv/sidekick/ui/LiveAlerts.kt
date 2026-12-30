package com.diriktv.sidekick.ui

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import com.diriktv.sidekick.data.Follows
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
 * shows a banner when one goes live: ▶❚❚ opens it (OK in the player, while nothing else is on
 * screen), and in the player it's also at the top of ☰. Alerts can be muted per channel.
 * The player says on the same card that a Kick Drop is ready to claim (see [dropsReady]).
 */
object LiveAlerts : Application.ActivityLifecycleCallbacks {
    private const val INTERVAL_MS = 3 * 60_000L
    private const val FIRST_CHECK_MS = 15_000L
    private const val BANNER_MS = 12_000L
    private const val RECENT_MS = 5 * 60_000L
    private const val BANNER_WIDTH_DP = 400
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
        val eyebrow: Int, val title: String, val about: String, val button: Int,
        val picture: (ImageView) -> Unit, val open: (Activity) -> Unit,
    )

    private var card: Card? = null
    private var banner: WeakReference<View>? = null
    private var bannerOn: WeakReference<Activity>? = null
    private val bannerHide = Runnable { dismissBanner(animate = true) }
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
                    val fresh = live.filter { it.slug.lowercase() !in before && !it.slug.equals(watching, true) && it.slug.lowercase() !in muted }
                    if (fresh.isNotEmpty()) announce(fresh)
                }
                known = slugs
                knownVersion = Follows.version
            }
            if (resumed?.get() != null) schedule()
        }
    }

    private fun announce(streams: List<LiveStream>) {
        val s = streams.first()
        recent = s
        recentAt = System.currentTimeMillis()
        val act = resumed?.get() ?: return
        if (act is PlayerActivity && act.inPip) return
        showBanner(act, Card(
            eyebrow = R.string.alert_went_live,
            title = named(act, s.username, streams.size),
            about = Fmt.join(act, listOfNotNull(s.category, Fmt.cleanTitle(s.title).takeIf { it.isNotBlank() })),
            button = if (act is PlayerActivity) R.string.alert_watch_ok else R.string.alert_watch_play,
            picture = { it.loadAvatar(s.avatar, s.username) },
            open = { Nav.watchLive(it, s.slug) },
        ))
    }

    /** Kick Drops finished while watching and waiting to be claimed: OK goes to them ([open]). */
    fun dropsReady(act: PlayerActivity, rewards: List<DropReward>, open: () -> Unit) {
        val first = rewards.firstOrNull() ?: return
        showBanner(act, Card(
            eyebrow = R.string.drop_ready,
            title = named(act, first.title.resolve(act), rewards.size),
            about = act.getString(R.string.drop_ready_about),
            button = R.string.drop_ready_ok,
            picture = {
                it.setImageResource(R.drawable.ic_gift)
                it.imageTintList = android.content.res.ColorStateList.valueOf(0xFF0B0E0F.toInt())
                it.background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(act.getColor(R.color.kick_green))
                }
                it.setPadding(act.dp(16), act.dp(16), act.dp(16), act.dp(16))
            },
            open = { open() },
        ))
    }

    /** "ann", or "ann and 2 more" for [count] of them. */
    private fun named(act: Activity, first: String, count: Int) =
        if (count > 1) act.resources.getQuantityString(R.plurals.alert_and_more, count - 1, first, count - 1) else first

    // region banner

    private fun showBanner(act: Activity, c: Card) {
        dismissBanner(animate = false)
        card = c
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
                setColor(act.getColor(R.color.glass_solid))
                cornerRadius = act.dp(20).toFloat()
                setStroke(act.dp(1), act.getColor(R.color.kick_green_dim))
            }
            // The left padding leaves room for the avatar's rings, which the card would clip.
            setPadding(act.dp(RING_SPREAD_DP + 8), act.dp(18), act.dp(22), act.dp(18))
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
        }, line())
        texts.addView(TextView(act).apply {
            text = c.title
            setTextColor(act.getColor(R.color.text_primary))
            textSize = 20f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            font(AppFonts.Weight.MEDIUM)
        }, line().apply { topMargin = act.dp(2) })
        if (c.about.isNotEmpty()) texts.addView(TextView(act).apply {
            text = c.about
            setTextColor(act.getColor(R.color.text_secondary))
            textSize = 14f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            font(AppFonts.Weight.REGULAR)
        }, line().apply { topMargin = act.dp(2) })
        // What to press, drawn as a button.
        texts.addView(TextView(act).apply {
            setText(c.button)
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
        // Inside the TV's safe area: many TVs crop the outer few percent of the picture.
        decor.addView(v, FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
            setMargins(0, act.dp(SAFE_TOP_DP), act.dp(SAFE_SIDE_DP), 0)
        })
        banner = WeakReference(v)
        bannerOn = WeakReference(act)
        if (!act.motionOff()) {
            v.alpha = 0f
            v.translationX = act.dp(60).toFloat()
            v.animate().alpha(1f).translationX(0f).setDuration(320)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f)).start()
        }
        main.removeCallbacks(bannerHide)
        main.postDelayed(bannerHide, BANNER_MS)
    }

    private fun dismissBanner(animate: Boolean) {
        main.removeCallbacks(bannerHide)
        val v = banner?.get() ?: return
        banner = null
        val parent = v.parent as? ViewGroup ?: return
        if (animate) {
            v.animate().alpha(0f).translationX(v.width / 3f).setDuration(220).withEndAction { parent.removeView(v) }.start()
        } else {
            parent.removeView(v)
        }
    }

    /**
     * The banner's button: ▶❚❚ opens the announced stream (or drops) while it's up. In the player, where ▶❚❚
     * pauses, it's OK instead, but only while nothing else is on screen (OK would otherwise
     * bring up the controls).
     */
    private fun handleKey(act: Activity, event: KeyEvent): Boolean {
        if (banner?.get() == null || bannerOn?.get() !== act) return false
        val ok = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER
        val play = event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY
        val wanted = if (act is PlayerActivity) ok && act.quietForAlert else play
        if (!wanted) return false
        if (event.action == KeyEvent.ACTION_UP) {
            val c = card ?: return true
            dismissBanner(animate = false)
            c.open(act)
        }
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
    }

    override fun onActivityPaused(activity: Activity) {
        if (resumed?.get() === activity) resumed = null
        if (bannerOn?.get() === activity) dismissBanner(animate = false)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivityStarted(activity: Activity) {}
    override fun onActivityStopped(activity: Activity) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) {
        wrapped.remove(activity)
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
