package com.diriktv.sidekick.ui

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.recyclerview.widget.RecyclerView
import coil3.load
import coil3.request.crossfade
import coil3.request.error
import coil3.request.fallback
import coil3.request.transformations
import coil3.transform.CircleCropTransformation
import com.diriktv.sidekick.R
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Main content area. Sends LEFT presses that would leave it to the active nav item. */
class ContentFrame @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    FrameLayout(context, attrs) {
    var leftExit: (() -> View?)? = null

    override fun focusSearch(focused: View?, direction: Int): View? {
        val result = super.focusSearch(focused, direction)
        if (direction == View.FOCUS_LEFT && (result == null || !isDescendant(result))) {
            return leftExit?.invoke() ?: result
        }
        return result
    }

    private fun isDescendant(v: View): Boolean {
        var p = v.parent
        while (p != null) {
            if (p === this) return true
            p = p.parent
        }
        return false
    }
}

/**
 * A list that remembers which item last had focus. When focus comes in from outside (another
 * row, the side menu), that item is the only way in, so rows don't pick whichever card happens
 * to sit nearest; until something is focused it's the first item.
 */
open class MemoryRecyclerView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    RecyclerView(context, attrs) {
    /** Adapter position of the item that last held focus. */
    var lastFocused = 0
    /** Told whenever [lastFocused] changes (rows keep it across view recycling). */
    var onFocusedPosition: ((Int) -> Unit)? = null

    override fun requestChildFocus(child: View?, focused: View?) {
        super.requestChildFocus(child, focused)
        val pos = child?.let { getChildAdapterPosition(it) } ?: NO_POSITION
        if (pos != NO_POSITION && pos != lastFocused) {
            lastFocused = pos
            onFocusedPosition?.invoke(pos)
        }
    }

    private fun entry(): View? {
        val lm = layoutManager ?: return null
        return lm.findViewByPosition(lastFocused)
            ?: (0 until childCount).map { getChildAt(it) }.minByOrNull { getChildAdapterPosition(it).let { p -> if (p < 0) Int.MAX_VALUE else p } }
    }

    override fun addFocusables(views: ArrayList<View>, direction: Int, focusableMode: Int) {
        if (!hasFocus() && descendantFocusability != FOCUS_BLOCK_DESCENDANTS) {
            val e = entry()
            if (e != null) {
                val before = views.size
                e.addFocusables(views, direction, focusableMode)
                if (views.size > before) return
            }
        }
        super.addFocusables(views, direction, focusableMode)
    }

    override fun onRequestFocusInDescendants(direction: Int, previouslyFocusedRect: android.graphics.Rect?): Boolean {
        entry()?.let { if (it.requestFocus(direction, previouslyFocusedRect)) return true }
        return super.onRequestFocusInDescendants(direction, previouslyFocusedRect)
    }
}

/** Horizontal row that keeps focus inside itself at either end instead of jumping to another row. */
class HRecyclerView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    MemoryRecyclerView(context, attrs) {
    /** When true, LEFT at the first item may leave the row (towards the nav rail). */
    var allowLeftExit = true

    private fun atStart(focused: View?) =
        focused != null && findContainingViewHolder(focused)?.bindingAdapterPosition == 0

    override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
        if (event == null) return super.dispatchKeyEvent(event)
        // Holding LEFT stops at the first item; it takes a fresh press to leave the row.
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT && event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount > 0 && atStart(findFocus())) return true
        return super.dispatchKeyEvent(event)
    }

    override fun focusSearch(focused: View?, direction: Int): View? {
        val result = super.focusSearch(focused, direction)
        if (focused != null && (direction == View.FOCUS_RIGHT || direction == View.FOCUS_LEFT)) {
            val inside = result != null && findContainingItemView(result) != null
            if (!inside) {
                if (direction == View.FOCUS_LEFT && allowLeftExit && atStart(focused)) {
                    // Out to the side, never sideways into another row (the side menu takes over).
                    var p = result?.parent
                    while (p != null) {
                        if (p is HRecyclerView) return null
                        p = p.parent
                    }
                    return result
                }
                return focused
            }
        }
        return result
    }
}

