package com.diriktv.sidekick.data

import com.diriktv.sidekick.ui.Fmt
import com.diriktv.sidekick.ui.Img
import org.json.JSONArray
import org.json.JSONObject

/**
 * Turns Kick's JSON answers into the app's models. Kept apart from the network code (and free of
 * Android) so it can be tested against saved answers: Kick changes its response shapes now and
 * then, and a test catches that sooner than a viewer does.
 */
object KickParse {
    fun livestreams(text: String): Page<LiveStream> {
        val data = JSONObject(text).getJSONObject("data")
        val arr = data.optJSONArray("livestreams") ?: JSONArray()
        val items = (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val ch = o.optJSONObject("channel") ?: JSONObject()
            LiveStream(
                slug = ch.optString("slug"),
                username = ch.optString("username", ch.optString("slug")),
                title = o.optString("title"),
                viewers = o.optInt("viewer_count"),
                thumbnail = o.optJSONObject("thumbnail")?.optStringOrNull("src"),
                avatar = ch.optStringOrNull("profile_pic"),
                category = o.optJSONObject("category")?.optStringOrNull("name"),
                language = o.optStringOrNull("language"),
                startTime = o.optStringOrNull("start_time"),
            )
        }.filter { it.slug.isNotEmpty() }
        val next = data.optJSONObject("pagination")?.optStringOrNull("next_cursor")
        return Page(items, if (items.isEmpty()) null else next)
    }

    fun categories(text: String, page: Int): Page<Category> {
        val json = JSONObject(text)
        val arr = json.optJSONArray("data") ?: JSONArray()
        val items = (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Category(
                id = o.optInt("id"),
                name = o.optString("name"),
                slug = o.optString("slug"),
                viewers = o.optInt("viewers"),
                banner = o.optJSONObject("banner")?.let { b ->
                    Img.fromSrcset(b.optStringOrNull("responsive"), 340) ?: b.optStringOrNull("url")
                },
            )
        }
        val next = if (json.optStringOrNull("next_page_url") != null) (page + 1).toString() else null
        return Page(items, next)
    }

