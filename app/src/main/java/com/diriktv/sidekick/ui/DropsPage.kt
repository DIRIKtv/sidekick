package com.diriktv.sidekick.ui

import android.content.Intent
import android.widget.Toast
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.diriktv.sidekick.R
import com.diriktv.sidekick.data.DropCampaign
import com.diriktv.sidekick.data.DropReward
import com.diriktv.sidekick.data.Drops
import com.diriktv.sidekick.data.Follows
import com.diriktv.sidekick.data.KickApi
import com.diriktv.sidekick.data.LiveStream
import com.diriktv.sidekick.data.Prefs
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Drops & Rewards: active Kick drop campaigns, live watch-time progress, one-press claiming
 * (or automatic claiming), and direct jump to eligible live streams — all driven by the remote.
 */
class DropsPage(act: FragmentActivity) : GridPage(act, R.layout.page_grid, 4) {
    private val prefs = Prefs(act)
    private val sheet by lazy { OptionSheet(act) }
    private var job: Job? = null
    private var loaded: List<DropCampaign> = emptyList()

    private companion object {
        const val CHIP_REFRESH = "Refresh"
        const val CHIP_SIGN_IN = "Sign in to track & claim"
        const val CHIP_SIGN_IN_AGAIN = "Sign in again to track & claim"
        const val KICK_DROPS_URL = "https://kick.com/drops/inventory"
    }

    override fun onShown() = refresh(force = loaded.isEmpty())

    fun onReconnected() {
        if (loaded.isEmpty()) refresh(force = true)
    }

