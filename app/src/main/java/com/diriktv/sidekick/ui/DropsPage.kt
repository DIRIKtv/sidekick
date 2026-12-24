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
        const val CHIP_REFRESH = "refresh"
        const val CHIP_SIGN_IN = "sign_in"
        const val CHIP_AUTO_CLAIM = "auto_claim"
        const val CHIP_CLAIM_ALL = "claim_all"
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
                    act.getString(R.string.drops_empty)
                } else ""
                if (hadFocus || (items.isNotEmpty() && act.currentFocus == null)) list.post { focusContent() }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                progress.setVisible(false)
                if (adapter.itemCount == 0) errorRetry.show(act.getString(R.string.drops_error_load), e) { refresh(force = true) }
                else Toast.makeText(act, R.string.drops_error_refresh, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun chip(action: String, text: Int, icon: Int, wide: Boolean = true) = GridItem.Query(act.getString(text), action, icon, wide)

    private fun header(text: Int) = GridItem.Header(act.getString(text), id = text.toString())

    private fun build(): List<GridItem> {
        val items = mutableListOf<GridItem>()
        val signedIn = Follows.signedIn && !Follows.sessionExpired
        val readyCount = loaded.sumOf { it.claimableCount }

        if (!Follows.signedIn) {
            items += header(R.string.drops_signed_out)
            items += chip(CHIP_SIGN_IN, R.string.drops_chip_sign_in, R.drawable.ic_account)
        } else if (Follows.sessionExpired) {
            items += header(R.string.drops_sign_in_expired)
            items += chip(CHIP_SIGN_IN, R.string.drops_chip_sign_in_again, R.drawable.ic_account)
        }

        items += chip(CHIP_REFRESH, R.string.drops_chip_refresh, R.drawable.ic_refresh, wide = false)
        if (signedIn) items += chip(CHIP_AUTO_CLAIM, if (prefs.dropsAutoClaim) R.string.drops_chip_auto_claim_on else R.string.drops_chip_auto_claim_off, R.drawable.ic_bolt)
        if (signedIn && readyCount > 0) {
            items += GridItem.Query(act.resources.getQuantityString(R.plurals.drops_chip_claim_all, readyCount, readyCount), CHIP_CLAIM_ALL, R.drawable.ic_gift)
        }

        val visible = loaded.filter { it.isActive || it.claimableCount > 0 || it.progressMinutes > 0 || it.allClaimed }
        val ready = visible.filter { it.claimableCount > 0 }
        val inProgress = visible.filter { it.claimableCount == 0 && it.progressMinutes > 0 && !it.allClaimed }
        val active = visible.filter { it.isActive && it.claimableCount == 0 && it.progressMinutes == 0 && !it.allClaimed }
        val claimed = visible.filter { it.allClaimed && it.claimableCount == 0 }

        if (ready.isNotEmpty()) {
            items += header(R.string.drops_header_ready)
            items += ready.map { GridItem.Drop(it) }
        }
        if (inProgress.isNotEmpty()) {
            items += header(R.string.drops_header_in_progress)
            items += inProgress.sortedByDescending { it.overallProgress }.map { GridItem.Drop(it) }
        }
        if (active.isNotEmpty()) {
            items += header(R.string.drops_header_active)
            items += active.map { GridItem.Drop(it) }
        }
        if (claimed.isNotEmpty()) {
            items += header(R.string.drops_header_claimed)
            items += claimed.map { GridItem.Drop(it) }
        }
        return items
    }

    override fun onItemClick(item: GridItem) {
        when (item) {
            is GridItem.Query -> when (item.action) {
                CHIP_REFRESH -> refresh(force = true)
                CHIP_SIGN_IN -> act.startActivity(Intent(act, LoginActivity::class.java))
                CHIP_AUTO_CLAIM -> {
                    prefs.dropsAutoClaim = !prefs.dropsAutoClaim
                    adapter.submit(build())
                    Toast.makeText(
                        act,
                        if (prefs.dropsAutoClaim) R.string.drops_auto_claim_turned_on else R.string.drops_auto_claim_turned_off,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                CHIP_CLAIM_ALL -> claimAll()
            }
            is GridItem.Drop -> openCampaign(item.campaign.id)
            else -> super.onItemClick(item)
        }
    }

    private fun claimAll() {
        Toast.makeText(act, R.string.drops_claiming_all, Toast.LENGTH_SHORT).show()
        act.lifecycleScope.launch {
            val (claimed, err) = Drops.claimAllReady()
            loaded = Drops.campaigns
            adapter.submit(build())
            val msg = when {
                claimed > 0 && err == null -> act.resources.getQuantityString(R.plurals.drops_claimed_all, claimed, claimed)
                claimed > 0 && err != null ->
                    act.resources.getQuantityString(R.plurals.drops_claimed_some, claimed, claimed, err.resolve(act))
                else -> err?.resolve(act) ?: act.getString(R.string.drops_none_ready)
            }
            Toast.makeText(act, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun openCampaign(campaignId: String) {
        val current = { Drops.campaigns.firstOrNull { it.id == campaignId } ?: loaded.firstOrNull { it.id == campaignId } }
        val initial = current() ?: return
        val ends = Fmt.parseUtc(initial.endsAt)?.let {
            act.getString(R.string.drops_ends, Fmt.date(it, "MMMd"))
        }
        val subtitle = {
            val c = current() ?: initial
            Fmt.join(act, listOfNotNull(
                c.categoryName,
                c.organization?.takeIf { !it.equals(c.categoryName, true) },
                if (c.progressMinutes > 0) act.getString(R.string.drops_watched, time(c.progressMinutes)) else null,
                ends,
            ))
        }
        sheet.show(OptionSheet.Page(initial.name, eyebrow = act.getString(R.string.drops_campaign), subtitle = subtitle()) {
            val c = current() ?: initial
            val signedIn = Follows.signedIn && !Follows.sessionExpired
            buildList {
                if (c.isActive) {
                    add(
                        OptionSheet.Item(
                            act.getString(R.string.drops_watch_eligible),
                            sub = act.getString(
                                if (signedIn && prefs.dropsAutoTrack) R.string.drops_watch_eligible_about
                                else if (!signedIn) R.string.drops_watch_eligible_signed_out
                                else R.string.drops_watch_eligible_tracking_off
                            ),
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
                            act.getString(R.string.drops_link_account),
                            sub = if (c.accountConnected == false) act.getString(R.string.drops_link_account_required, c.categoryName)
                            else act.getString(R.string.drops_link_account_about),
                            icon = R.drawable.ic_phone,
                        ) { s ->
                            s.dismiss()
                            QrDialog.show(
                                act,
                                act.getString(R.string.drops_link_qr_title),
                                act.getString(R.string.drops_link_qr_body, c.organization ?: c.categoryName),
                                link,
                                link.removePrefix("https://").substringBefore('?').take(48),
                            )
                        }
                    )
                }
                add(
                    OptionSheet.Item(
                        act.getString(R.string.drops_manage),
                        sub = act.getString(R.string.drops_manage_about),
                        icon = R.drawable.ic_info,
                    ) { s ->
                        s.dismiss()
                        QrDialog.show(
                            act,
                            act.getString(R.string.drops_manage_qr_title),
                            act.getString(R.string.drops_manage_qr_body),
                            KICK_DROPS_URL,
                            "kick.com/drops/inventory",
                        )
                    }
                )
            }
        })
    }

    private fun time(minutes: Int) = DropCampaign.formatMinutes(minutes).resolve(act)

    private fun rewardItem(c: DropCampaign, r: DropReward, signedIn: Boolean): OptionSheet.Item {
        val name = r.title.resolve(act)
        val req = time(r.requiredMinutes)
        val watched = time(r.watchedMinutes)
        val sub = when {
            r.claimed -> act.getString(R.string.drops_reward_claimed, req)
            r.readyToClaim -> act.getString(R.string.drops_reward_ready, req)
            signedIn && r.watchedMinutes > 0 ->
                act.getString(R.string.drops_reward_progress, watched, req, time(r.remainingMinutes))
            signedIn -> act.getString(R.string.drops_reward_requires, req)
            else -> act.getString(R.string.drops_reward_requires_sign_in, req)
        }
        val value = when {
            r.claimed -> act.getString(R.string.drops_value_claimed)
            r.readyToClaim -> act.getString(R.string.drops_value_claim)
            signedIn && r.requiredMinutes > 0 -> Fmt.percent(r.percent)
            else -> req
        }
        return OptionSheet.Item(
            label = name,
            sub = sub,
            value = value,
            icon = R.drawable.ic_gift,
            checked = r.claimed,
        ) { s ->
            when {
                r.claimed -> Toast.makeText(act, act.getString(R.string.drops_already_claimed, name), Toast.LENGTH_SHORT).show()
                !signedIn -> {
                    s.dismiss()
                    act.startActivity(Intent(act, LoginActivity::class.java))
                }
                r.readyToClaim -> {
                    Toast.makeText(act, act.getString(R.string.drops_claiming, name), Toast.LENGTH_SHORT).show()
                    act.lifecycleScope.launch {
                        val err = Drops.claim(c.id, r.id)
                        loaded = Drops.campaigns
                        adapter.submit(build())
                        if (err == null) {
                            Toast.makeText(act, act.getString(R.string.drops_claimed, name), Toast.LENGTH_LONG).show()
                            if (s.isShowing) s.refresh()
                        } else {
                            Toast.makeText(act, err.text.resolve(act), Toast.LENGTH_LONG).show()
                        }
                    }
                }
                else -> s.push(eligibleStreamsPage(c, s))
            }
        }
    }

    private fun eligibleStreamsPage(c: DropCampaign, host: OptionSheet): OptionSheet.Page {
        var streams: List<LiveStream>? = null
        var failed = false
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
                failed = true
                streams = emptyList()
            }
            if (host.isShowing) host.refresh()
        }
        return OptionSheet.Page(
            act.getString(R.string.drops_streams_title),
            eyebrow = c.name,
            subtitle = act.getString(R.string.drops_streams_subtitle, c.categoryName),
        ) {
            val list = streams
            when {
                list == null -> listOf(OptionSheet.Item(act.getString(R.string.drops_streams_loading), shimmer = true) {})
                list.isEmpty() -> listOf(
                    OptionSheet.Item(
                        act.getString(if (failed) R.string.drops_streams_error else R.string.drops_streams_none),
                        sub = act.getString(R.string.drops_streams_none_about, c.categoryName),
                        icon = R.drawable.ic_info,
                    ) { host.back() }
                )
                else -> list.take(16).map { st ->
                    OptionSheet.Item(
                        st.username,
                        sub = Fmt.cleanTitle(st.title).ifEmpty { st.category }.orEmpty().take(72),
                        value = Fmt.count(act, st.viewers),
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
