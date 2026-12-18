package com.diriktv.sidekick.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Shared Kick Drops & Rewards repository: caches active campaigns + the signed-in account's
 * progress, claims rewards, and notifies the main navigation badge whenever claimable drops change.
 */
object Drops {
    private val lock = Mutex()
    private val main = Handler(Looper.getMainLooper())

    @Volatile var campaigns: List<DropCampaign> = emptyList()
        private set

    @Volatile private var cachedAt = 0L

    /** Number of unclaimed rewards whose watch time is complete (for the nav badge). */
    @Volatile var readyCount: Int = 0
        private set

    /** Called on the main thread when [campaigns] or [readyCount] updates. */
    val listeners = CopyOnWriteArraySet<() -> Unit>()

    /** Rewards already announced in the player OSD or that failed auto-claim (e.g. unlinked game account). */
    private val announcedReady = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())
    private val skippedAutoClaim = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    /** Clears cached drops and progress (on sign-in, sign-out or Clear cache). */
    fun invalidate() {
        cachedAt = 0L
        campaigns = emptyList()
        announcedReady.clear()
        skippedAutoClaim.clear()
        publishReady(0)
    }

    /**
     * Loads active/recent Kick drop campaigns merged with the signed-in account's progress.
     * Reuses the cached list for up to [maxAgeMs].
     */
    suspend fun load(maxAgeMs: Long = 60_000L): List<DropCampaign> = lock.withLock {
        val now = System.currentTimeMillis()
        if (campaigns.isNotEmpty() && now - cachedAt < maxAgeMs) return@withLock campaigns
        val fetched = coroutineScope {
            val baseJob = async { KickApi.dropCampaigns() }
            val progJob = if (Follows.signedIn && !Follows.sessionExpired) {
                async { runCatching { KickApi.dropProgressJson() }.getOrNull() }
            } else null
            val base = baseJob.await()
            val prog = progJob?.await()
            if (prog != null) KickParse.mergeDropProgress(base, prog) else base
        }
        campaigns = fetched
        cachedAt = System.currentTimeMillis()
        publishReady(fetched.sumOf { it.claimableCount })
        fetched
    }

    /** Active campaigns currently eligible on [slug] / [liveCategoryId] from the cached list. */
    fun forChannel(slug: String, liveCategoryId: Int): List<DropCampaign> =
        campaigns.filter { it.matchesChannel(slug, liveCategoryId) }

    /** All unclaimed rewards across cached campaigns that are ready to claim right now. */
    fun readyRewards(): List<Pair<DropCampaign, DropReward>> =
        campaigns.flatMap { c -> c.rewards.filter { it.readyToClaim }.map { c to it } }

    /**
     * Claims [rewardId] in [campaignId]. Returns null on success, or an error message on failure.
     */
    suspend fun claim(campaignId: String, rewardId: String): String? {
        val err = KickApi.claimDrop(campaignId, rewardId)
        if (err != null) return err
        markClaimed(campaignId, rewardId)
        return null
    }

    /** Claims every currently ready reward. Returns `(claimedCount, firstError)`. */
    suspend fun claimAllReady(): Pair<Int, String?> {
        val list = readyRewards()
        var claimed = 0
        var firstError: String? = null
        for ((c, r) in list) {
            val err = claim(c.id, r.id)
            if (err == null) claimed++ else if (firstError == null) firstError = err
        }
        return claimed to firstError
    }

    /** Result of a background progress refresh while watching a live stream. */
    data class AutoClaimResult(
        val claimed: List<DropReward> = emptyList(),
        val newlyReady: List<DropReward> = emptyList(),
    )

    /**
     * Refreshes progress while watching a live stream and, if `Settings → Auto-claim drops` is on,
     * automatically claims any reward that has reached 100%.
     */
    suspend fun checkAndAutoClaim(context: Context): AutoClaimResult {
        if (!Follows.signedIn || Follows.sessionExpired) return AutoClaimResult()
        val list = runCatching { load(maxAgeMs = 0L) }.getOrNull() ?: return AutoClaimResult()
        val autoClaim = Prefs(context).dropsAutoClaim
        val claimed = mutableListOf<DropReward>()
        val newlyReady = mutableListOf<DropReward>()
        for (c in list) {
            for (r in c.rewards) {
                if (!r.readyToClaim) continue
                if (autoClaim && r.id !in skippedAutoClaim) {
                    val err = claim(c.id, r.id)
                    if (err == null) {
                        claimed += r
                        announcedReady += r.id
                    } else {
                        // Don't hammer Kick every 3 minutes if the game account isn't linked yet.
                        if (!err.contains("internet", true) && !err.contains("Too many", true)) {
                            skippedAutoClaim += r.id
                        }
                        if (announcedReady.add(r.id)) newlyReady += r
                    }
                } else if (announcedReady.add(r.id)) {
                    newlyReady += r
                }
            }
        }
        return AutoClaimResult(claimed, newlyReady)
    }

    private fun markClaimed(campaignId: String, rewardId: String) {
        val updated = campaigns.map { c ->
            if (c.id != campaignId) c
            else {
                val rewards = c.rewards.map { r ->
                    if (r.id == rewardId) r.copy(claimed = true, progress = 1.0, watchedMinutes = r.requiredMinutes) else r
                }
                c.copy(rewards = rewards)
            }
        }
        campaigns = updated
        publishReady(updated.sumOf { it.claimableCount })
    }

    private fun publishReady(count: Int) {
        readyCount = count
        main.post { listeners.forEach { it() } }
    }
}