    fun refresh(force: Boolean = false) {
        job?.cancel()
        status.text = ""
        progress.setVisible(adapter.itemCount == 0 && !errorRetry.showing)
        job = act.lifecycleScope.launch {
            try {
                loaded = Drops.load(maxAgeMs = if (force) 0L else 45_000L)
                val hadFocus = list.hasFocus()
                val items = build()
                adapter.submit(items)
                progress.setVisible(false)
                errorRetry.hide()
                status.text = if (items.none { it is GridItem.Drop }) {
                    "No active Kick drop campaigns right now.\n\nWatch time is tracked automatically whenever a signed-in stream has active drops."
                } else ""
                if (hadFocus || (items.isNotEmpty() && act.currentFocus == null)) list.post { focusContent() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                progress.setVisible(false)
                if (adapter.itemCount == 0) errorRetry.show("Couldn't load drops", e) { refresh(force = true) }
                else Toast.makeText(act, "Couldn't refresh drops", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun autoClaimChip() = "Auto-claim: ${if (prefs.dropsAutoClaim) "On" else "Off"}"

    private fun claimAllChip(ready: Int) = if (ready == 1) "Claim 1 ready drop" else "Claim all $ready ready drops"

    private fun build(): List<GridItem> {
        val items = mutableListOf<GridItem>()
        val signedIn = Follows.signedIn && !Follows.sessionExpired
        val readyCount = loaded.sumOf { it.claimableCount }

        if (!Follows.signedIn) {
            items += GridItem.Header("Sign in to count watch time and claim Kick Drops automatically")
            items += GridItem.Query(CHIP_SIGN_IN)
        } else if (Follows.sessionExpired) {
            items += GridItem.Header("Your Kick sign-in has expired • sign in again to track and claim drops")
            items += GridItem.Query(CHIP_SIGN_IN_AGAIN)
        }

        items += GridItem.Query(CHIP_REFRESH)
        if (signedIn) items += GridItem.Query(autoClaimChip())
        if (signedIn && readyCount > 0) items += GridItem.Query(claimAllChip(readyCount))

        val visible = loaded.filter { it.isActive || it.claimableCount > 0 || it.progressMinutes > 0 || it.allClaimed }
        val ready = visible.filter { it.claimableCount > 0 }
        val inProgress = visible.filter { it.claimableCount == 0 && it.progressMinutes > 0 && !it.allClaimed }
        val active = visible.filter { it.isActive && it.claimableCount == 0 && it.progressMinutes == 0 && !it.allClaimed }
        val claimed = visible.filter { it.allClaimed && it.claimableCount == 0 }

        if (ready.isNotEmpty()) {
            items += GridItem.Header("Ready to claim")
            items += ready.map { GridItem.Drop(it) }
        }
        if (inProgress.isNotEmpty()) {
            items += GridItem.Header("In progress")
            items += inProgress.sortedByDescending { it.overallProgress }.map { GridItem.Drop(it) }
        }
        if (active.isNotEmpty()) {
            items += GridItem.Header("Active campaigns")
            items += active.map { GridItem.Drop(it) }
        }
        if (claimed.isNotEmpty()) {
            items += GridItem.Header("Claimed")
            items += claimed.map { GridItem.Drop(it) }
        }
        return items
    }

    override fun onItemClick(item: GridItem) {
        when (item) {
            is GridItem.Query -> when {
                item.text == CHIP_REFRESH -> refresh(force = true)
                item.text == CHIP_SIGN_IN || item.text == CHIP_SIGN_IN_AGAIN ->
                    act.startActivity(Intent(act, LoginActivity::class.java))
                item.text.startsWith("Auto-claim:") -> {
                    prefs.dropsAutoClaim = !prefs.dropsAutoClaim
                    adapter.submit(build())
                    Toast.makeText(
                        act,
                        if (prefs.dropsAutoClaim) "Auto-claim drops on" else "Auto-claim drops off",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                item.text.startsWith("Claim ") -> claimAll()
            }
            is GridItem.Drop -> openCampaign(item.campaign.id)
            else -> super.onItemClick(item)
        }
    }

    private fun claimAll() {
        Toast.makeText(act, "Claiming ready drops…", Toast.LENGTH_SHORT).show()
        act.lifecycleScope.launch {
            val (claimed, err) = Drops.claimAllReady()
            loaded = Drops.campaigns
            adapter.submit(build())
            val msg = when {
                claimed > 0 && err == null -> if (claimed == 1) "Claimed 1 drop!" else "Claimed $claimed drops!"
                claimed > 0 && err != null -> "Claimed $claimed; $err"
                else -> err ?: "No drops ready to claim right now."
            }
            Toast.makeText(act, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun openCampaign(campaignId: String) {
        val current = { Drops.campaigns.firstOrNull { it.id == campaignId } ?: loaded.firstOrNull { it.id == campaignId } }
        val initial = current() ?: return
        val ends = Fmt.parseUtc(initial.endsAt)?.let {
            "Ends " + SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(it))
        }
        val subtitle = {
            val c = current() ?: initial
            listOfNotNull(
                c.categoryName,
                c.organization?.takeIf { !it.equals(c.categoryName, true) },
                if (c.progressMinutes > 0) "${DropCampaign.formatMinutes(c.progressMinutes)} watched" else null,
                ends,
            ).joinToString(" • ")
        }
        sheet.show(OptionSheet.Page(initial.name, eyebrow = "Drops campaign", subtitle = subtitle()) {
            val c = current() ?: initial
            val signedIn = Follows.signedIn && !Follows.sessionExpired
            buildList {
                if (c.isActive) {
                    add(
                        OptionSheet.Item(
                            "Watch an eligible stream",
                            sub = if (signedIn && prefs.dropsAutoTrack) "Accumulates watch time automatically while playing"
                            else if (!signedIn) "Sign in under Settings → Account to earn watch time"
                            else "Enable Track drops watch time in Settings → Account",
                            icon = R.drawable.ic_play,
                            submenu = true,
                        ) { s -> s.push(eligibleStreamsPage(c, s)) }
                    )
                }
                for (r in c.rewards) {
                    add(rewardItem(c, r, signedIn))
                }
                if (c.connectUrl != null || c.accountConnected == false) {
                    val link = c.connectUrl ?: KICK_DROPS_URL
                    add(
                        OptionSheet.Item(
                            "Link game account",
                            sub = if (c.accountConnected == false) "Required before claiming rewards for ${c.categoryName}"
                            else "Scan with your phone to connect your account",
                            icon = R.drawable.ic_phone,
                        ) { s ->
                            s.dismiss()
                            QrDialog.show(
                                act,
                                "Link your account",
                                "Scan with your phone to connect your ${c.organization ?: c.categoryName} account to Kick so claimed drops arrive in-game.",
                                link,
                                link.removePrefix("https://").substringBefore('?').take(48),
                            )
                        }
                    )
                }
                add(
                    OptionSheet.Item(
                        "Manage on kick.com/drops",
                        sub = "Open your Kick Drops inventory on your phone",
                        icon = R.drawable.ic_info,
                    ) { s ->
                        s.dismiss()
                        QrDialog.show(
                            act,
                            "Kick Drops inventory",
                            "Scan with your phone to view linked game accounts and claimed rewards on Kick.",
                            KICK_DROPS_URL,
                            "kick.com/drops/inventory",
                        )
                    }
                )
            }
        })
    }

    private fun rewardItem(c: DropCampaign, r: DropReward, signedIn: Boolean): OptionSheet.Item {
        val req = DropCampaign.formatMinutes(r.requiredMinutes)
        val watched = DropCampaign.formatMinutes(r.watchedMinutes)
        val sub = when {
            r.claimed -> "Claimed • $req watched"
            r.readyToClaim -> "Watch time complete ($req) — select to claim now"
            signedIn && r.watchedMinutes > 0 ->
                "$watched / $req • watch ${DropCampaign.formatMinutes(r.remainingMinutes)} more"
            signedIn -> "Watch $req on an eligible stream"
            else -> "Requires $req watch time • sign in to track"
        }
        val value = when {
            r.claimed -> "Claimed"
            r.readyToClaim -> "Claim"
            signedIn && r.requiredMinutes > 0 -> "${r.percent}%"
            else -> req
        }
        return OptionSheet.Item(
            label = r.name,
            sub = sub,
            value = value,
            icon = R.drawable.ic_gift,
            checked = r.claimed,
        ) { s ->
            when {
                r.claimed -> Toast.makeText(act, "${r.name} is already claimed", Toast.LENGTH_SHORT).show()
                !signedIn -> {
                    s.dismiss()
                    act.startActivity(Intent(act, LoginActivity::class.java))
                }
                r.readyToClaim -> {
                    Toast.makeText(act, "Claiming ${r.name}…", Toast.LENGTH_SHORT).show()
                    act.lifecycleScope.launch {
                        val err = Drops.claim(c.id, r.id)
                        loaded = Drops.campaigns
                        adapter.submit(build())
                        if (err == null) {
                            Toast.makeText(act, "Claimed ${r.name}!", Toast.LENGTH_LONG).show()
                            if (s.isShowing) s.refresh()
                        } else {
                            Toast.makeText(act, err, Toast.LENGTH_LONG).show()
                        }
                    }
                }
                else -> s.push(eligibleStreamsPage(c, s))
            }
        }
    }

    private fun eligibleStreamsPage(c: DropCampaign, host: OptionSheet): OptionSheet.Page {
        var streams: List<LiveStream>? = null
        var error: String? = null
        act.lifecycleScope.launch {
            try {
                val direct = runCatching { KickApi.dropLivestreams(c.id, prefs.language) }.getOrDefault(emptyList())
                streams = when {
                    direct.isNotEmpty() -> direct
                    c.channelSlugs.isNotEmpty() -> {
                        c.channelSlugs.take(8).mapNotNull { slug ->
                            runCatching { KickApi.liveStream(slug, slug, null) }.getOrNull()
                        }
                    }
                    c.categoryId > 0 -> KickApi.livestreams(categoryId = c.categoryId, limit = 16).items
                    else -> emptyList()
                }.sortedByDescending { it.viewers }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "Couldn't load live streams for this campaign."
                streams = emptyList()
            }
            if (host.isShowing) host.refresh()
        }
        return OptionSheet.Page(
            "Eligible live streams",
            eyebrow = c.name,
            subtitle = "Pick a live stream to start accumulating watch time for ${c.categoryName}.",
        ) {
            val list = streams
            when {
                list == null -> listOf(OptionSheet.Item("Loading live streams…", shimmer = true) {})
                list.isEmpty() -> listOf(
                    OptionSheet.Item(
                        error ?: "No eligible channels are live right now",
                        sub = "Try again later or browse ${c.categoryName}",
                        icon = R.drawable.ic_info,
                    ) { host.back() }
                )
                else -> list.take(16).map { st ->
                    OptionSheet.Item(
                        st.username,
                        sub = Fmt.cleanTitle(st.title).ifEmpty { st.category }.orEmpty().take(72),
                        value = Fmt.count(st.viewers),
                        icon = R.drawable.ic_play,
                    ) { s ->
                        s.dismiss()
                        Nav.watchLive(act, st.slug)
                    }
                }
            }
        }
    }
}
