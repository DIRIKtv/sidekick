package com.diriktv.sidekick.ui

import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.View
import android.widget.TextView
import androidx.activity.addCallback
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import com.diriktv.sidekick.R

class MainActivity : FragmentActivity() {
    private lateinit var content: ContentFrame
    private lateinit var navItems: List<TextView>
    private val pages = arrayOfNulls<MainPage>(6)
    private var active = -1
    private var lastBack = 0L
    /** The page the app opens on (Settings → Start-up page); Back returns there before exiting. */
    private var home = 0
    private val liveListener: () -> Unit = { showLiveCount() }
    private val dropsListener: () -> Unit = { showDropsBadge() }
    /** Keeps the live count beside Following fresh while the main screen is up. */
    private val liveTick = object : Runnable {
        override fun run() {
            lifecycleScope.launch { runCatching { com.diriktv.sidekick.data.Follows.liveNow(this@MainActivity, maxAgeMs = 90_000) } }
            content.postDelayed(this, 120_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Theme_Sidekick) // swap out the launch screen
        super.onCreate(savedInstanceState)
        AppFonts.install(this)
        window.setBackgroundDrawableResource(R.color.bg)
        setContentView(R.layout.activity_main)
        content = findViewById(R.id.content)
        navItems = listOf(R.id.navHome, R.id.navFollowing, R.id.navBrowse, R.id.navSearch, R.id.navDrops, R.id.navSettings)
            .map { findViewById(it) }
        content.leftExit = { navItems.getOrNull(active) }
        indicator = findViewById(R.id.navIndicator)
        findViewById<View>(R.id.nav).background = SoftEdgeBackground(this)

        navItems.forEachIndexed { i, item ->
            item.setOnFocusChangeListener { _, has ->
                if (!has) {
                    // Focus left the menu: the highlight settles back on the page that's open.
                    item.post { if (navItems.none { it.isFocused }) indicator.moveTo(navItems[active], focused = false) }
                    return@setOnFocusChangeListener
                }
                indicator.moveTo(item, focused = true)
                // Only a key press moves between pages. Focus also lands here when a focused card
                // disappears (a list refreshing); that mustn't switch pages, so put it back.
                if (i == active || SystemClock.uptimeMillis() - lastKeyAt < 600) show(i)
                else item.post { navItems[active].requestFocus() }
            }
            item.setOnClickListener { pages[i]?.focusContent() }
            item.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    pages[i]?.focusContent() ?: false
                } else false
            }
        }
        findViewById<View>(R.id.navAccount).apply {
            // Signed out it opens sign-in; signed in, the account's options (in Settings).
            setOnClickListener { (page(5) as SettingsPage).openAccount() }
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    pages[active]?.focusContent() ?: false
                } else event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_DOWN
            }
        }
        // Back via the dispatcher: Android 16+ no longer calls onBackPressed for apps targeting it.
        onBackPressedDispatcher.addCallback(this) { handleBack() }
        if (savedInstanceState == null) raiseCurtain()
        home = com.diriktv.sidekick.data.Prefs(this).startPage.coerceIn(0, 4)
        // Rebuilt after a font change: stay on the page that was open.
        val start = savedInstanceState?.getInt("page", home) ?: home
        if (curtain != null) {
            if (start == 0) (page(0) as HomePage).onFirstLoad = { liftCurtain() }
            else content.postDelayed({ liftCurtain() }, 400)
        }
        show(start)
        content.post { if (!pages[start]!!.focusContent()) navItems[start].requestFocus() }
        content.postDelayed({ (page(2) as BrowsePage).preload() }, 3000)
    }

    private fun page(i: Int): MainPage = pages[i] ?: when (i) {
        0 -> HomePage(this)
        1 -> FollowingPage(this)
        2 -> BrowsePage(this)
        3 -> SearchPage(this)
        4 -> DropsPage(this)
        else -> SettingsPage(this) { (pages[0] as? HomePage)?.reload() }
    }.also { pages[i] = it }

    private fun show(i: Int) {
        if (i == active) return
        val from = active
        active = i
        if (navItems.none { it.isFocused }) navItems[i].post { indicator.moveTo(navItems[i], focused = navItems[i].isFocused, animate = from >= 0) }
        navItems.forEachIndexed { idx, v -> v.isActivated = idx == i }
        val p = page(i)
        content.removeAllViews()
        (p.view.parent as? ViewGroup)?.removeView(p.view)
        content.addView(p.view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        p.view.animate().cancel()
        // The page comes in from the direction you moved in the menu: down the menu, it rises
        // from below; up the menu, it drops in from above.
        if (from >= 0 && com.diriktv.sidekick.data.Prefs(this).pageTransitions && !motionOff()) {
            val dir = if (i > from) 1 else -1
            p.view.alpha = 0f
            p.view.translationY = dir * dp(36).toFloat()
            p.view.translationX = 0f
            p.view.animate().alpha(1f).translationY(0f).setDuration(280)
                .setInterpolator(android.view.animation.DecelerateInterpolator(2f)).start()
        } else {
            p.view.alpha = 1f
            p.view.translationY = 0f
        }
        p.onShown()
    }

    private lateinit var indicator: NavIndicator
    private val clockTick = object : Runnable {
        override fun run() {
            val now = java.util.Date()
            findViewById<TextView>(R.id.navClock).text = android.text.format.DateFormat.getTimeFormat(this@MainActivity).format(now)
            findViewById<TextView>(R.id.navDate).text = Fmt.date(now.time, "EEEMMMd")
            content.postDelayed(this, 60_000 - System.currentTimeMillis() % 60_000 + 200)
        }
    }

    /** The account at the bottom of the menu: avatar and name, or a nudge to sign in. */
    fun showAccount() {
        val prefs = com.diriktv.sidekick.data.Prefs(this)
        val name = prefs.accountName?.takeIf { com.diriktv.sidekick.data.Follows.signedIn }
        val expired = com.diriktv.sidekick.data.Follows.sessionExpired
        findViewById<TextView>(R.id.navName).text = if (expired) getString(R.string.nav_sign_in_again) else name ?: getString(R.string.sign_in)
        findViewById<View>(R.id.navAccount).contentDescription = when {
            expired -> getString(R.string.nav_account_expired)
            name != null -> getString(R.string.signed_in_as, name)
            else -> getString(R.string.sign_in_to_kick)
        }
        findViewById<android.widget.ImageView>(R.id.navAvatar).apply {
            if (name != null) { imageTintList = null; loadAvatar(prefs.accountAvatar, name) }
            else { setImageResource(R.drawable.ic_account); imageTintList = getColorStateList(R.color.nav_text) }
        }
    }

    /** A green count on Drops while rewards are ready to claim. */
    private fun showDropsBadge() {
        val n = com.diriktv.sidekick.data.Drops.readyCount
        val gift = getDrawable(R.drawable.ic_gift)!!.mutate()
        val icon = if (n > 0) BadgedIcon(
            gift, badgeCount(n), getColor(R.color.kick_green),
            AppFonts.get(this, AppFonts.Weight.BOLD), textColor = 0xFF0B0E0F.toInt(),
        ) else gift
        navItems[4].setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null)
        navItems[4].contentDescription = if (n > 0) resources.getQuantityString(R.plurals.nav_drops_ready, n, n) else getString(R.string.nav_drops)
    }

    private fun badgeCount(n: Int) = if (n > 99) getString(R.string.nav_badge_many) else Fmt.number(n.toLong())

    /** A dot on Settings while a new version is waiting. */
    private fun showUpdateDot() {
        val icon = getDrawable(R.drawable.ic_tune)!!.mutate()
        val waiting = com.diriktv.sidekick.data.Updater.available != null
        navItems[5].setCompoundDrawablesRelativeWithIntrinsicBounds(
            if (waiting) BadgedIcon(icon, "", getColor(R.color.kick_green), AppFonts.get(this, AppFonts.Weight.BOLD), dot = true) else icon,
            null, null, null,
        )
    }

    private var curtain: LaunchCurtain? = null
    private var curtainAt = 0L

    /** Covers the screen with the launch logo until Home has something to show. */
    private fun raiseCurtain() {
        val c = LaunchCurtain(this)
        (window.decorView as ViewGroup).addView(c, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        curtain = c
        curtainAt = SystemClock.uptimeMillis()
        findViewById<View>(R.id.navLogo).alpha = 0f
        // Never wait on a slow network for more than a few seconds.
        content.postDelayed({ liftCurtain() }, 6_000)
    }

    /**
     * The logo flies into its place in the side menu, the menu items slide in after it one by one,
     * and the page rises into place.
     */
    private fun liftCurtain() {
        val c = curtain ?: return
        val wait = 650 - (SystemClock.uptimeMillis() - curtainAt)
        if (wait > 0) {
            content.postDelayed({ liftCurtain() }, wait)
            return
        }
        curtain = null
        val logo = findViewById<View>(R.id.navLogo)
        val loc = IntArray(2).also { logo.getLocationInWindow(it) }
        c.reveal(android.graphics.Rect(loc[0], loc[1], loc[0] + logo.width, loc[1] + logo.height)) { logo.alpha = 1f }
        if (motionOff()) return
        val ease = android.view.animation.DecelerateInterpolator(2f)
        indicator.alpha = 0f
        indicator.animate().alpha(1f).setStartDelay(300L + active * 55L).setDuration(380).start()
        navItems.forEachIndexed { i, v ->
            v.alpha = 0f
            v.translationX = -dp(28).toFloat()
            v.animate().alpha(1f).translationX(0f).setStartDelay(300L + i * 55L).setDuration(380).setInterpolator(ease).start()
        }
        content.alpha = 0f
        content.translationY = dp(32).toFloat()
        content.animate().alpha(1f).translationY(0f).setStartDelay(380).setDuration(460).setInterpolator(ease).start()
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        // Restoring the views puts focus back on the nav rail; send it into the page instead.
        content.post { pages[active]?.focusContent() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("page", active)
    }

    /** Each time the app is opened, look for a release (per the update setting) once Home has settled. */
    private fun checkForUpdateOnOpen() {
        if (!com.diriktv.sidekick.data.Updater.openedPending) return
        com.diriktv.sidekick.data.Updater.openedPending = false
        // The app crashed last time: offer to report it (nothing leaves the TV unless they do). With
        // problem reports on, it has been sent already.
        if (!com.diriktv.sidekick.data.ProblemReports.enabled && com.diriktv.sidekick.data.CrashReports.pending(this) != null) {
            content.postDelayed({ if (!isFinishing && hasWindowFocus()) offerCrashReport() }, 2500)
            return
        }
        content.postDelayed({
            lifecycleScope.launch {
                // Just updated: show what changed (and leave the update check for next time).
                if (showWhatsNew()) return@launch
                val release = com.diriktv.sidekick.data.Updater.checkIfDue(this@MainActivity)
                showUpdateDot()
                if (release == null) return@launch
                if (!isFinishing && hasWindowFocus()) UpdateFlow(this@MainActivity, release).show()
            }
        }, 2500)
    }

    /**
     * The first time the app opens after an update, the new version's release notes as a sheet.
     * Returns true when it showed them. A fresh install doesn't get them (it's all new).
     */
    private suspend fun showWhatsNew(): Boolean {
        val prefs = com.diriktv.sidekick.data.Prefs(this)
        val version = com.diriktv.sidekick.BuildConfig.VERSION_NAME.removeSuffix("-debug")
        if (prefs.whatsNewSeen == version) return false
        val info = packageManager.getPackageInfo(packageName, 0)
        if (info.firstInstallTime == info.lastUpdateTime) {
            prefs.whatsNewSeen = version
            return false
        }
        val notes = com.diriktv.sidekick.data.Updater.notesFor(version) ?: return false // offline: next time
        val changes = com.diriktv.sidekick.data.ReleaseNotes.whatsNew(notes)
        prefs.whatsNewSeen = version
        if (changes.isEmpty() || isFinishing || !hasWindowFocus()) return false
        OptionSheet(this).show(OptionSheet.Page(getString(R.string.whats_new), eyebrow = "Sidekick $version") {
            changes.take(30).map { c -> OptionSheet.Item(c.title, sub = c.detail) { it.dismiss() } }
        })
        return true
    }

    private fun offerCrashReport() {
        if (com.diriktv.sidekick.data.CrashReports.pending(this) == null) return
        var reporting = false
        // Sending them automatically is offered here once, and otherwise only in Settings.
        val prefs = com.diriktv.sidekick.data.Prefs(this)
        val offerAuto = com.diriktv.sidekick.data.ProblemReports.available && !prefs.problemReportsOffered
        if (offerAuto) prefs.problemReportsOffered = true
        val sheet = OptionSheet(this)
        // Asked once: closing it with Back counts as "no".
        sheet.onDismiss = { if (!reporting) com.diriktv.sidekick.data.CrashReports.clear(this) }
        sheet.show(OptionSheet.Page(getString(R.string.crash_title), eyebrow = getString(R.string.crash_eyebrow),
            subtitle = getString(R.string.feedback_after_crash)) {
            listOfNotNull(
                OptionSheet.Item(getString(R.string.feedback_after_crash_report), icon = R.drawable.ic_bug) { sheet ->
                    reporting = true
                    sheet.dismiss()
                    FeedbackDialog.show(this, com.diriktv.sidekick.data.Feedback.Kind.BUG, withCrash = true) { failed ->
                        if (!failed) com.diriktv.sidekick.data.CrashReports.clear(this)
                    }
                },
                if (offerAuto && !com.diriktv.sidekick.data.ProblemReports.enabled) OptionSheet.Item(getString(R.string.crash_send_automatically), icon = R.drawable.ic_check,
                    sub = getString(R.string.crash_send_automatically_about)) { sheet ->
                    com.diriktv.sidekick.data.ProblemReports.setEnabled(this, true)
                    android.widget.Toast.makeText(this, R.string.crash_automatic_on, android.widget.Toast.LENGTH_LONG).show()
                    sheet.refresh()
                } else null,
                OptionSheet.Item(getString(R.string.crash_dont_report), icon = R.drawable.ic_close) { sheet ->
                    com.diriktv.sidekick.data.CrashReports.clear(this)
                    sheet.dismiss()
                },
            )
        })
    }

    /** A red count of live followed channels on the Following heart (nothing when none are). */
    private fun showLiveCount() {
        val n = com.diriktv.sidekick.data.Follows.liveCount
        val heart = getDrawable(R.drawable.ic_heart)!!.mutate()
        val icon = if (n > 0) BadgedIcon(heart, badgeCount(n), getColor(R.color.live_red),
            AppFonts.get(this, AppFonts.Weight.BOLD)) else heart
        navItems[1].setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null)
        navItems[1].contentDescription = if (n > 0) resources.getQuantityString(R.plurals.nav_following_live, n, n) else getString(R.string.following)
    }

    private val sessionListener: () -> Unit = {
        showAccount()
        if (active == 4) pages[4]?.onShown()
        if (active == 5) pages[5]?.onShown()
    }

    /** The connection came back: whatever is open loads again instead of sitting on an error. */
    private val reconnected: () -> Unit = {
        if (!isFinishing) {
            (pages[0] as? HomePage)?.onReconnected()
            (pages[2] as? BrowsePage)?.onReconnected()
            (pages[4] as? DropsPage)?.onReconnected()
            if (active == 1) pages[1]?.onShown()
        }
    }

    override fun onStart() {
        super.onStart()
        com.diriktv.sidekick.data.Follows.liveListeners += liveListener
        com.diriktv.sidekick.data.Follows.sessionListeners += sessionListener
        com.diriktv.sidekick.data.Drops.listeners += dropsListener
        com.diriktv.sidekick.data.Network.onReconnected += reconnected
        showLiveCount()
        showDropsBadge()
        if (com.diriktv.sidekick.data.Follows.signedIn && !com.diriktv.sidekick.data.Follows.sessionExpired) {
            lifecycleScope.launch { runCatching { com.diriktv.sidekick.data.Drops.load(maxAgeMs = 120_000L) } }
        }
        content.post(liveTick)
        content.post(clockTick)
        showAccount()
        showUpdateDot()
    }

    override fun onStop() {
        com.diriktv.sidekick.data.Follows.liveListeners -= liveListener
        com.diriktv.sidekick.data.Follows.sessionListeners -= sessionListener
        com.diriktv.sidekick.data.Drops.listeners -= dropsListener
        com.diriktv.sidekick.data.Network.onReconnected -= reconnected
        content.removeCallbacks(liveTick)
        content.removeCallbacks(clockTick)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        checkForUpdateOnOpen()
        // Favorites or drops may have changed in the player or channel screen.
        if (active == 1) pages[1]?.onShown()
        if (active == 0) pages[0]?.onShown()
        if (active == 4) pages[4]?.onShown()
        if (active == 5) pages[5]?.onShown()
    }

    private fun handleBack() {
        val focus = currentFocus
        if (focus != null && focus !in navItems) {
            navItems[active].requestFocus()
            return
        }
        if (active != home) {
            navItems[home].requestFocus()
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastBack < 2000) {
            finish()
        } else {
            lastBack = now
            android.widget.Toast.makeText(this, R.string.press_back_again, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private var lastKeyAt = 0L

    // Overriding Activity.dispatchKeyEvent is standard; lint trips on AndroidX's restricted override of it.
    @android.annotation.SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) lastKeyAt = SystemClock.uptimeMillis()
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // Menu on the home screen refreshes.
        if (keyCode == KeyEvent.KEYCODE_MENU && active == 0) {
            (pages[0] as? HomePage)?.reload()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