/**
 * ImageView that sizes its height from its width. Its size never depends on the image, so
 * swapping drawables doesn't request a layout (which would ripple through every list on screen).
 */
class AspectImageView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    ImageView(context, attrs) {
    /** height / width */
    var ratio: Float = 9f / 16f
        set(value) { field = value; requestLayout() }

    private var settingDrawable = false

    override fun setImageDrawable(drawable: android.graphics.drawable.Drawable?) {
        settingDrawable = true
        super.setImageDrawable(drawable)
        settingDrawable = false
    }

    override fun requestLayout() {
        if (!settingDrawable) super.requestLayout()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (w * ratio).toInt()
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
        )
    }
}

/** Gentle zoom on focus, the standard TV affordance. */
fun View.focusZoom(scale: Float = 1.06f, extra: ((Boolean) -> Unit)? = null) {
    setOnFocusChangeListener { v, hasFocus ->
        val s = if (hasFocus) scale else 1f
        v.animate().scaleX(s).scaleY(s).translationZ(if (hasFocus) 8f else 0f).setDuration(140).start()
        extra?.invoke(hasFocus)
    }
}

/**
 * A card image. [live] thumbnails keep the same address all broadcast while the picture behind it
 * changes (the server says to re-check after 90s), but the image cache keys on the address and
 * ignores that: live ones are keyed by the address plus a few-minute time slot, so a card shows a
 * picture at most [Img.LIVE_THUMB_MS] old.
 */
fun ImageView.loadThumb(url: String?, live: Boolean = false) {
    load(url) {
        crossfade(150)
        if (live && url != null) {
            val key = "$url#${System.currentTimeMillis() / Img.LIVE_THUMB_MS}"
            memoryCacheKey(key)
            diskCacheKey(key)
        }
    }
}

/** A round avatar; channels without a picture (or one that won't load) get their initial on a colored disc. */
fun ImageView.loadAvatar(url: String?, name: String? = null) {
    val letter = name?.takeIf { it.isNotBlank() }?.let { LetterAvatar(context, it) }
    load(url) {
        crossfade(150)
        transformations(CircleCropTransformation())
        if (letter != null) {
            error(letter)
            fallback(letter)
        }
    }
}

/** A disc in a color picked from the name, with its first letter. */
class LetterAvatar(context: Context, name: String) : android.graphics.drawable.Drawable() {
    private val letter = name.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "?"
    private val disc = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = COLORS[(name.lowercase().hashCode() and 0x7fffffff) % COLORS.size]
    }
    private val text = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textAlign = android.graphics.Paint.Align.CENTER
        typeface = AppFonts.get(context, AppFonts.Weight.BOLD)
    }

    override fun draw(canvas: android.graphics.Canvas) {
        val b = bounds
        val r = minOf(b.width(), b.height()) / 2f
        canvas.drawCircle(b.exactCenterX(), b.exactCenterY(), r, disc)
        text.textSize = r * 0.95f
        canvas.drawText(letter, b.exactCenterX(), b.exactCenterY() - (text.ascent() + text.descent()) / 2, text)
    }

    override fun setAlpha(alpha: Int) { disc.alpha = alpha; text.alpha = alpha }
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { disc.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT

    private companion object {
        val COLORS = intArrayOf(
            0xFF2E7D32.toInt(), 0xFF1565C0.toInt(), 0xFF6A1B9A.toInt(), 0xFFAD1457.toInt(),
            0xFFEF6C00.toInt(), 0xFF00838F.toInt(), 0xFF4527A0.toInt(), 0xFF5D4037.toInt(),
        )
    }
}

/**
 * A slow drift: the image eases in from its normal size to a little larger over [durationMs],
 * towards a corner that changes with [seed], so a banner never sits completely still.
 */
fun View.kenBurns(seed: Int, durationMs: Long = 14_000) {
    animate().cancel()
    scaleX = 1f
    scaleY = 1f
    if (context.motionOff()) return
    post {
        pivotX = if (seed % 2 == 0) width * 0.25f else width * 0.75f
        pivotY = if (seed % 3 == 0) height * 0.3f else height * 0.65f
        animate().scaleX(1.09f).scaleY(1.09f).setDuration(durationMs)
            .setInterpolator(android.view.animation.LinearInterpolator()).start()
    }
}