    fun channel(text: String): ChannelInfo {
        val o = JSONObject(text)
        val user = o.optJSONObject("user") ?: JSONObject()
        val live = o.optJSONObject("livestream")
        val liveCats = live?.optJSONArray("categories")
        return ChannelInfo(
            id = o.optInt("id"),
            userId = o.optInt("user_id", user.optInt("id")),
            slug = o.optString("slug"),
            username = user.optString("username", o.optString("slug")),
            bio = user.optStringOrNull("bio"),
            avatar = user.optStringOrNull("profile_pic"),
            banner = o.optJSONObject("banner_image")?.optStringOrNull("url")
                ?: o.optJSONObject("offline_banner_image")?.optStringOrNull("src"),
            followers = o.optInt("followers_count"),
            verified = o.opt("verified").let { it != null && it != JSONObject.NULL && it != false },
            chatroomId = o.optJSONObject("chatroom")?.optInt("id") ?: 0,
            chatModes = o.optJSONObject("chatroom")?.let { parseChatModes(it) } ?: ChatModes(),
            playbackUrl = o.optStringOrNull("playback_url"),
            isLive = live != null && live.optBoolean("is_live", true),
            liveTitle = live?.optStringOrNull("session_title"),
            liveViewers = live?.optInt("viewer_count") ?: 0,
            liveCategory = if (liveCats != null && liveCats.length() > 0) liveCats.getJSONObject(0).optStringOrNull("name") else null,
            liveStartTime = live?.optStringOrNull("start_time"),
            liveThumbnail = live?.optJSONObject("thumbnail")?.optStringOrNull("url"),
            liveStreamId = live?.optInt("id") ?: 0,
            liveCategoryId = if (liveCats != null && liveCats.length() > 0) liveCats.getJSONObject(0).optInt("id") else 0,
            liveVodId = live?.optStringOrNull("vod_id"),
            subscriberBadges = o.optJSONArray("subscriber_badges")?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    val b = arr.getJSONObject(i)
                    val url = b.optJSONObject("badge_image")?.optStringOrNull("src") ?: return@mapNotNull null
                    b.optInt("months") to url
                }.sortedBy { it.first }
            }.orEmpty(),
            socials = socials(user),
        )
    }

    /** The channel's links, as (name, address) in a fixed order; Kick stores most as a handle or path. */
    private fun socials(user: JSONObject): List<Pair<String, String>> {
        fun value(key: String) = user.optStringOrNull(key)?.trim()?.trim('/')?.takeIf { it.isNotEmpty() && it != "None" }
        fun link(key: String, name: String, base: String) = value(key)?.let { v ->
            name to if (v.startsWith("http")) v else base + v
        }
        return listOfNotNull(
            link("instagram", "Instagram", "https://instagram.com/"),
            link("twitter", "X", "https://x.com/"),
            link("youtube", "YouTube", "https://youtube.com/"),
            link("tiktok", "TikTok", "https://tiktok.com/@"),
            link("discord", "Discord", "https://discord.gg/"),
            link("facebook", "Facebook", "https://facebook.com/"),
        )
    }

    /** /channels/<slug>/livestream: the current broadcast, or null when offline. */
    fun liveStream(text: String, slug: String, username: String, avatar: String?): LiveStream? =
        JSONObject(text).optJSONObject("data")?.let {
            LiveStream(
                slug = slug,
                username = username,
                title = it.optString("session_title"),
                viewers = it.optInt("viewers"),
                thumbnail = it.optJSONObject("thumbnail")?.optStringOrNull("src"),
                avatar = avatar,
                category = it.optJSONObject("category")?.optStringOrNull("name"),
                language = it.optStringOrNull("language"),
                startTime = it.optStringOrNull("created_at"),
            )
        }

    fun clips(text: String, cursor: String?): Page<Clip> {
        val json = JSONObject(text)
        val arr = json.optJSONArray("clips") ?: JSONArray()
        val items = (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            val src = o.optStringOrNull("video_url") ?: o.optStringOrNull("clip_url") ?: return@mapNotNull null
            val ch = o.optJSONObject("channel") ?: JSONObject()
            Clip(
                id = o.optString("id"),
                title = o.optString("title"),
                source = src,
                thumbnail = o.optStringOrNull("thumbnail_url"),
                durationMs = o.optLong("duration") * 1000,
                views = o.optInt("view_count", o.optInt("views")),
                createdAt = o.optStringOrNull("created_at"),
                category = o.optJSONObject("category")?.optStringOrNull("name"),
                channelSlug = ch.optString("slug"),
                channelName = ch.optString("username", ch.optString("slug")),
                channelAvatar = ch.optStringOrNull("profile_picture"),
            )
        }.filter { it.channelSlug.isNotEmpty() }
        val next = json.optStringOrNull("nextCursor")
        return Page(items, if (items.isEmpty() || next == cursor) null else next)
    }

    fun videos(text: String): List<Video> {
        val arr = JSONArray(text)
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            val source = o.optStringOrNull("source").orEmpty()
            val video = o.optJSONObject("video")
            // Without either there's no way to play it.
            if (source.isEmpty() && video?.optStringOrNull("uuid") == null) return@mapNotNull null
            val cats = o.optJSONArray("categories")
            Video(
                uuid = video?.optStringOrNull("uuid") ?: o.optString("slug"),
                title = o.optString("session_title"),
                source = source,
                thumbnail = o.optJSONObject("thumbnail")?.optStringOrNull("src"),
                durationMs = o.optLong("duration"),
                views = video?.optInt("views") ?: o.optInt("views"),
                createdAt = o.optStringOrNull("start_time") ?: o.optStringOrNull("created_at"),
                category = if (cats != null && cats.length() > 0) cats.getJSONObject(0).optStringOrNull("name") else null,
                isLive = o.optBoolean("is_live"),
            )
        }
    }

    /** A past broadcast in Kick's newer list: the id it plays by, when it started and a picture from it. */
    class Recording(val id: String, val startMs: Long?, val thumbnail: String?)

    fun recordings(text: String): List<Recording> {
        val arr = JSONObject(text).optJSONArray("data") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optStringOrNull("id") ?: return@mapNotNull null
            Recording(id, Fmt.parseUtc(o.optStringOrNull("start_time")), o.optJSONObject("thumbnail")?.optStringOrNull("src"))
        }
    }

    /**
     * Each of [videos]' entry in the newer list, by its uuid. Broadcasts from before mid-December
     * 2026 have another id there, and only that one plays; when they started is the same in both.
     */
    fun matchRecordings(videos: List<Video>, recordings: List<Recording>): Map<String, Recording> {
        val byId = recordings.associateBy { it.id }
        val byStart = recordings.filter { it.startMs != null }.associateBy { it.startMs }
        return videos.mapNotNull { v ->
            (byId[v.uuid] ?: Fmt.parseUtc(v.createdAt)?.let { byStart[it] })?.let { v.uuid to it }
        }.toMap()
    }

    /** The channel's number, which the list of its past broadcasts repeats for each. */
    fun videosChannelId(text: String): Long? =
        JSONArray(text).optJSONObject(0)?.optLong("channel_id")?.takeIf { it > 0 }

    /**
     * Where a recording plays from: a broadcast that's still live has a "dvr" address, a finished
     * one a "vod" address that stops working after a while. Null when Kick doesn't give one out.
     */
    fun recording(text: String): String? = JSONObject(text).optJSONObject("playback_url")
        ?.let { it.optStringOrNull("dvr") ?: it.optStringOrNull("vod") }

    fun search(text: String): SearchResults {
        val json = JSONObject(text)
        val arr = json.optJSONArray("channels") ?: JSONArray()
        val channels = (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val user = o.optJSONObject("user") ?: JSONObject()
            SearchChannel(
                slug = o.optString("slug"),
                username = user.optString("username", o.optString("slug")),
                avatar = user.optStringOrNull("profilePic") ?: user.optStringOrNull("profile_pic"),
                followers = o.optInt("followers_count", o.optInt("followersCount")),
                isLive = o.optBoolean("isLive"),
                verified = o.opt("verified").let { it != null && it != JSONObject.NULL && it != false },
            )
        }.filter { it.slug.isNotEmpty() }
        val cats = json.optJSONArray("categories") ?: JSONArray()
        val categories = (0 until cats.length()).map { i ->
            val o = cats.getJSONObject(i)
            Category(
                id = o.optInt("id"),
                name = o.optString("name"),
                slug = o.optString("slug"),
                viewers = o.optInt("viewers"),
                banner = o.optJSONObject("banner")?.let { b ->
                    Img.fromSrcset(b.optStringOrNull("srcset"), 340) ?: b.optStringOrNull("src")
                },
            )
        }.filter { it.id != 0 }
        return SearchResults(channels, categories)
    }

    /**
     * Categories found for [query] with the one most likely meant first: the one called exactly
     * that, then by viewers. Kick lists "Roblox Studio" before "Roblox".
     */
    fun bestFirst(categories: List<Category>, query: String): List<Category> =
        categories.sortedWith(compareByDescending<Category> { it.name.equals(query.trim(), ignoreCase = true) }.thenByDescending { it.viewers })

    fun recentChat(text: String): KickApi.RecentChat {
        val data = JSONObject(text).optJSONObject("data")
        val pinned = data?.optJSONObject("pinned_message")?.optJSONObject("message")?.let { parseChatMessage(it) }
        val arr = data?.optJSONArray("messages") ?: JSONArray()
        val messages = (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let { o -> runCatching { parseChatMessage(o) }.getOrNull() } }
        // Kick lists them newest first.
        return KickApi.RecentChat(pinned, messages.sortedBy { it.receivedAt })
    }

    /** How long a decided (or cancelled) prediction stays up so the result can be seen. */
    const val DECIDED_SHOW_MS = 2 * 60_000L
    /** A prediction locked this long ago without a result has been forgotten about. */
    const val LOCKED_SHOW_MS = 2 * 60 * 60_000L

    /**
     * The channel's latest prediction, or null when it isn't worth showing. Kick returns the
     * latest one however old: from an earlier broadcast, locked hours ago and never decided, or
     * decided long ago. [streamStartMs] is when the current broadcast began (0 if unknown).
     */
    fun prediction(text: String, now: Long = System.currentTimeMillis(), streamStartMs: Long = 0): ChatPoll? {
        val p = JSONObject(text).optJSONObject("data")?.optJSONObject("prediction") ?: return null
        val outcomes = p.optJSONArray("outcomes") ?: JSONArray()
        val state = p.optString("state").uppercase()
        val created = Fmt.parseUtc(p.optStringOrNull("created_at")) ?: return null
        val updated = Fmt.parseUtc(p.optStringOrNull("updated_at")) ?: created
        val locked = Fmt.parseUtc(p.optStringOrNull("locked_at"))
        val ends = created + p.optInt("duration") * 1000L
        // Made during an earlier broadcast.
        if (streamStartMs > 0 && created < streamStartMs - 60_000) return null
        when (state) {
            "RESOLVED", "CANCELLED" -> if (now - updated > DECIDED_SHOW_MS) return null
            "LOCKED" -> if (now - (locked ?: updated) > LOCKED_SHOW_MS) return null
            // Voting should have closed long ago but nothing moved it on.
            "ACTIVE" -> if (now - ends > LOCKED_SHOW_MS) return null
            else -> return null
        }
        return ChatPoll(
            kind = ChatPoll.PREDICTION,
            title = p.optString("title"),
            options = (0 until outcomes.length()).map { i ->
                val oc = outcomes.getJSONObject(i)
                ChatPoll.Option(oc.optString("title"), oc.optLong("total_vote_amount"), oc.optString("id") == p.optString("winning_outcome_id"),
                    id = oc.optString("id"))
            },
            secondsLeft = if (state == "ACTIVE") ((ends - now) / 1000).toInt().coerceAtLeast(0) else 0,
            state = state,
            id = p.optString("id"),
        )
    }

    /** The newest broadcast's end time (UTC ms) from a channel's past broadcasts, or null. */
    fun lastLive(videos: List<Video>): Long? = videos.mapNotNull { v ->
        Fmt.parseUtc(v.createdAt)?.let { it + (if (v.isLive) 0 else v.durationMs) }
    }.maxOrNull()

    /** CDN base for Kick's relative drop reward image paths (`drops/reward-image/...`). */
    const val DROPS_CDN = "https://ext.cdn.kick.com/"

    /** Resolves a Kick drop image path (relative or absolute) to a full URL. */
    fun dropImageUrl(raw: String?): String? {
        val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (s.startsWith("http://", true) || s.startsWith("https://", true)) s
        else DROPS_CDN + s.trimStart('/')
    }

    /** Caps a reward's raw `required_units` by the campaign window when Kick ships an oversized value. */
    private fun cappedMinutes(units: Int, startsAt: String?, endsAt: String?): Int {
        if (units <= 0) return 0
        val start = Fmt.parseUtc(startsAt) ?: return units
        val end = Fmt.parseUtc(endsAt) ?: return units
        val window = ((end - start) / 60_000L).toInt()
        return if (window > 0) minOf(units, window) else units
    }

    /** Parses `https://web.kick.com/api/v1/drops/campaigns`. */
    fun dropCampaigns(text: String): List<DropCampaign> {
        val root = JSONObject(text)
        val arr = root.optJSONArray("data") ?: root.optJSONArray("campaigns") ?: JSONArray()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { parseDropCampaign(it) }
        }
    }

    private fun parseDropCampaign(o: JSONObject): DropCampaign? {
        val id = o.optStringOrNull("id") ?: return null
        val cat = o.optJSONObject("category")
        val org = o.optJSONObject("organization")
        val startsAt = o.optStringOrNull("starts_at")
        val endsAt = o.optStringOrNull("ends_at")
        val channelsArr = o.optJSONArray("channels")
        val slugs = mutableListOf<String>()
        if (channelsArr != null) {
            for (j in 0 until channelsArr.length()) {
                val ch = channelsArr.optJSONObject(j) ?: continue
                val slug = ch.optStringOrNull("slug") ?: ch.optJSONObject("user")?.optStringOrNull("username")
                if (!slug.isNullOrBlank()) slugs += slug.lowercase()
            }
        }
        val rewardsArr = o.optJSONArray("rewards") ?: JSONArray()
        val rewards = (0 until rewardsArr.length()).mapNotNull { j ->
            val r = rewardsArr.optJSONObject(j) ?: return@mapNotNull null
            val rid = r.optStringOrNull("id") ?: return@mapNotNull null
            val reqRaw = r.optInt("required_units", r.optInt("required_minutes", 0))
            val req = cappedMinutes(reqRaw, startsAt, endsAt)
            val claimed = r.optBoolean("claimed") || r.optBoolean("is_claimed")
            val frac = r.optDouble("progress", if (claimed) 1.0 else 0.0).takeIf { it.isFinite() } ?: 0.0
            DropReward(
                id = rid,
                name = r.optStringOrNull("name")?.trim().orEmpty(),
                imageUrl = dropImageUrl(r.optStringOrNull("image_url")),
                requiredMinutes = req,
                watchedMinutes = if (claimed) req else kotlin.math.round(frac.coerceIn(0.0, 1.0) * req).toInt(),
                progress = if (claimed) 1.0 else frac.coerceIn(0.0, 1.0),
                claimed = claimed,
                inAppType = r.optStringOrNull("in_app_reward_type")?.takeIf { it != "none" },
            )
        }.sortedBy { it.requiredMinutes }
        return DropCampaign(
            id = id,
            name = o.optStringOrNull("name")?.trim() ?: "Kick Drops",
            status = o.optString("status", "active"),
            categoryId = cat?.optInt("id") ?: o.optInt("category_id"),
            categoryName = cat?.optStringOrNull("name") ?: "Kick",
            categorySlug = cat?.optStringOrNull("slug"),
            categoryImage = dropImageUrl(cat?.optStringOrNull("banner_image_url") ?: cat?.optStringOrNull("image_url")),
            organization = org?.optStringOrNull("name"),
            organizationLogo = dropImageUrl(org?.optStringOrNull("logo_url")),
            startsAt = startsAt,
            endsAt = endsAt,
            connectUrl = o.optStringOrNull("connect_url"),
            url = o.optStringOrNull("url"),
            channelSlugs = slugs.distinct(),
            rewards = rewards,
            progressMinutes = o.optDouble("progress_units", 0.0).takeIf { it.isFinite() }?.toInt()?.coerceAtLeast(0) ?: 0,
            accountConnected = if (o.has("user_app_connected") && !o.isNull("user_app_connected")) o.optBoolean("user_app_connected") else null,
        )
    }

    /**
     * Merges the authenticated `https://web.kick.com/api/v1/drops/progress` payload onto [campaigns].
     * Kick reports a cumulative watch-minute counter (`progress_units`) per campaign plus per-reward
     * `progress` (0..1) and `claimed`. Any in-progress/claimed campaign not in [campaigns] is also kept.
     */
    fun mergeDropProgress(campaigns: List<DropCampaign>, progressJson: String): List<DropCampaign> {
        val root = runCatching { JSONObject(progressJson) }.getOrNull() ?: return campaigns
        val arr = root.optJSONArray("data") ?: root.optJSONArray("progress") ?: return campaigns
        val byCampaign = LinkedHashMap<String, JSONObject>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val cid = o.optStringOrNull("id") ?: o.optStringOrNull("campaign_id") ?: continue
            byCampaign[cid] = o
        }
        if (byCampaign.isEmpty()) return campaigns

        val seen = HashSet<String>()
        val merged = campaigns.map { c ->
            seen += c.id
            val p = byCampaign[c.id] ?: return@map c
            applyProgress(c, p)
        }.toMutableList()

        // Include campaigns present only in /drops/progress (e.g. recently ended with unclaimed rewards).
        for ((cid, p) in byCampaign) {
            if (cid in seen) continue
            parseDropCampaign(p)?.let { parsed -> merged += applyProgress(parsed, p) }
        }
        return merged
    }

    private fun applyProgress(c: DropCampaign, p: JSONObject): DropCampaign {
        val hasUnits = p.has("progress_units") && !p.isNull("progress_units")
        val campaignMins = if (hasUnits) {
            p.optDouble("progress_units", 0.0).takeIf { it.isFinite() }?.toInt()?.coerceAtLeast(0) ?: 0
        } else null
        val pRewards = HashMap<String, JSONObject>()
        p.optJSONArray("rewards")?.let { rArr ->
            for (i in 0 until rArr.length()) {
                val r = rArr.optJSONObject(i) ?: continue
                val rid = r.optStringOrNull("id") ?: r.optStringOrNull("reward_id") ?: continue
                pRewards[rid] = r
            }
        }
        val updatedRewards = c.rewards.map { r ->
            val pr = pRewards[r.id]
            val claimed = r.claimed || (pr != null && (pr.optBoolean("claimed") || pr.optBoolean("is_claimed") ||
                pr.optString("status").equals("claimed", true)))
            val rawFrac = pr?.optDouble("progress", Double.NaN)?.takeIf { it.isFinite() }
            val frac = when {
                claimed -> 1.0
                rawFrac != null -> (if (rawFrac > 1.0 && rawFrac <= 100.0) rawFrac / 100.0 else rawFrac).coerceIn(0.0, 1.0)
                campaignMins != null && r.requiredMinutes > 0 -> (campaignMins.toDouble() / r.requiredMinutes).coerceIn(0.0, 1.0)
                else -> r.progress
            }
            val watched = when {
                claimed -> r.requiredMinutes
                campaignMins != null && r.requiredMinutes > 0 -> minOf(campaignMins, r.requiredMinutes)
                pr != null && pr.has("progress_units") && !pr.isNull("progress_units") ->
                    pr.optDouble("progress_units", 0.0).toInt().coerceIn(0, r.requiredMinutes.coerceAtLeast(0))
                r.requiredMinutes > 0 -> kotlin.math.round(frac * r.requiredMinutes).toInt().coerceIn(0, r.requiredMinutes)
                else -> r.watchedMinutes
            }
            r.copy(watchedMinutes = watched, progress = frac, claimed = claimed)
        }
        val derivedMins = campaignMins ?: updatedRewards.maxOfOrNull { it.watchedMinutes } ?: c.progressMinutes
        val connected = if (p.has("user_app_connected") && !p.isNull("user_app_connected")) {
            p.optBoolean("user_app_connected")
        } else c.accountConnected
        val status = p.optStringOrNull("status")?.takeIf { it.equals("claimed", true) || c.status.isBlank() } ?: c.status
        return c.copy(
            status = status,
            rewards = updatedRewards,
            progressMinutes = derivedMins,
            accountConnected = connected,
            connectUrl = c.connectUrl ?: p.optStringOrNull("connect_url"),
        )
    }

    /** Parses `https://web.kick.com/api/v1/drops/campaigns/<id>/livestreams`. */
    fun dropLivestreams(text: String): List<LiveStream> {
        val arr = JSONObject(text).optJSONArray("data") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val ch = o.optJSONObject("channel") ?: return@mapNotNull null
            val slug = ch.optStringOrNull("slug") ?: return@mapNotNull null
            LiveStream(
                slug = slug,
                username = ch.optStringOrNull("username") ?: slug,
                title = o.optString("title"),
                viewers = o.optInt("viewer_count"),
                thumbnail = o.optJSONObject("thumbnail")?.optStringOrNull("src"),
                avatar = ch.optStringOrNull("profile_pic"),
                category = o.optJSONObject("category")?.optStringOrNull("name"),
                language = o.optStringOrNull("language"),
                startTime = o.optStringOrNull("start_time"),
            )
        }
    }

    /** Parses Kick's watch-event cadence from `/api/internal/settings/global` (default 120s, clamped 30..300s). */
    fun watchEventIntervalMs(text: String): Long {
        val sec = runCatching {
            JSONObject(text).optJSONObject("events")
                ?.optJSONObject("tracking.user.watch.livestream")
                ?.optDouble("interval", Double.NaN)
        }.getOrNull()?.takeIf { it.isFinite() && it > 0.0 } ?: return 120_000L
        return kotlin.math.round(sec * 1000.0).toLong().coerceIn(30_000L, 300_000L)
    }
}
