package com.diriktv.sidekick.ui

import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.diriktv.sidekick.R
import com.diriktv.sidekick.data.Follows
import com.diriktv.sidekick.data.KickApi
import com.diriktv.sidekick.data.Prefs
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Shared plumbing for a page that is a single grid with a status line. */
abstract class GridPage(
    protected val act: FragmentActivity,
    layout: Int,
    spanCount: Int,
    /** Shape of the outlines shown while it loads. */
    cardRatio: Float = 9f / 16f,
    captions: Boolean = true,
) : MainPage {
    override val view: View = android.view.LayoutInflater.from(act).inflate(layout, null)
    protected val list: RecyclerView = view.findViewById(R.id.list)
    protected val status: TextView = view.findViewById(R.id.status)
    protected val progress: View = view.findViewById<View>(R.id.progress).replaceWithSkeleton(spanCount, cardRatio, captions)
    protected val adapter = GridAdapter(
        onClick = { onItemClick(it) },
        onLongClick = { Nav.onCardLongClick(act, it) },
        onNearEnd = { onNearEnd() },
    )

    init {
        list.layoutManager = CenterGridLayoutManager(act, spanCount).apply { spanSizeLookup = adapter.spanLookup(spanCount) }
        list.adapter = adapter
        list.itemAnimator = null
    }

    protected val errorRetry = ErrorRetry(status)

    open fun onNearEnd() {}

    open fun onItemClick(item: GridItem) = Nav.onCardClick(act, item)

    override fun focusContent(): Boolean {
        if (errorRetry.focusable?.requestFocus() == true) return true
        val lm = list.layoutManager as CenterGridLayoutManager
        val first = lm.findFirstVisibleItemPosition().coerceAtLeast(0)
        for (i in first until adapter.itemCount) {
            val v = lm.findViewByPosition(i) ?: continue
            if (v.isFocusable && v.requestFocus()) return true
        }
        return false
    }
}

class FollowingPage(act: FragmentActivity) : GridPage(act, R.layout.page_grid, 4) {
    private var job: Job? = null
    private val prefs = Prefs(act)

    /** When each offline channel was last live (UTC ms; null = never), by lowercase slug; looked up as needed. */
    private val lastLive = HashMap<String, Long?>()
    private val asked = HashSet<String>()
    private var live: List<com.diriktv.sidekick.data.LiveStream> = emptyList()
    private var offline: List<com.diriktv.sidekick.data.Favorite> = emptyList()
    private val applyLastLive = Runnable {
        // Sorting by "recently live" waits until every offline channel's time is in, then sorts once.
        if (prefs.followingSort == "recent" && offline.all { it.slug.lowercase() in lastLive }) adapter.update(build())
        else adapter.refreshItems(build())
    }

    private companion object {
        val SORTS = listOf("viewers" to R.string.sort_viewers, "recent" to R.string.sort_recent, "name" to R.string.sort_name)
        const val CHIP_SORT = "sort"
    }

    init {
        // "Last live" for cards on screen (or for everyone, when sorting by it): one or two at a
        // time behind everything else, so opening a stream never waits on them.
        list.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) {
                val item = adapter.items.getOrNull(list.getChildAdapterPosition(view)) as? GridItem.Channel ?: return
                if (!item.isLive) fetchLastLive(item.slug)
            }
            override fun onChildViewDetachedFromWindow(view: View) {}
        })
    }

    private fun fetchLastLive(slug: String) {
        val key = slug.lowercase()
        if (key in lastLive || !asked.add(key)) return
        act.lifecycleScope.launch {
            val r = runCatching { KickApi.lastLive(slug) }
            if (r.isFailure) { asked.remove(key); return@launch }
            lastLive[key] = r.getOrNull()
            list.removeCallbacks(applyLastLive)
            list.postDelayed(applyLastLive, 300)
        }
    }

    private fun build(): List<GridItem> {
        val items = mutableListOf<GridItem>()
        // Only this TV's favorites are showing: say why the account's are missing.
        if (Follows.sessionExpired) items += GridItem.Header(act.getString(R.string.following_expired), id = "expired")
        val sort = prefs.followingSort
        items += GridItem.Query(
            act.getString(R.string.following_sort, act.getString(SORTS.firstOrNull { it.first == sort }?.second ?: R.string.sort_viewers)), CHIP_SORT, R.drawable.ic_tune)
        if (live.isNotEmpty()) {
            items += GridItem.Header(act.getString(R.string.live_now), id = "live")
            items += when (sort) {
                "name" -> live.sortedBy { it.username.lowercase() }
                "recent" -> live.sortedByDescending { Fmt.parseUtc(it.startTime) ?: 0L }
                else -> live
            }.map { GridItem.Stream(it) }
        }
        if (offline.isNotEmpty()) {
            items += GridItem.Header(act.getString(R.string.offline), id = "offline")
            items += when (sort) {
                "recent" -> offline.sortedByDescending { lastLive[it.slug.lowercase()] ?: 0L }
                else -> offline.sortedBy { it.username.lowercase() }
            }.map { fav ->
                val key = fav.slug.lowercase()
                val subtitle = when {
                    key !in lastLive -> act.getString(R.string.offline)
                    lastLive[key] == null -> act.getString(R.string.following_no_broadcasts)
                    else -> act.getString(R.string.following_last_live, Fmt.ago(act, lastLive[key]!!))
                }
                GridItem.Channel(fav.slug, fav.username, fav.avatar, false, subtitle)
            }
        }
        return items
    }

    override fun onItemClick(item: GridItem) {
        if (item !is GridItem.Query) return super.onItemClick(item)
        OptionSheet(act).show(OptionSheet.Page(act.getString(R.string.following_sort_title)) {
            SORTS.map { (key, label) ->
                OptionSheet.Item(act.getString(label), checked = prefs.followingSort == key) { sheet ->
                    sheet.dismiss()
                    prefs.followingSort = key
                    if (key == "recent") offline.forEach { fetchLastLive(it.slug) }
                    adapter.update(build())
                }
            }
        })
    }

    override fun onShown() = refresh()

    fun refresh() {
        job?.cancel()
        status.text = ""
        progress.setVisible(adapter.itemCount == 0)
        job = act.lifecycleScope.launch {
            val favs = Follows.all(act)
            if (favs.isEmpty()) {
                progress.setVisible(false)
                adapter.submit(emptyList())
                status.setText(if (Follows.sessionExpired) R.string.following_empty_expired else R.string.following_empty)
                return@launch
            }
            live = Follows.liveNow(act)
            val liveSlugs = live.map { it.slug.lowercase() }.toSet()
            offline = favs.filter { it.slug.lowercase() !in liveSlugs }
            // Went live since last time: its last-live time will be new when it ends.
            liveSlugs.forEach { lastLive.remove(it); asked.remove(it) }
            if (prefs.followingSort == "recent") offline.forEach { fetchLastLive(it.slug) }
            val hadFocus = list.hasFocus()
            adapter.submit(build())
            progress.setVisible(false)
            // The card that had focus keeps it; only if there's nothing left to hold it does it start over.
            if (hadFocus) list.post { if (!list.hasFocus()) focusContent() }
        }
    }
}

class BrowsePage(act: FragmentActivity) : GridPage(act, R.layout.page_grid, 7, cardRatio = 4f / 3f, captions = false) {
    private val prefs = Prefs(act)
    private var page = 1
    private var done = false
    private var busy = false
    private var hidden = prefs.hiddenCategories

    /** Load the first page in the background so the grid is instant when opened. */
    fun preload() {
        if (adapter.itemCount == 0) onNearEnd()
    }

    private fun prefetch(urls: List<String>) {
        val loader = coil3.SingletonImageLoader.get(act)
        urls.forEach { url ->
            loader.enqueue(coil3.request.ImageRequest.Builder(act).data(url).size(240, 320).build())
        }
    }