/** Puts loading outlines where this spinner sits (same parent, filling it) and returns them. */
fun View.replaceWithSkeleton(columns: Int, ratio: Float = 9f / 16f, captions: Boolean = true): View {
    val parent = parent as ViewGroup
    val i = parent.indexOfChild(this)
    parent.removeView(this)
    val s = SkeletonView(context, columns, ratio, captions).apply { visibility = this@replaceWithSkeleton.visibility }
    parent.addView(s, i, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    return s
}

fun View.setVisible(visible: Boolean) {
    visibility = if (visible) View.VISIBLE else View.GONE
}

/** Fades (and optionally lifts) a view into place. Safe to call on an already-visible view. */
fun View.fadeIn(duration: Long = 200, fromY: Float = 0f, delay: Long = 0) {
    animate().cancel()
    if (visibility != View.VISIBLE) {
        alpha = 0f
        translationY = fromY
        visibility = View.VISIBLE
    }
    animate().alpha(1f).translationY(0f).setStartDelay(delay).setDuration(duration)
        .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
}

/** Fades a view out, then removes it from layout. */
fun View.fadeOut(duration: Long = 160, toY: Float = 0f) {
    if (visibility != View.VISIBLE) return
    animate().cancel()
    animate().alpha(0f).translationY(toY).setStartDelay(0).setDuration(duration).withEndAction {
        visibility = View.GONE
        alpha = 1f
        translationY = 0f
    }.start()
}

fun ViewGroup.inflate(layout: Int): View =
    android.view.LayoutInflater.from(context).inflate(layout, this, false)

object Img {
    private val sizeRegex = Regex("""/(160|360|480|720|1080)\.webp(\?.*)?$""")

    /** Set at startup on TVs with little memory: card images come in a size smaller. */
    @Volatile var lowMemory = false

    /** How old a live thumbnail on a card can get before it's fetched again. */
    const val LIVE_THUMB_MS = 3 * 60_000L

    /** Kick thumbnails exist at 160/360/480/720/1080 px wide; ask for the one that fits. */
    fun thumb(url: String?, width: Int = 480): String? =
        url?.replace(sizeRegex, "/${if (lowMemory && width == 480) 360 else width}.webp")

    /** From an HTML srcset, the smallest image at least [minWidth] px wide. */
    fun fromSrcset(srcset: String?, minWidth: Int): String? {
        val options = srcset.orEmpty().split(',').mapNotNull { part ->
            val bits = part.trim().split(' ')
            val w = bits.getOrNull(1)?.removeSuffix("w")?.toIntOrNull() ?: return@mapNotNull null
            bits[0] to w
        }.sortedBy { it.second }
        return (options.firstOrNull { it.second >= minWidth } ?: options.lastOrNull())?.first
    }
}

object Fmt {
    /** "12 MB", "640 KB". */
    fun bytes(c: Context, n: Long): String = when {
        n >= 1_073_741_824 -> c.getString(R.string.size_gb, decimal(n / 1_073_741_824.0))
        n >= 1_048_576 -> c.getString(R.string.size_mb, number((n + 524_288) / 1_048_576))
        n >= 1024 -> c.getString(R.string.size_kb, number((n + 512) / 1024))
        else -> c.resources.getQuantityString(R.plurals.size_bytes, n.toInt(), n.toInt())
    }

    /** [n] the way the TV's language writes numbers. */
    fun number(n: Long): String = NumberFormat.getInstance().format(n)

    /** [n] with one decimal, or [min] if that's fewer when it's a round number. */
    fun decimal(n: Double, min: Int = 1): String = NumberFormat.getInstance().apply {
        minimumFractionDigits = min
        maximumFractionDigits = 1
    }.format(n)

    /** "45%"; [n] is 0 to 100. */
    fun percent(n: Int): String = NumberFormat.getPercentInstance().format(n / 100.0)

    /** "845", "12.3K", "1.2M". */
    fun count(c: Context, n: Int): String = when {
        n >= 1_000_000 -> c.getString(R.string.count_millions, decimal(n / 1_000_000.0, min = 0))
        n >= 1_000 -> c.getString(R.string.count_thousands, decimal(n / 1_000.0, min = 0))
        else -> number(n.toLong())
    }

    /**
     * The number whose plural goes with [count]'s text. "1.2M" reads as so many million whatever
     * the digits it leaves out are, and languages such as Arabic and Portuguese care.
     */
    internal fun shown(n: Int): Int = when {
        n >= 1_000_000 -> 1_000_000
        n >= 1_000 -> 1_000
        else -> n
    }

    /** Whether Sidekick's text is in a language read from right to left. The layout itself stays as it is. */
    fun rtl(c: Context): Boolean = android.text.TextUtils.getLayoutDirectionFromLocale(
        Locale.forLanguageTag(c.getString(R.string.translation_language))) == View.LAYOUT_DIRECTION_RTL

    /** [parts] in one line with [by] between them, in reading order whatever scripts they're in. */
    fun join(c: Context, parts: List<String>, by: String = " • "): String = join(parts, by, rtl(c))

    /**
     * A channel's Latin name first would turn an Arabic line around, and two in a row would swap
     * places. Marks that count as Arabic letters, at the start and around each [by], prevent both.
     * (Isolating each part is the newer way, but Android 11 jumbles the words inside.)
     */
    internal fun join(parts: List<String>, by: String, rtl: Boolean): String =
        if (!rtl || parts.size < 2) parts.joinToString(by)
        else parts.joinToString("\u200F$by\u200F", prefix = "\u200F")

    /** Letter spacing for headings; none where it would pull joined letters apart. */
    fun spacing(c: Context, em: Float): Float = if (rtl(c)) 0f else em

    /**
     * [text] in capitals, for the small headings above titles. They mix words with names: Turkish
     * capitals would turn "Kick" into "KİCK", so there it stays as it is. Goes by the language the
     * text is in, which isn't the TV's when Sidekick doesn't have that one.
     */
    fun caps(c: Context, text: String): String {
        val locale = Locale.forLanguageTag(c.getString(R.string.translation_language))
        return if (locale.language == "tr") text else text.uppercase(locale)
    }

    fun viewers(c: Context, n: Int): String = c.resources.getQuantityString(R.plurals.viewers, shown(n), count(c, n))

    fun followers(c: Context, n: Int): String = c.resources.getQuantityString(R.plurals.followers, shown(n), count(c, n))

    fun views(c: Context, n: Int): String = c.resources.getQuantityString(R.plurals.views, shown(n), count(c, n))

    fun time(ms: Long): String {
        val total = (ms.coerceAtLeast(0) / 1000)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format(Locale.getDefault(), "%d:%02d:%02d", h, m, s)
        else String.format(Locale.getDefault(), "%d:%02d", m, s)
    }

    /** "Oct 20" in the order and words of the TV's language. [skeleton] says which parts: "MMMd". */
    fun date(ms: Long, skeleton: String): String =
        SimpleDateFormat(android.text.format.DateFormat.getBestDateTimePattern(Locale.getDefault(), skeleton), Locale.getDefault())
            .format(java.util.Date(ms))

    /** Kick returns either ISO "2026-10-20T19:22:23Z" or "2026-10-20 19:22:23", both UTC. */
    fun parseUtc(s: String?): Long? {
        if (s.isNullOrBlank()) return null
        val clean = s.replace('T', ' ').removeSuffix("Z").substringBefore('.').substringBefore('+')
        return try {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.parse(clean)?.time
        } catch (e: Exception) {
            null
        }
    }

    fun uptime(start: String?): String? {
        val t = parseUtc(start) ?: return null
        return time(System.currentTimeMillis() - t)
    }

    /** "6h 53m" (or "12m") since [start]. */
    fun uptimeShort(c: Context, start: String?): String? {
        val t = parseUtc(start) ?: return null
        return hoursMinutes(c, System.currentTimeMillis() - t)
    }

    /** "6h 53m" or "12m". */
    fun hoursMinutes(c: Context, ms: Long): String {
        val mins = (ms / 60000).coerceAtLeast(0).toInt()
        return if (mins >= 60) c.getString(R.string.duration_hours_minutes, mins / 60, mins % 60)
            else c.getString(R.string.duration_minutes, mins)
    }

    /**
     * A stream title tidied for a headline: links dropped, "|" dividers turned into dots and any
     * left dangling at either end removed. Emoji newer than the TV, which it draws as empty
     * boxes, go too.
     */
    fun cleanTitle(title: String?): String {
        if (title.isNullOrBlank()) return ""
        val shown = withoutBoxes(title) { cp -> glyphs.getOrPut(cp) { glyphPaint.hasGlyph(String(Character.toChars(cp))) } }
        val parts = shown
            .replace(Regex("""(https?://|www\.)\S+""", RegexOption.IGNORE_CASE), " ")
            .split('|', '│', '┃')
            .map { it.replace(Regex("""\s+"""), " ").trim() }
            .filter { it.isNotEmpty() }
        return parts.joinToString("  ·  ").ifEmpty { shown.trim() }
    }

    private val glyphPaint by lazy { android.graphics.Paint() }
    private val glyphs = java.util.concurrent.ConcurrentHashMap<Int, Boolean>()

    /** [text] with a space for each emoji that isn't [drawable], along with what modifies it (skin tone, joiner). */
    internal fun withoutBoxes(text: String, drawable: (Int) -> Boolean): String {
        if (text.none { it.isHighSurrogate() }) return text
        val out = StringBuilder(text.length)
        var dropped = false
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (dropped && (cp == 0x200D || cp == 0xFE0F || cp in 0x1F3FB..0x1F3FF)) continue
            dropped = cp >= 0x1F000 && !drawable(cp)
            if (dropped) out.append(' ') else out.appendCodePoint(cp)
        }
        return out.toString()
    }

    fun ago(c: Context, date: String?): String = parseUtc(date)?.let { ago(c, it) } ?: ""

    fun ago(c: Context, t: Long): String {
        val mins = ((System.currentTimeMillis() - t) / 60000).toInt()
        return when {
            mins < 1 -> c.getString(R.string.ago_now)
            mins < 60 -> c.getString(R.string.ago_minutes, mins)
            mins < 60 * 24 -> c.getString(R.string.ago_hours, mins / 60)
            mins < 60 * 24 * 30 -> c.getString(R.string.ago_days, mins / (60 * 24))
            else -> (mins / (60 * 24 * 30)).let { c.resources.getQuantityString(R.plurals.ago_months, it, it) }
        }
    }
}

