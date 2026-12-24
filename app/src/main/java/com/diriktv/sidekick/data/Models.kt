package com.diriktv.sidekick.data

import com.diriktv.sidekick.R

/** A live stream as shown on a browse card. */
data class LiveStream(
    val slug: String,
    val username: String,
    val title: String,
    val viewers: Int,
    val thumbnail: String?,
    val avatar: String?,
    val category: String?,
    val language: String?,
    val startTime: String?,
)

data class Category(
    val id: Int,
    val name: String,
    val slug: String,
    val viewers: Int,
    val banner: String?,
)

data class ChannelInfo(
    val id: Int,
    /** The owner's user id (7TV keys channels by it). */
    val userId: Int = 0,
    val slug: String,
    val username: String,
    val bio: String?,
    val avatar: String?,
    val banner: String?,
    val followers: Int,
    val verified: Boolean,
    val chatroomId: Int,
    val playbackUrl: String?,
    val isLive: Boolean,
    val liveTitle: String?,
    val liveViewers: Int,
    val liveCategory: String?,
    val liveStartTime: String?,
    val liveThumbnail: String?,
    /** Current broadcast id (needed for Kick's watch-time / drops tracking). */
    val liveStreamId: Int = 0,
    /** Current broadcast's primary subcategory id (matches Kick drop campaigns). */
    val liveCategoryId: Int = 0,
    /** Optional VOD uuid for the in-progress broadcast (sent with watch events when present). */
    val liveVodId: String? = null,
    /** Channel-specific subscriber badges: months required -> image URL. */
    val subscriberBadges: List<Pair<Int, String>> = emptyList(),
    /** Slow mode, followers-only and so on, as they were when the channel was looked up. */
    val chatModes: ChatModes = ChatModes(),
    /** The channel's links (Instagram, X, YouTube…): name and address. */
    val socials: List<Pair<String, String>> = emptyList(),
)

data class Video(
    val uuid: String,
    val title: String,
    /** Usually empty: Kick gives the address out when it's played ([KickApi.recording]). */
    val source: String,
    val thumbnail: String?,
    val durationMs: Long,
    val views: Int,
    val createdAt: String?,
    val category: String?,
    /** True for the recording of a broadcast that is still live. */
    val isLive: Boolean = false,
)

data class Clip(
    val id: String,
    val title: String,
    val source: String,
    val thumbnail: String?,
    val durationMs: Long,
    val views: Int,
    val createdAt: String?,
    val category: String?,
    val channelSlug: String,
    val channelName: String,
    val channelAvatar: String?,
)

data class SearchChannel(
    val slug: String,
    val username: String,
    val avatar: String?,
    val followers: Int,
    val isLive: Boolean,
    val verified: Boolean,
)

/** What a search finds: channels (live ones first is up to the caller) and categories. */
data class SearchResults(val channels: List<SearchChannel>, val categories: List<Category>)

data class Page<T>(val items: List<T>, val next: String?)

/** One reward inside a Kick Drops campaign. Watch requirements and progress are in minutes. */
data class DropReward(
    val id: String,
    val name: String,
    val imageUrl: String?,
    val requiredMinutes: Int,
    val watchedMinutes: Int = 0,
    /** 0.0..1.0 fraction reported by Kick's progress endpoint (or derived from watched/required). */
    val progress: Double = 0.0,
    val claimed: Boolean = false,
    val inAppType: String? = null,
) {
    /** Kick's name for it, or a plain "Drop reward" when it has none. */
    val title: UiText get() = if (name.isEmpty()) uiText(R.string.drops_unnamed_reward) else UiText.Plain(name)

    val readyToClaim: Boolean
        get() = !claimed && (progress >= 1.0 - 1e-6 || (requiredMinutes > 0 && watchedMinutes >= requiredMinutes))

    val percent: Int
        get() = when {
            claimed -> 100
            requiredMinutes > 0 -> ((watchedMinutes * 100) / requiredMinutes).coerceIn(0, 100)
            else -> (progress * 100.0).toInt().coerceIn(0, 100)
        }

    val remainingMinutes: Int
        get() = (requiredMinutes - watchedMinutes).coerceAtLeast(0)
}

/** A Kick Drops campaign with its rewards, eligible channels (empty = any channel in [categoryId]) and user progress. */
data class DropCampaign(
    val id: String,
    val name: String,
    val status: String,
    val categoryId: Int,
    val categoryName: String,
    val categorySlug: String? = null,
    val categoryImage: String? = null,
    val organization: String? = null,
    val organizationLogo: String? = null,
    val startsAt: String? = null,
    val endsAt: String? = null,
    val connectUrl: String? = null,
    val url: String? = null,
    /** Lowercase slugs of participating channels; empty means any live stream in [categoryId]. */
    val channelSlugs: List<String> = emptyList(),
    val rewards: List<DropReward> = emptyList(),
    /** Cumulative watch minutes credited to this campaign for the signed-in account. */
    val progressMinutes: Int = 0,
    /** Whether the user's game account is linked for this campaign, when reported by Kick. */
    val accountConnected: Boolean? = null,
) {
    val isActive: Boolean
        get() = status.equals("active", true) || status.equals("in_progress", true)

    val claimableCount: Int get() = rewards.count { it.readyToClaim }

    val allClaimed: Boolean get() = rewards.isNotEmpty() && rewards.all { it.claimed }

    val maxRequiredMinutes: Int get() = rewards.maxOfOrNull { it.requiredMinutes } ?: 0

    val minRequiredMinutes: Int get() = rewards.filter { it.requiredMinutes > 0 }.minOfOrNull { it.requiredMinutes } ?: 0

    /** Progress fraction (0..1) across the campaign's full watch requirement. */
    val overallProgress: Float
        get() = when {
            allClaimed -> 1f
            maxRequiredMinutes > 0 -> (progressMinutes.toFloat() / maxRequiredMinutes).coerceIn(0f, 1f)
            rewards.isNotEmpty() -> rewards.map { it.progress.toFloat() }.average().toFloat().coerceIn(0f, 1f)
            else -> 0f
        }

    /** True when watching [slug] in [liveCategoryId] counts toward this campaign. */
    fun matchesChannel(slug: String, liveCategoryId: Int): Boolean {
        if (!isActive || rewards.isEmpty()) return false
        if (channelSlugs.isNotEmpty()) return slug.lowercase() in channelSlugs
        return categoryId > 0 && categoryId == liveCategoryId
    }

    companion object {
        /** Formats drop watch time like "30m", "2h", "2h 30m". */
        fun formatMinutes(minutes: Int): UiText {
            val m = minutes.coerceAtLeast(0)
            return when {
                m >= 60 && m % 60 == 0 -> uiText(R.string.duration_hours, m / 60)
                m >= 60 -> uiText(R.string.duration_hours_minutes, m / 60, m % 60)
                else -> uiText(R.string.duration_minutes, m)
            }
        }
    }
}