    override fun onShown() {
        // Hidden categories changed in Settings: start over without them.
        if (prefs.hiddenCategories != hidden && !busy) {
            hidden = prefs.hiddenCategories
            adapter.submit(emptyList())
            page = 1
            done = false
        }
        if (adapter.itemCount == 0) onNearEnd()
    }

    override fun onNearEnd() {
        if (busy || done) return
        busy = true
        progress.setVisible(adapter.itemCount == 0 && !errorRetry.showing)
        act.lifecycleScope.launch {
            try {
                val res = KickApi.categories(page, 36)
                if (page == 1) adapter.append(listOf(GridItem.Header(act.getString(R.string.browse_categories))))
                adapter.append(res.items.filterNot { prefs.isHiddenCategory(it.name) }.map { GridItem.Cat(it) })
                prefetch(res.items.mapNotNull { it.banner })
                page++
                done = res.next == null
                status.text = ""
                if (errorRetry.hide()) list.post { focusContent() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Not marked done: showing the page again (or the connection coming back) retries.
                if (adapter.itemCount == 0) errorRetry.show(act.getString(R.string.browse_error), e) { onNearEnd() }
            } finally {
                busy = false
                progress.setVisible(false)
            }
        }
    }

    fun onReconnected() {
        if (adapter.itemCount == 0) onNearEnd()
    }
}

/**
 * Search with its own keyboard on the left (the system one would cover the results), and results
 * in sections: live streams, categories, then channels. Empty, it shows recent searches and
 * what's popular.
 */
class SearchPage(private val act: FragmentActivity) : MainPage {
    companion object {
        private const val SPAN = 4
        private const val MIN_QUERY = 3
        private const val POPULAR_MAX_AGE_MS = 120_000L
        private val KEY_ROWS = listOf("abcdef", "ghijkl", "mnopqr", "stuvwx", "yz1234", "567890")
    }

    @android.annotation.SuppressLint("InflateParams") // added to the main screen later, with its own layout params
    override val view: View = android.view.LayoutInflater.from(act).inflate(R.layout.page_search, null)
    private val prefs = Prefs(act)
    private val query: EditText = view.findViewById(R.id.query)
    private val keyboard: LinearLayout = view.findViewById(R.id.keyboard)
    private val list: RecyclerView = view.findViewById(R.id.list)
    private val status: TextView = view.findViewById(R.id.status)
    private val progress: View = view.findViewById(R.id.progress)
    private val adapter = GridAdapter(
        onClick = { open(it) },
        onLongClick = { if (it !is GridItem.Query) { remember(); Nav.onCardLongClick(act, it) } },
    )
    private val errorRetry = ErrorRetry(status)
    private var job: Job? = null
    private var popularJob: Job? = null
    private var popular: List<com.diriktv.sidekick.data.LiveStream> = emptyList()
    private var popularAt = 0L
    private var firstKey: View? = null
    private var lastKey: View? = null

    private val voiceIntent = android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, act.getString(R.string.search_hint))
    private val voiceAvailable = voiceIntent.resolveActivity(act.packageManager) != null
    private val voice by lazy {
        // Registered on first use: the page is built after the activity has started.
        act.activityResultRegistry.register("search-voice", androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { r ->
            r.data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { setQuery(it, 0) }
        }
    }

    init {
        view.findViewById<SearchPill>(R.id.pill).alwaysOpen = true
        list.layoutManager = CenterGridLayoutManager(act, SPAN).apply {
            spanSizeLookup = object : androidx.recyclerview.widget.GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int) = when (adapter.items.getOrNull(position)) {
                    is GridItem.Header -> SPAN
                    is GridItem.Stream, is GridItem.Query -> 2
                    else -> 1
                }
            }
        }
        adapter.cascade = true
        list.adapter = adapter
        list.itemAnimator = null
        buildKeyboard()
        showStart()
    }

    // region keyboard

    private fun buildKeyboard() {
        val gap = act.dp(3)
        fun row() = LinearLayout(act).also { keyboard.addView(it) }
        fun place(r: LinearLayout, key: View, weight: Float = 1f) {
            r.addView(key, LinearLayout.LayoutParams(0, act.dp(40), weight).apply { setMargins(gap, gap, gap, gap) })
            key.setOnFocusChangeListener { v, has -> if (has) lastKey = v }
            key.setOnKeyListener { _, keyCode, event -> typedKey(keyCode, event) }
            if (firstKey == null) firstKey = key
        }
        fun textKey(label: String, onPress: () -> Unit) = TextView(act).apply {
            text = label
            gravity = android.view.Gravity.CENTER
            textSize = 17f
            font(AppFonts.Weight.MEDIUM)
            setTextColor(act.getColorStateList(R.color.on_focus_primary))
            setBackgroundResource(R.drawable.bg_key)
            isFocusable = true
            setOnClickListener { onPress() }
        }
        fun iconKey(icon: Int, description: String, onPress: () -> Unit) = ImageView(act).apply {
            setImageResource(icon)
            contentDescription = description
            imageTintList = act.getColorStateList(R.color.on_focus_primary)
            setBackgroundResource(R.drawable.bg_key)
            setPadding(act.dp(9), act.dp(9), act.dp(9), act.dp(9))
            isFocusable = true
            setOnClickListener { onPress() }
        }

        for (letters in KEY_ROWS) {
            val r = row()
            letters.forEach { c -> place(r, textKey(c.toString()) { type(c.toString()) }) }
        }
        val r = row()
        place(r, textKey(act.getString(R.string.key_space)) { type(" ") }, 2f)
        // Many Kick names have one; it's on no other key.
        place(r, textKey("_") { type("_") })
        place(r, iconKey(R.drawable.ic_backspace, act.getString(R.string.key_delete)) { backspace() })
        place(r, iconKey(R.drawable.ic_close, act.getString(R.string.key_clear)) { setQuery("", 0) })
        if (voiceAvailable) place(r, iconKey(R.drawable.ic_mic, act.getString(R.string.key_voice)) { runCatching { voice.launch(voiceIntent) } })
    }

    /** A remote or keyboard with letters types straight in. */
    private fun typedKey(keyCode: Int, event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (keyCode == KeyEvent.KEYCODE_DEL) { backspace(); return true }
        val c = event.unicodeChar.toChar()
        if (event.unicodeChar != 0 && (c.isLetterOrDigit() || c == ' ' || c == '_')) {
            type(c.lowercaseChar().toString())
            return true
        }
        return false
    }

    private fun type(s: String) {
        val now = query.text.toString()
        if (s == " " && (now.isEmpty() || now.endsWith(" "))) return
        setQuery(now + s, 450)
    }

    private fun backspace() {
        val now = query.text.toString()
        if (now.isNotEmpty()) setQuery(now.dropLast(1), 450)
    }

    private fun focusResults(): Boolean =
        (0 until list.childCount).map { list.getChildAt(it) }.firstOrNull { it.isFocusable }?.requestFocus() ?: false

    private fun setQuery(q: String, debounce: Long) {
        errorRetry.hide()
        query.setText(q)
        query.setSelection(q.length)
        search(q, debounce)
    }

    // endregion

    /** Remember what was searched once something from it gets opened. */
    private fun remember() {
        val q = query.text.toString().trim()
        if (q.length >= MIN_QUERY) prefs.recordSearch(q)
    }

    private fun open(item: GridItem) {
        if (item is GridItem.Query) {
            setQuery(item.text, 0)
            return
        }
        remember()
        Nav.onCardClick(act, item)
    }

    /** Nothing (or too little) typed: recent searches and the most-watched streams right now. */
    private fun showStart() {
        job?.cancel()
        progress.setVisible(false)
        errorRetry.hide()
        val items = mutableListOf<GridItem>()
        val typed = query.text.toString().trim()
        val recent = prefs.searchHistory.filter { it.startsWith(typed, ignoreCase = true) }
        if (recent.isNotEmpty()) {
            items += GridItem.Header(act.getString(R.string.search_recent), id = "recent")
            items += recent.take(6).map { GridItem.Query(it) }
        }
        val shown = popular.filterNot { prefs.isHiddenCategory(it.category) }
        if (shown.isNotEmpty()) {
            items += GridItem.Header(act.getString(R.string.search_popular), id = "popular")
            items += shown.take(8).map { GridItem.Stream(it) }
        }
        adapter.submit(items)
        status.text = if (items.isEmpty() && popularJob?.isActive != true) act.getString(R.string.search_empty) else ""
        if (System.currentTimeMillis() - popularAt > POPULAR_MAX_AGE_MS && popularJob?.isActive != true) {
            popularJob = act.lifecycleScope.launch {
                val lang = prefs.language.ifEmpty { null }
                popular = runCatching { KickApi.livestreams(language = lang, limit = 12).items }.getOrDefault(emptyList())
                popularAt = System.currentTimeMillis()
                if (query.text.trim().length < MIN_QUERY) showStart()
            }
        }
    }

    private fun search(q: String, debounce: Long) {
        job?.cancel()
        // Kick only searches from three characters.
        if (q.trim().length < MIN_QUERY) {
            showStart()
            return
        }
        job = act.lifecycleScope.launch {
            delay(debounce)
            // Retrying from the error's button: it keeps its "Trying again…" line meanwhile.
            if (!errorRetry.showing) {
                progress.setVisible(adapter.itemCount == 0)
                status.text = ""
            }
            try {
                val found = KickApi.search(q.trim())
                // Live channels as stream cards, with what they're streaming and how many are watching.
                // Plus the biggest streams in the best-matching category ("gta" → GTA V streams).
                val categories = com.diriktv.sidekick.data.KickParse.bestFirst(found.categories.filterNot { prefs.isHiddenCategory(it.name) }, q)
                val topCategory = categories.firstOrNull()
                val inCategory = async {
                    topCategory?.let { runCatching { KickApi.livestreams(categoryId = it.id, limit = 4).items }.getOrNull() }.orEmpty()
                }
                val streams = (found.channels.filter { it.isLive }.take(6).map { c ->
                    async { runCatching { KickApi.liveStream(c.slug, c.username, c.avatar) }.getOrNull() }
                }.awaitAll().filterNotNull() + inCategory.await())
                    .distinctBy { it.slug.lowercase() }
                    .filterNot { prefs.isHiddenCategory(it.category) }
                    .sortedByDescending { it.viewers }
                val streamSlugs = streams.map { it.slug.lowercase() }.toSet()
                val channels = found.channels.filter { it.slug.lowercase() !in streamSlugs }
                    .sortedWith(compareByDescending<com.diriktv.sidekick.data.SearchChannel> { it.isLive }.thenByDescending { it.followers })

                val items = mutableListOf<GridItem>()
                if (streams.isNotEmpty()) {
                    items += GridItem.Header(act.getString(R.string.live_now), id = "live")
                    items += streams.map { GridItem.Stream(it) }
                }
                if (categories.isNotEmpty()) {
                    items += GridItem.Header(act.getString(R.string.search_categories), id = "categories")
                    items += categories.map { GridItem.Cat(it) }
                }
                if (channels.isNotEmpty()) {
                    items += GridItem.Header(act.getString(R.string.search_channels), id = "channels")
                    items += channels.map {
                        val followers = Fmt.followers(act, it.followers)
                        GridItem.Channel(it.slug, it.username, it.avatar, it.isLive, if (it.isLive) Fmt.join(act, listOf(act.getString(R.string.live), followers)) else followers)
                    }
                }
                adapter.submit(items)
                status.text = if (items.isEmpty()) act.getString(R.string.search_nothing, q.trim()) else ""
                if (errorRetry.hide()) list.post { if (!focusResults()) focusContent() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                adapter.submit(emptyList())
                errorRetry.show(act.getString(R.string.search_error), e) { search(q, 0) }
            } finally {
                progress.setVisible(false)
            }
        }
    }

    override fun onShown() {
        if (query.text.trim().length < MIN_QUERY) showStart()
    }

    override fun focusContent(): Boolean = (lastKey ?: firstKey)?.requestFocus() ?: false
}