/** A 64-bit hash of [key] for RecyclerView stable ids (FNV-1a; collisions are vanishingly rare). */
fun stableId(key: String): Long {
    var h = -0x340d631b7bdddcdbL
    for (c in key) {
        h = h xor c.code.toLong()
        h *= 0x100000001b3L
    }
    return h
}

/**
 * An icon with a small count bubble on its top-right corner (live follows on the Following
 * heart). Tint goes to the icon only, so the bubble keeps its own colors in every state.
 */
class BadgedIcon(
    private val icon: android.graphics.drawable.Drawable,
    private val count: String,
    fill: Int,
    tf: android.graphics.Typeface,
    /** Just a small dot, no number. */
    private val dot: Boolean = false,
    textColor: Int = 0xFFFFFFFF.toInt(),
) : android.graphics.drawable.Drawable() {
    private val bg = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = fill }
    private val text = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = textColor
        typeface = tf
        textAlign = android.graphics.Paint.Align.CENTER
    }
    private val rect = android.graphics.RectF()

    override fun draw(canvas: android.graphics.Canvas) {
        icon.bounds = bounds
        icon.draw(canvas)
        val b = bounds
        val h = b.height() * (if (dot) 0.34f else 0.62f)
        text.textSize = h * 0.72f
        val w = maxOf(h, text.measureText(count) + h * 0.5f)
        val right = b.right + h * (if (dot) 0.15f else 0.38f)
        val top = b.top - h * (if (dot) 0.05f else 0.3f)
        rect.set(right - w, top, right, top + h)
        canvas.drawRoundRect(rect, h / 2, h / 2, bg)
        if (!dot) canvas.drawText(count, rect.centerX(), rect.centerY() - (text.ascent() + text.descent()) / 2, text)
    }

    override fun getIntrinsicWidth() = icon.intrinsicWidth
    override fun getIntrinsicHeight() = icon.intrinsicHeight
    override fun isStateful() = icon.isStateful
    override fun onStateChange(state: IntArray): Boolean = icon.setState(state).also { invalidateSelf() }
    override fun setTintList(tint: android.content.res.ColorStateList?) = icon.setTintList(tint)
    override fun setAlpha(alpha: Int) { icon.alpha = alpha }
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { icon.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}

/**
 * The focused card's outline glows gently in and out so it's easy to find from across the room.
 * Only one card has focus at a time, so one animator serves them all.
 */
object FocusGlow {
    // Held weakly, and the pulse stops once the card leaves the screen, so a screen that closes
    // with a card still focused isn't kept alive by the animation.
    private var target: java.lang.ref.WeakReference<View>? = null
    private val pulse = android.animation.ValueAnimator.ofInt(255, 120).apply {
        duration = 1100
        repeatMode = android.animation.ValueAnimator.REVERSE
        repeatCount = android.animation.ValueAnimator.INFINITE
        interpolator = android.view.animation.AccelerateDecelerateInterpolator()
        addUpdateListener { a ->
            val v = target?.get()
            if (v == null || !v.isAttachedToWindow) { target = null; a.cancel() }
            else v.foreground?.alpha = a.animatedValue as Int
        }
    }

    /** [card] gained or lost focus; the glow runs on the view inside it that draws the outline. */
    fun onFocus(card: View, focused: Boolean) {
        val outline = findOutline(card) ?: return
        if (focused) {
            if (outline.context.motionOff()) return
            target?.get()?.foreground?.alpha = 255
            target = java.lang.ref.WeakReference(outline)
            pulse.start()
        } else if (target?.get() === outline) {
            pulse.cancel()
            outline.foreground?.alpha = 255
            target = null
        }
    }