class SettingsPage(private val act: FragmentActivity, private val onChanged: () -> Unit) : MainPage {
    companion object {
        /** The section shown last, so returning to Settings (or a font change restarting it) lands there again. */
        private var lastSection = 0
        private val START_PAGES = listOf(R.string.nav_home, R.string.following, R.string.nav_browse, R.string.nav_search, R.string.nav_drops)
        private val CARD_SIZES = listOf(R.string.size_small, R.string.size_medium, R.string.size_large)
        private val RAID_MODES = listOf("ask" to R.string.raids_ask, "auto" to R.string.raids_go, "off" to R.string.raids_ignore)
        private val PREVIEW_DELAYS = listOf(0, 1, 2, 3)
    }

    private val prefs = Prefs(act)
    private val sectionList = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(act.dp(30), act.dp(4), act.dp(14), act.dp(30))
    }
    private val sectionIndicator = NavIndicator(act)
    private val container = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(act.dp(14), act.dp(4), act.dp(36), act.dp(40))
    }
    private val scroll = ScrollView(act).apply {
        addView(container)
        isVerticalScrollBarEnabled = false
    }
    override val view: View = LinearLayout(act).apply {
        orientation = LinearLayout.VERTICAL
        addView(TextView(act).apply {
            setTextAppearance(R.style.PageTitle)
            font(AppFonts.Weight.BLACK)
            setText(R.string.nav_settings)
            setPadding(act.dp(36), act.dp(28), 0, act.dp(16))
        })
        addView(LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            // The same gliding highlight as the side menu, behind the section names.
            addView(android.widget.FrameLayout(act).apply {
                addView(sectionIndicator, android.widget.FrameLayout.LayoutParams(android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.MATCH_PARENT))
                addView(sectionList, android.widget.FrameLayout.LayoutParams(android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.MATCH_PARENT))
            }, LinearLayout.LayoutParams(act.dp(220), LinearLayout.LayoutParams.MATCH_PARENT))
            addView(scroll, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    /** Hidden categories changed: Home reloads once the menu closes. */
    private var categoriesChanged = false
    private val sheet by lazy {
        OptionSheet(act).apply {
            onDismiss = { if (categoriesChanged) { categoriesChanged = false; onChanged() } }
        }
    }

    private enum class SectionId { ACCOUNT, PLAYBACK, CHAT, BROWSING, APPEARANCE, APP, FEEDBACK }

    private class Section(val id: SectionId, val title: Int, val icon: Int, val rows: () -> List<Setting>)

    private class Setting(
        val title: () -> String,
        val summary: () -> String,
        val icon: Int,
        val value: () -> String?,
        /** Toggles show their state as a pill and flip in place instead of opening a menu. */
        val toggle: (() -> Boolean)? = null,
        /** A picture (the account's avatar) in place of the icon. */
        val avatar: (() -> String?)? = null,
        val onClick: () -> Unit,
    ) {
        constructor(
            context: android.content.Context, title: Int, summary: Int, icon: Int, value: () -> String?,
            toggle: (() -> Boolean)? = null, onClick: () -> Unit,
        ) : this({ context.getString(title) }, { context.getString(summary) }, icon, value, toggle, null, onClick)
    }

    private val qualities = listOf(0, 1080, 720, 480, 360, 160)
    private val pipSupported = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
        act.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)
    private fun qualityLabel(h: Int) = if (h == 0) act.getString(R.string.quality_auto) else "${h}p"
    private fun onOff(b: Boolean) = act.getString(if (b) R.string.on else R.string.off)
    private fun previewLabel(s: Int) = if (s == 0) act.getString(R.string.off) else act.getString(R.string.settings_previews_after, s)
    /** How many there are, in words from [some], or [none]. */
    private fun counted(n: Int, some: Int, none: Int) = if (n == 0) act.getString(none) else act.resources.getQuantityString(some, n, n)
    private val version = "v${com.diriktv.sidekick.BuildConfig.VERSION_NAME}"

    private val sections: List<Section> = listOf(
        Section(SectionId.ACCOUNT, R.string.settings_account, R.drawable.ic_account) {
            listOf(
                Setting(
                    title = { if (Follows.signedIn) prefs.accountName ?: act.getString(R.string.settings_signed_in) else act.getString(R.string.sign_in_to_kick) },
                    summary = {
                        act.getString(when {
                            Follows.sessionExpired -> R.string.settings_account_expired
                            Follows.signedIn -> R.string.settings_account_signed_in
                            else -> R.string.settings_account_signed_out
                        })
                    },
                    icon = R.drawable.ic_account,
                    value = { null },
                    avatar = { if (Follows.signedIn) prefs.accountAvatar else null },
                ) { accountMenu() },
                Setting(act, R.string.settings_drops_track, R.string.settings_drops_track_about, R.drawable.ic_gift,
                    { onOff(prefs.dropsAutoTrack) }, toggle = { prefs.dropsAutoTrack }) {
                    prefs.dropsAutoTrack = !prefs.dropsAutoTrack
                },
                Setting(act, R.string.settings_drops_auto_claim, R.string.settings_drops_auto_claim_about, R.drawable.ic_check,
                    { onOff(prefs.dropsAutoClaim) }, toggle = { prefs.dropsAutoClaim }) {
                    prefs.dropsAutoClaim = !prefs.dropsAutoClaim
                },
            )
        },
        Section(SectionId.PLAYBACK, R.string.settings_playback, R.drawable.ic_playback) {
            listOf(
                Setting(act, R.string.settings_quality, R.string.settings_quality_about, R.drawable.ic_hd,
                    { qualityLabel(prefs.preferredQuality) }) {
                    choose(R.string.settings_quality, R.string.settings_quality_ask, qualities.map { qualityLabel(it) },
                        subs = listOf(act.getString(R.string.recommended), act.getString(R.string.settings_quality_source), null, null, null, act.getString(R.string.settings_quality_saver)),
                        selected = qualities.indexOf(prefs.preferredQuality)) { prefs.preferredQuality = qualities[it] }
                },
                Setting(act, R.string.image_enhancement, R.string.image_enhancement_about, R.drawable.ic_appearance,
                    { act.getString(prefs.imageMode.label) }) {
                    val modes = com.diriktv.sidekick.data.ImageMode.entries
                    choose(R.string.image_enhancement, R.string.image_enhancement_ask, modes.map { act.getString(it.label) },
                        subs = modes.map { act.getString(it.about) }, selected = modes.indexOf(prefs.imageMode)) { prefs.imageMode = modes[it] }
                },
                Setting(act, R.string.settings_low_latency, R.string.settings_low_latency_about, R.drawable.ic_bolt,
                    { onOff(prefs.lowLatency) }, toggle = { prefs.lowLatency }) {
                    prefs.lowLatency = !prefs.lowLatency
                },
                Setting({ act.getString(R.string.settings_dns) },
                    { act.getString(R.string.settings_dns_about) + "\n" + com.diriktv.sidekick.data.AppDns.status.resolve(act) }, R.drawable.ic_language,
                    { prefs.dnsServer.label.resolve(act) }) {
                    val options = com.diriktv.sidekick.data.DnsProvider.entries
                    choose(R.string.settings_dns, R.string.settings_dns_ask,
                        options.map { it.label.resolve(act) }, subs = options.map { it.sub.resolve(act) }, selected = options.indexOf(prefs.dnsServer)) {
                        prefs.dnsServer = options[it]
                        com.diriktv.sidekick.data.AppDns.switchTo(options[it])
                        checkDns()
                    }
                },
                Setting(act, R.string.settings_seek_step, R.string.settings_seek_step_about, R.drawable.ic_seek,
                    { act.getString(R.string.duration_seconds, prefs.seekStepSeconds) }) {
                    val steps = listOf(5, 10, 15, 30)
                    choose(R.string.settings_seek_step, null, steps.map { act.resources.getQuantityString(R.plurals.seconds, it, it) }, selected = steps.indexOf(prefs.seekStepSeconds)) {
                        prefs.seekStepSeconds = steps[it]
                    }
                },
                Setting(act, R.string.settings_progress_line, R.string.settings_progress_line_about, R.drawable.ic_timer,
                    { onOff(prefs.miniProgress) }, toggle = { prefs.miniProgress }) {
                    prefs.miniProgress = !prefs.miniProgress
                },
                Setting(act, R.string.settings_clock, R.string.settings_clock_about, R.drawable.ic_clock,
                    { onOff(prefs.playerClock) }, toggle = { prefs.playerClock }) {
                    prefs.playerClock = !prefs.playerClock
                },
                Setting(act, R.string.settings_ask_to_resume, R.string.settings_ask_to_resume_about, R.drawable.ic_history,
                    { onOff(prefs.askToResume) }, toggle = { prefs.askToResume }) {
                    prefs.askToResume = !prefs.askToResume
                },
                Setting(act, R.string.settings_raids, R.string.settings_raids_about, R.drawable.ic_raid,
                    { act.getString(RAID_MODES.firstOrNull { it.first == prefs.raidMode }?.second ?: R.string.raids_ask) }) {
                    choose(R.string.settings_raids, R.string.settings_raids_ask, RAID_MODES.map { act.getString(it.second) },
                        subs = listOf(R.string.raids_ask_about, R.string.raids_go_about, R.string.raids_ignore_about).map { act.getString(it) },
                        selected = RAID_MODES.indexOfFirst { it.first == prefs.raidMode }) { prefs.raidMode = RAID_MODES[it].first }
                },
                Setting(act, R.string.settings_seek_previews, R.string.settings_seek_previews_about, R.drawable.ic_preview,
                    { onOff(prefs.seekPreviews) }, toggle = { prefs.seekPreviews }) {
                    prefs.seekPreviews = !prefs.seekPreviews
                },
                Setting(act, R.string.settings_up_next, R.string.settings_up_next_about, R.drawable.ic_play,
                    { onOff(prefs.upNextAutoplay) }, toggle = { prefs.upNextAutoplay }) {
                    prefs.upNextAutoplay = !prefs.upNextAutoplay
                },
                Setting(act, R.string.settings_player_unfollow, R.string.settings_player_unfollow_about, R.drawable.ic_heart_outline,
                    { onOff(prefs.playerUnfollow) }, toggle = { prefs.playerUnfollow }) {
                    prefs.playerUnfollow = !prefs.playerUnfollow
                },
                Setting(act, R.string.settings_loudness, R.string.settings_loudness_about, R.drawable.ic_volume,
                    { onOff(prefs.loudnessEq) }, toggle = { prefs.loudnessEq }) {
                    prefs.loudnessEq = !prefs.loudnessEq
                },
            ) + (if (pipSupported) listOf(
                Setting(act, R.string.settings_pip, R.string.settings_pip_about, R.drawable.ic_pip,
                    { onOff(prefs.autoPip) }, toggle = { prefs.autoPip }) {
                    prefs.autoPip = !prefs.autoPip
                },
            ) else emptyList())
        },
        Section(SectionId.CHAT, R.string.settings_chat, R.drawable.ic_chat) {
            listOf(
                Setting(act, R.string.settings_show_chat, R.string.settings_show_chat_about, R.drawable.ic_chat,
                    { onOff(prefs.chatEnabled) }, toggle = { prefs.chatEnabled }) {
                    prefs.chatEnabled = !prefs.chatEnabled
                },
                Setting(act, R.string.settings_chat_side, R.string.settings_chat_side_about, R.drawable.ic_layout,
                    { act.getString(if (prefs.chatSide == "left") R.string.side_left else R.string.side_right) }) {
                    val sides = listOf("right", "left")
                    choose(R.string.settings_chat_side, R.string.settings_chat_side_ask, listOf(R.string.side_right, R.string.side_left).map { act.getString(it) },
                        selected = sides.indexOf(prefs.chatSide)) { prefs.chatSide = sides[it] }
                },
                Setting(act, R.string.settings_chat_position, R.string.settings_chat_position_about, R.drawable.ic_layout,
                    { act.getString(if (prefs.chatMode == "side") R.string.chat_beside_short else R.string.chat_over_short) }) {
                    val modes = listOf("side", "overlay")
                    choose(R.string.settings_chat_position, null, listOf(R.string.chat_beside, R.string.chat_over).map { act.getString(it) },
                        subs = listOf(R.string.chat_beside_about, R.string.chat_over_about).map { act.getString(it) },
                        selected = modes.indexOf(prefs.chatMode)) { prefs.chatMode = modes[it] }
                },
                Setting(act, R.string.settings_chat_width, R.string.settings_chat_width_about, R.drawable.ic_width,
                    { Prefs.chatWidthLabel(prefs.chatWidth).resolve(act) }) {
                    val widths = Prefs.CHAT_WIDTHS
                    choose(R.string.settings_chat_width, R.string.settings_chat_width_ask, widths.map { act.getString(it.second) },
                        values = widths.map { act.getString(R.string.unit_dp, it.first) }, selected = widths.indexOfFirst { it.first == prefs.chatWidth }) {
                        prefs.chatWidth = widths[it].first
                    }
                },
                Setting(act, R.string.settings_channel_layouts, R.string.settings_channel_layouts_about, R.drawable.ic_layout,
                    { counted(prefs.channelChatLayouts, R.plurals.settings_layouts_saved, R.string.settings_none) }) {
                    if (prefs.channelChatLayouts == 0) return@Setting
                    OptionSheet.confirm(act, act.getString(R.string.settings_channel_layouts_confirm), act.getString(R.string.settings_channel_layouts_confirm_about),
                        act.getString(R.string.settings_channel_layouts_forget), R.drawable.ic_delete) {
                        prefs.clearChannelChatLayouts()
                        render()
                    }
                },
                Setting(act, R.string.settings_chat_delay, R.string.settings_chat_delay_about, R.drawable.ic_timer,
                    { Prefs.chatDelayLabel(prefs.chatDelay).resolve(act) }) {
                    val delays = Prefs.CHAT_DELAYS
                    choose(R.string.settings_chat_delay, R.string.settings_chat_delay_ask, delays.map { Prefs.chatDelayLabel(it).resolve(act) },
                        subs = delays.map { if (it == Prefs.CHAT_DELAY_AUTO) act.getString(R.string.chat_delay_auto_about) else null },
                        selected = delays.indexOf(prefs.chatDelay)) { prefs.chatDelay = delays[it] }
                },
                Setting(act, R.string.settings_chat_text_size, R.string.settings_chat_text_size_about, R.drawable.ic_text, { act.getString(R.string.unit_sp, prefs.chatTextSize) }) {
                    val sizes = Prefs.CHAT_TEXT_SIZES
                    choose(R.string.settings_chat_text_size, null, sizes.map { act.getString(it.second) },
                        subs = sizes.map { act.getString(R.string.chat_text_sample) }, subSizes = sizes.map { it.first.toFloat() },
                        values = sizes.map { act.getString(R.string.unit_sp, it.first) }, selected = sizes.indexOfFirst { it.first == prefs.chatTextSize }) {
                        prefs.chatTextSize = sizes[it].first
                    }
                },
                Setting(act, R.string.settings_message_spacing, R.string.settings_message_spacing_about, R.drawable.ic_text,
                    { act.getString(Prefs.CHAT_SPACINGS[prefs.chatSpacing].second) }) {
                    choose(R.string.settings_message_spacing, null, Prefs.CHAT_SPACINGS.map { act.getString(it.second) }, selected = prefs.chatSpacing) { prefs.chatSpacing = it }
                },
                Setting(act, R.string.settings_emote_size, R.string.settings_emote_size_about, R.drawable.ic_emote,
                    { act.getString(Prefs.emoteSizeLabel(prefs.chatEmoteScale)) }) {
                    choose(R.string.settings_emote_size, null, Prefs.EMOTE_SIZES.map { act.getString(it.second) },
                        selected = Prefs.EMOTE_SIZES.indexOfFirst { it.first == prefs.chatEmoteScale }) {
                        prefs.chatEmoteScale = Prefs.EMOTE_SIZES[it].first
                    }
                },
                Setting(act, R.string.settings_pinned_message, R.string.settings_pinned_message_about, R.drawable.ic_pin,
                    { onOff(prefs.chatPinned) }, toggle = { prefs.chatPinned }) {
                    prefs.chatPinned = !prefs.chatPinned
                },
                Setting(act, R.string.settings_polls, R.string.settings_polls_about, R.drawable.ic_poll,
                    { onOff(prefs.chatPolls) }, toggle = { prefs.chatPolls }) {
                    prefs.chatPolls = !prefs.chatPolls
                },
                Setting(act, R.string.settings_timestamps, R.string.settings_timestamps_about, R.drawable.ic_clock,
                    { onOff(prefs.chatTimestamps) }, toggle = { prefs.chatTimestamps }) {
                    prefs.chatTimestamps = !prefs.chatTimestamps
                },
                Setting(act, R.string.settings_show_deleted, R.string.settings_show_deleted_about, R.drawable.ic_delete,
                    { onOff(prefs.chatShowDeleted) }, toggle = { prefs.chatShowDeleted }) {
                    prefs.chatShowDeleted = !prefs.chatShowDeleted
                },
                Setting(act, R.string.settings_animated_emotes, R.string.settings_animated_emotes_about, R.drawable.ic_emote,
                    { onOff(prefs.chatAnimatedEmotes) }, toggle = { prefs.chatAnimatedEmotes }) {
                    prefs.chatAnimatedEmotes = !prefs.chatAnimatedEmotes
                },
                Setting(act, R.string.settings_seventv, R.string.settings_seventv_about, R.drawable.ic_emote,
                    { onOff(prefs.sevenTvEmotes) }, toggle = { prefs.sevenTvEmotes }) {
                    prefs.sevenTvEmotes = !prefs.sevenTvEmotes
                },
                Setting(act, R.string.settings_hide_bots, R.string.settings_hide_bots_about, R.drawable.ic_bot,
                    { onOff(prefs.chatHideBots) }, toggle = { prefs.chatHideBots }) {
                    prefs.chatHideBots = !prefs.chatHideBots
                },
                Setting(act, R.string.settings_muted_words, R.string.settings_muted_words_about, R.drawable.ic_hide,
                    { prefs.chatMutedWords.size.takeIf { it > 0 }?.let { Fmt.number(it.toLong()) } ?: act.getString(R.string.settings_none) }) {
                    ChatFilterLists.mutedWords(act) { render() }
                },
                Setting(act, R.string.settings_blocked_users, R.string.settings_blocked_users_about, R.drawable.ic_hide,
                    { prefs.chatBlockedUsers.size.takeIf { it > 0 }?.let { Fmt.number(it.toLong()) } ?: act.getString(R.string.settings_none) }) {
                    ChatFilterLists.blockedUsers(act) { render() }
                },
                Setting(act, R.string.settings_hide_commands, R.string.settings_hide_commands_about, R.drawable.ic_command,
                    { onOff(prefs.chatHideCommands) }, toggle = { prefs.chatHideCommands }) {
                    prefs.chatHideCommands = !prefs.chatHideCommands
                },
                Setting(act, R.string.settings_chat_replay, R.string.settings_chat_replay_about, R.drawable.ic_history,
                    { onOff(prefs.chatReplay) }, toggle = { prefs.chatReplay }) {
                    prefs.chatReplay = !prefs.chatReplay
                },
                Setting(act, R.string.settings_calm_chat, R.string.settings_calm_chat_about, R.drawable.ic_calm,
                    { onOff(prefs.chatCalm) }, toggle = { prefs.chatCalm }) {
                    prefs.chatCalm = !prefs.chatCalm
                },
            )
        },
        Section(SectionId.BROWSING, R.string.settings_browsing, R.drawable.ic_compass) {
            listOf(
                Setting(act, R.string.settings_previews, R.string.settings_previews_about, R.drawable.ic_preview,
                    { previewLabel(prefs.previewDelay) }) {
                    choose(R.string.settings_previews, R.string.settings_previews_ask,
                        PREVIEW_DELAYS.map { previewLabel(it) }, selected = PREVIEW_DELAYS.indexOf(prefs.previewDelay).coerceAtLeast(0)) {
                        prefs.previewDelay = PREVIEW_DELAYS[it]
                    }
                },
                Setting(act, R.string.settings_card_size, R.string.settings_card_size_about, R.drawable.ic_grid,
                    { act.getString(CARD_SIZES[prefs.cardSize.coerceIn(0, 2)]) }) {
                    choose(R.string.settings_card_size, R.string.settings_card_size_ask, CARD_SIZES.map { act.getString(it) }, selected = prefs.cardSize) {
                        if (it != prefs.cardSize) {
                            prefs.cardSize = it
                            view.postDelayed({ act.recreate() }, 200)
                        }
                    }
                },
                Setting(act, R.string.settings_start_page, R.string.settings_start_page_about, R.drawable.ic_startup,
                    { act.getString(START_PAGES.getOrElse(prefs.startPage) { R.string.nav_home }) }) {
                    choose(R.string.settings_start_page, R.string.settings_start_page_ask, START_PAGES.map { act.getString(it) }, selected = prefs.startPage) {
                        prefs.startPage = it
                    }
                },
                Setting(act, R.string.settings_stream_language, R.string.settings_stream_language_about, R.drawable.ic_language,
                    { Languages.label(act, prefs.language) }) {
                    choose(R.string.settings_stream_language, R.string.settings_stream_language_ask, Languages.all.map { act.getString(it.second) },
                        selected = Languages.all.indexOfFirst { it.first == prefs.language }) {
                        prefs.language = Languages.all[it].first
                        onChanged()
                    }
                },
                Setting(act, R.string.settings_hide_categories, R.string.settings_hide_categories_about, R.drawable.ic_hide,
                    { counted(prefs.hiddenCategories.size, R.plurals.settings_categories_hidden, R.string.settings_none) }) { hideCategoriesMenu() },
                Setting(act, R.string.settings_live_alerts, R.string.settings_live_alerts_about, R.drawable.ic_broadcast,
                    { onOff(prefs.liveAlerts) }, toggle = { prefs.liveAlerts }) {
                    prefs.liveAlerts = !prefs.liveAlerts
                },
                Setting(act, R.string.settings_clear_searches, R.string.settings_clear_searches_about, R.drawable.ic_search_clear,
                    { counted(prefs.searchHistory.size, R.plurals.settings_searches_saved, R.string.settings_empty) }) {
                    if (prefs.searchHistory.isEmpty()) return@Setting
                    OptionSheet.confirm(act, act.getString(R.string.settings_clear_searches_confirm), act.getString(R.string.settings_clear_searches_confirm_about),
                        act.getString(R.string.settings_clear_searches_confirm_button), R.drawable.ic_search_clear) {
                        prefs.searchHistory = emptyList()
                        render()
                        android.widget.Toast.makeText(act, R.string.settings_clear_searches_done, android.widget.Toast.LENGTH_SHORT).show()
                    }
                },
                Setting(act, R.string.settings_clear_history, R.string.settings_clear_history_about, R.drawable.ic_history,
                    { null }) {
                    OptionSheet.confirm(act, act.getString(R.string.settings_clear_history_confirm), act.getString(R.string.settings_clear_history_confirm_about),
                        act.getString(R.string.settings_clear_history_confirm_button), R.drawable.ic_delete) {
                        prefs.clearHistory()
                        com.diriktv.sidekick.tv.TvHome.clearWatchNext(act)
                        onChanged()
                        android.widget.Toast.makeText(act, R.string.settings_clear_history_done, android.widget.Toast.LENGTH_SHORT).show()
                    }
                },
            )
        },
        Section(SectionId.APPEARANCE, R.string.settings_appearance, R.drawable.ic_appearance) {
            listOf(
                Setting(act, R.string.settings_font, R.string.settings_font_about, R.drawable.ic_font,
                    { AppFonts.current(act).label.resolve(act) }) { fontMenu() },
                Setting(act, R.string.settings_reduce_motion, R.string.settings_reduce_motion_about, R.drawable.ic_calm,
                    { onOff(prefs.reduceMotion) }, toggle = { prefs.reduceMotion }) {
                    prefs.reduceMotion = !prefs.reduceMotion
                    Motion.reduced = prefs.reduceMotion
                },
                Setting(act, R.string.settings_larger_text, R.string.settings_larger_text_about, R.drawable.ic_text,
                    { onOff(prefs.largerText) }, toggle = { prefs.largerText }) {
                    prefs.largerText = !prefs.largerText
                    view.postDelayed({ act.recreate() }, 200)
                },
                Setting(act, R.string.settings_page_transitions, R.string.settings_page_transitions_about, R.drawable.ic_layout,
                    { onOff(prefs.pageTransitions) }, toggle = { prefs.pageTransitions }) {
                    prefs.pageTransitions = !prefs.pageTransitions
                },
            )
        },
        Section(SectionId.APP, R.string.settings_app, R.drawable.ic_tv) {
            listOfNotNull(
                Setting(act, R.string.settings_about, R.string.settings_about_about, R.drawable.ic_info,
                    { version }) { aboutMenu() },
                Setting(
                    title = { act.getString(R.string.settings_check_updates) },
                    summary = { act.getString(R.string.settings_check_updates_about, "github.com/${com.diriktv.sidekick.data.Updater.REPO}") },
                    icon = R.drawable.ic_refresh,
                    value = { null },
                ) { checkForUpdates() },
                Setting(act, R.string.settings_auto_updates, R.string.settings_auto_updates_about, R.drawable.ic_download,
                    { act.getString(prefs.updateSchedule.label) }) {
                    val options = com.diriktv.sidekick.data.Updater.Schedule.entries
                    choose(R.string.settings_auto_updates, R.string.settings_auto_updates_ask, options.map { act.getString(it.label) },
                        subs = options.map { o -> o.sub?.let { act.getString(it) } }, selected = options.indexOf(prefs.updateSchedule)) {
                        prefs.updateSchedule = options[it]
                    }
                },
                Setting(act, R.string.settings_clear_cache, R.string.settings_clear_cache_about,
                    R.drawable.ic_delete, { cacheSize?.let { Fmt.bytes(act, it) } ?: "…" }) {
                    OptionSheet.confirm(act, act.getString(R.string.settings_clear_cache_confirm),
                        cacheSize?.let { act.getString(R.string.settings_clear_cache_confirm_about, Fmt.bytes(act, it)) }
                            ?: act.getString(R.string.settings_clear_cache_confirm_about_unknown),
                        act.getString(R.string.settings_clear_cache_confirm_button), R.drawable.ic_delete) {
                        act.lifecycleScope.launch {
                            com.diriktv.sidekick.data.CacheCleaner.clear(act)
                            cacheSize = null
                            measureCache()
                            android.widget.Toast.makeText(act, R.string.settings_clear_cache_done, android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                Setting(act, R.string.settings_test_connection, R.string.settings_test_connection_about,
                    R.drawable.ic_speed, { null }) { ConnectionTestDialog.show(act) },
                Setting(act, R.string.settings_backup, R.string.settings_backup_about,
                    R.drawable.ic_download, { null }) { backupDialog() },
                Setting(act, R.string.settings_unpair, R.string.settings_unpair_about,
                    R.drawable.ic_phone, { null }) {
                    OptionSheet.confirm(act, act.getString(R.string.settings_unpair_confirm), act.getString(R.string.settings_unpair_confirm_about),
                        act.getString(R.string.settings_unpair_confirm_button), R.drawable.ic_phone) {
                        com.diriktv.sidekick.data.PhoneChat.unpairAll(act)
                        android.widget.Toast.makeText(act, R.string.settings_unpair_done, android.widget.Toast.LENGTH_SHORT).show()
                    }
                },
            )
        },
        Section(SectionId.FEEDBACK, R.string.feedback_section, R.drawable.ic_feedback) {
            listOfNotNull(
                Setting(act, R.string.feedback_bug,
                    if (com.diriktv.sidekick.data.Feedback.available) R.string.feedback_bug_summary else R.string.feedback_bug_summary_github,
                    R.drawable.ic_bug, { null }) { FeedbackDialog.show(act, com.diriktv.sidekick.data.Feedback.Kind.BUG) },
                Setting(act, R.string.feedback_suggest, R.string.feedback_suggest_summary,
                    R.drawable.ic_idea, { null }) { FeedbackDialog.show(act, com.diriktv.sidekick.data.Feedback.Kind.SUGGESTION) },
                if (com.diriktv.sidekick.data.ProblemReports.available) Setting(act, R.string.feedback_reports,
                    R.string.feedback_reports_summary,
                    R.drawable.ic_info, { onOff(com.diriktv.sidekick.data.ProblemReports.enabled) },
                    toggle = { com.diriktv.sidekick.data.ProblemReports.enabled }) {
                    com.diriktv.sidekick.data.ProblemReports.setEnabled(act, !com.diriktv.sidekick.data.ProblemReports.enabled)
                } else null,
            )
        },
    )

    /**
     * A QR code to a page on the home network for saving a backup to the phone, or sending one
     * back. The page only works while the code is on screen; a restore is confirmed here first.
     */
    private fun backupDialog() {
        val url = com.diriktv.sidekick.data.Backup.start(act)
        if (url == null) {
            android.widget.Toast.makeText(act, R.string.backup_no_network, android.widget.Toast.LENGTH_LONG).show()
            return
        }
        var dialog: android.app.Dialog? = null
        com.diriktv.sidekick.data.Backup.onRestoreOffered = { backup ->
            dialog?.dismiss()
            OptionSheet.confirm(act, act.getString(R.string.restore_confirm), restoreQuestion(backup), act.getString(R.string.restore_confirm_button), R.drawable.ic_refresh) {
                com.diriktv.sidekick.data.Backup.restore(act, backup)
                android.widget.Toast.makeText(act, R.string.restore_done, android.widget.Toast.LENGTH_SHORT).show()
                act.recreate()
            }
        }
        dialog = QrDialog.show(act, act.getString(R.string.settings_backup), act.getString(R.string.backup_qr_body),
            url) { if (com.diriktv.sidekick.data.Backup.onRestoreOffered != null) com.diriktv.sidekick.data.Backup.stop() }
    }

    private fun restoreQuestion(backup: org.json.JSONObject): String {
        val (favourites, watched, settings) = com.diriktv.sidekick.data.Backup.counts(backup)
        val res = act.resources
        return act.getString(R.string.restore_confirm_about,
            res.getQuantityString(R.plurals.restore_favourites, favourites, favourites),
            res.getQuantityString(R.plurals.restore_watched, watched, watched),
            res.getQuantityString(R.plurals.restore_settings, settings, settings))
    }

    /** How much the cache takes, measured off the main thread when Settings opens. */
    private var cacheSize: Long? = null

    private fun measureCache() {
        act.lifecycleScope.launch {
            cacheSize = com.diriktv.sidekick.data.CacheCleaner.size(act)
            render()
        }
    }

    private var current: Int = lastSection.coerceIn(0, sections.size - 1)
    private val sectionViews: List<TextView> = sections.mapIndexed { i, sec ->
        TextView(act, null, 0, R.style.NavItem).apply {
            setText(sec.title)
            font(AppFonts.Weight.MEDIUM)
            setCompoundDrawablesRelativeWithIntrinsicBounds(sec.icon, 0, 0, 0)
            compoundDrawablePadding = act.dp(12)
            background = null
            setOnFocusChangeListener { v, has ->
                if (has) {
                    sectionIndicator.moveTo(v, focused = true)
                    if (current != i) select(i)
                } else {
                    // Focus went to the settings on the right (or the side menu): rest on the open section.
                    v.post { if (sectionViews.none { it.isFocused }) sectionIndicator.moveTo(sectionViews[current], focused = false) }
                }
            }
            setOnClickListener { focusFirstRow() }
            setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_RIGHT -> focusFirstRow()
                    // The ends of the list stay put rather than wandering onto the nav rail.
                    KeyEvent.KEYCODE_DPAD_UP -> i == 0
                    KeyEvent.KEYCODE_DPAD_DOWN -> i == sections.size - 1
                    else -> false
                }
            }
            sectionList.addView(this, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, act.dp(42)).apply {
                bottomMargin = act.dp(6)
            })
        }
    }
    private var rows: List<Setting> = emptyList()

    /** Shows a section's rows. Only the right side is rebuilt, so focus on the section list stays put. */
    private fun select(i: Int) {
        val from = current
        current = i
        lastSection = i
        sectionViews.forEachIndexed { idx, v -> v.isActivated = idx == i }
        sectionViews[i].let { v -> v.post { if (!v.isFocused && sectionViews.none { it.isFocused }) sectionIndicator.moveTo(v, focused = false, animate = false) } }
        rows = sections[i].rows()
        container.removeAllViews()
        rows.forEach { container.addView(container.inflate(R.layout.item_setting)) }
        if (sections[i].id == SectionId.APP) container.addView(TextView(act).apply {
            text = act.getString(R.string.settings_app_tips, com.diriktv.sidekick.BuildConfig.VERSION_NAME)
            setTextColor(act.getColor(R.color.text_secondary))
            textSize = 12f
            font(AppFonts.Weight.REGULAR)
            setLineSpacing(0f, 1.3f)
            setPadding(act.dp(6), act.dp(16), 0, 0)
        })
        scroll.scrollTo(0, 0)
        render()
        if (sections[i].id == SectionId.PLAYBACK) checkDns()
        // Like the side menu's pages: moving down the sections, the new one rises from below;
        // moving up, it drops in from above (Settings → Appearance → Page transitions).
        container.animate().cancel()
        container.translationX = 0f
        if (from != i && prefs.pageTransitions && !act.motionOff()) {
            container.alpha = 0f
            container.translationY = (if (i > from) 1 else -1) * act.dp(36).toFloat()
            container.animate().alpha(1f).translationY(0f).setDuration(280)
                .setInterpolator(android.view.animation.DecelerateInterpolator(2f)).start()
        } else {
            container.alpha = 1f
            container.translationY = 0f
        }
    }

    private fun focusFirstRow(): Boolean = container.getChildAt(0)?.requestFocus() ?: false

    /** Updates the rows' contents in place (rebuilding would drop focus). */
    private fun render() {
        rows.forEachIndexed { i, row -> container.getChildAt(i)?.let { bindRow(it, row) } }
    }

    /** Finds out which DNS is answering, for its row. */
    private fun checkDns() = com.diriktv.sidekick.data.AppDns.check { if (!act.isDestroyed) render() }

    private val iconTint by lazy { act.getColorStateList(R.color.on_focus_primary) }

    init {
        select(current)
    }

    private fun bindRow(v: View, row: Setting) {
        val avatar = row.avatar?.invoke()
        v.findViewById<ImageView>(R.id.icon).apply {
            if (avatar != null) {
                imageTintList = null
                layoutParams = layoutParams.apply { width = act.dp(30); height = act.dp(30) }
                loadAvatar(avatar, prefs.accountName)
            } else {
                imageTintList = iconTint
                layoutParams = layoutParams.apply { width = act.dp(22); height = act.dp(22) }
                setImageResource(row.icon)
            }
        }
        v.findViewById<TextView>(R.id.title).text = row.title()
        val summary = row.summary()
        v.findViewById<TextView>(R.id.summary).apply { text = summary; setVisible(summary.isNotEmpty()) }
        val value = row.value()
        v.findViewById<TextView>(R.id.value).apply {
            text = value.orEmpty()
            setVisible(value != null && row.toggle == null)
        }
        v.findViewById<LiquidToggle>(R.id.toggle).apply {
            setVisible(row.toggle != null)
            row.toggle?.let { setChecked(it(), animate = true) }
        }
        v.findViewById<View>(R.id.chevron).setVisible(row.toggle == null)
        v.setOnClickListener {
            row.onClick()
            if (row.toggle != null) render()
        }
        v.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> sectionViews[current].requestFocus()
                // The ends of the list stay put (holding ▼ used to run off onto the account at the
                // bottom of the side menu).
                KeyEvent.KEYCODE_DPAD_DOWN -> container.indexOfChild(v) == rows.size - 1
                KeyEvent.KEYCODE_DPAD_UP -> container.indexOfChild(v) == 0
                else -> false
            }
        }
    }

    private fun choose(
        title: Int,
        subtitle: Int?,
        options: List<String>,
        subs: List<String?> = emptyList(),
        values: List<String?> = emptyList(),
        subSizes: List<Float?> = emptyList(),
        selected: Int,
        onPick: (Int) -> Unit,
    ) {
        sheet.show(OptionSheet.Page(act.getString(title), eyebrow = act.getString(R.string.nav_settings), subtitle = subtitle?.let { act.getString(it) }) {
            options.mapIndexed { i, label ->
                OptionSheet.Item(label, sub = subs.getOrNull(i), value = values.getOrNull(i), checked = i == selected,
                    subSizeSp = subSizes.getOrNull(i)) {
                    onPick(i)
                    it.dismiss()
                    render()
                }
            }
        })
    }

    private fun fontMenu() {
        val fonts = AppFonts.Font.entries
        sheet.show(OptionSheet.Page(act.getString(R.string.settings_font), eyebrow = act.getString(R.string.nav_settings), subtitle = act.getString(R.string.settings_font_ask)) {
            fonts.map { f ->
                OptionSheet.Item(f.label.resolve(act), sub = act.getString(f.sub), checked = f == AppFonts.current(act),
                    labelFont = AppFonts.preview(act, f)) {
                    it.dismiss()
                    if (f != AppFonts.current(act)) {
                        prefs.font = f.key
                        // Every screen picks the font up as it's built: rebuild this one.
                        view.postDelayed({ act.recreate() }, 200)
                    }
                }
            }
        })
    }

    private fun hideCategoriesMenu() {
        var loaded: List<com.diriktv.sidekick.data.Category> = emptyList()
        sheet.show(OptionSheet.Page(act.getString(R.string.settings_hide_categories), eyebrow = act.getString(R.string.nav_settings),
            subtitle = act.getString(R.string.settings_hide_categories_ask)) {
            val hidden = prefs.hiddenCategories
            // Most-watched first, plus anything hidden earlier that isn't in that list.
            val names = (loaded.map { it.name } + hidden).distinctBy { it.lowercase() }
            if (loaded.isEmpty() && hidden.isEmpty()) listOf(OptionSheet.Item(act.getString(R.string.settings_categories_loading), shimmer = true) {})
            else names.map { name ->
                val isHidden = name.lowercase() in hidden
                OptionSheet.Item(name, value = if (isHidden) act.getString(R.string.settings_category_hidden) else null, checked = isHidden) {
                    prefs.hiddenCategories = if (isHidden) hidden - name.lowercase() else hidden + name.lowercase()
                    categoriesChanged = true
                    it.refresh()
                    render()
                }
            }
        })
        act.lifecycleScope.launch {
            loaded = runCatching {
                (1..2).flatMap { KickApi.categories(it, 40).items }.distinctBy { it.id }
            }.getOrDefault(emptyList())
            if (sheet.isShowing) sheet.refresh()
        }
    }

    private fun checkForUpdates() {
        android.widget.Toast.makeText(act, R.string.update_checking, android.widget.Toast.LENGTH_SHORT).show()
        act.lifecycleScope.launch {
            try {
                // Debug builds always offer the latest release, so the update screens can be tried.
                val release = com.diriktv.sidekick.data.Updater.checkNow(force = com.diriktv.sidekick.BuildConfig.DEBUG)
                if (release != null) UpdateFlow(act, release).show()
                else android.widget.Toast.makeText(act, R.string.update_latest, android.widget.Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                val why = if (com.diriktv.sidekick.data.KickErrors.isOffline(e)) R.string.update_check_offline else R.string.update_check_failed
                android.widget.Toast.makeText(act, why, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun aboutMenu() {
        sheet.show(OptionSheet.Page("Sidekick ${com.diriktv.sidekick.BuildConfig.VERSION_NAME}", eyebrow = act.getString(R.string.about),
            subtitle = act.getString(R.string.about_subtitle)) {
            listOf(
                OptionSheet.Item(act.getString(R.string.about_unofficial), icon = R.drawable.ic_info,
                    sub = act.getString(R.string.about_unofficial_about)) {},
                OptionSheet.Item(act.getString(R.string.about_privacy), icon = R.drawable.ic_account,
                    sub = act.getString(if (com.diriktv.sidekick.data.ProblemReports.available) R.string.about_privacy_about_reports
                        else R.string.about_privacy_about)) {},
                OptionSheet.Item(act.getString(R.string.about_open_source), icon = R.drawable.ic_text,
                    sub = "github.com/${com.diriktv.sidekick.data.Updater.REPO}") {},
            )
        })
    }

    /** Sign-in, or the signed-in account's options (from the account at the bottom of the menu). */
    fun openAccount() = accountMenu()

    private fun accountMenu() {
        if (!Follows.signedIn) {
            act.startActivity(android.content.Intent(act, LoginActivity::class.java))
            return
        }
        sheet.show(OptionSheet.Page(prefs.accountName ?: act.getString(R.string.settings_account), eyebrow = act.getString(R.string.account_eyebrow),
            subtitle = if (Follows.sessionExpired) act.getString(R.string.account_expired) else null) {
            listOfNotNull(
                if (Follows.sessionExpired) OptionSheet.Item(act.getString(R.string.account_sign_in_again), icon = R.drawable.ic_account) {
                    it.dismiss()
                    act.startActivity(android.content.Intent(act, LoginActivity::class.java))
                } else null,
                OptionSheet.Item(act.getString(R.string.account_refresh_follows), icon = R.drawable.ic_refresh) {
                    Follows.invalidate(); onChanged(); it.dismiss()
                },
                OptionSheet.Item(act.getString(R.string.account_sign_out), sub = act.getString(R.string.account_sign_out_about), icon = R.drawable.ic_logout) {
                    Follows.signOut(act); it.dismiss(); render(); onChanged()
                    (act as? MainActivity)?.showAccount()
                },
            )
        })
    }

    fun onResume() = render()

    override fun onShown() {
        render()
        measureCache()
    }

    override fun focusContent(): Boolean = sectionViews[current].requestFocus()
}