    private fun findOutline(v: View): View? {
        if (v.foreground != null) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findOutline(v.getChildAt(i))?.let { return it }
        return null
    }
}

/**
 * The side menu's background: its own shade, easing into the page over the last [fadeDp] on a
 * smooth curve (many stops, dithered) so there's no visible seam or band where they meet.
 */
class SoftEdgeBackground(context: Context, private val fadeDp: Int = 64) : android.graphics.drawable.Drawable() {
    private val from = context.getColor(com.diriktv.sidekick.R.color.surface)
    private val to = context.getColor(com.diriktv.sidekick.R.color.bg)
    private val fade = context.dp(fadeDp).toFloat()
    private val paint = android.graphics.Paint().apply { isDither = true }

    override fun onBoundsChange(bounds: android.graphics.Rect) {
        val start = (bounds.width() - fade).coerceAtLeast(0f)
        val n = 12
        val colors = IntArray(n + 1)
        val stops = FloatArray(n + 1)
        val argb = android.animation.ArgbEvaluator()
        for (i in 0..n) {
            val t = i / n.toFloat()
            val eased = t * t * (3 - 2 * t) // smoothstep: no hard start or end to the fade
            colors[i] = argb.evaluate(eased, from, to) as Int
            stops[i] = t
        }
        paint.shader = android.graphics.LinearGradient(bounds.left + start, 0f, bounds.right.toFloat(), 0f,
            colors, stops, android.graphics.Shader.TileMode.CLAMP)
    }

    override fun draw(canvas: android.graphics.Canvas) = canvas.drawRect(bounds, paint)
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { paint.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = android.graphics.PixelFormat.OPAQUE
}

/**
 * Secondary text that steps up to the medium weight while its row is selected, so it stays easy
 * to read on the green highlight (the regular weight looks thin there).
 */
class FocusWeightTextView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    android.widget.TextView(context, attrs) {
    private var medium: Boolean? = null

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        val want = android.R.attr.state_focused in drawableState
        if (want == medium) return
        medium = want
        typeface = AppFonts.get(context, if (want) AppFonts.Weight.MEDIUM else AppFonts.Weight.REGULAR)
    }
}
