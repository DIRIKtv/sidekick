package com.diriktv.sidekick.player

import android.view.View
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import com.diriktv.sidekick.R
import com.diriktv.sidekick.data.Prefs
import com.diriktv.sidekick.ui.LiveAlerts
import com.diriktv.sidekick.ui.Nav
import com.diriktv.sidekick.ui.OptionSheet
import com.diriktv.sidekick.ui.setVisible
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.util.Locale

/** The player's settings sheet (☰) and the track choices behind it. */
internal class PlayerMenu(private val act: PlayerActivity) {
    private val player get() = act.player
    private val prefs = act.prefs
    private val sheet by lazy { OptionSheet(act).apply { onDismiss = { if (act.controls.up) act.controls.scheduleHide() } } }

    val isShowing get() = sheet.isShowing

    fun show(start: OptionSheet.Page? = null) {
        act.controls.cancelHide()
        sheet.show(settingsPage())
        if (start != null) sheet.push(start)
    }

    fun dismiss() = sheet.dismiss()

    // region tracks

    data class TrackChoice(val group: Tracks.Group, val index: Int, val format: Format)

    fun videoTracks(): List<TrackChoice> = player.currentTracks.groups
        .filter { it.type == C.TRACK_TYPE_VIDEO }
        .flatMap { g -> (0 until g.length).filter { g.isTrackSupported(it) }.map { TrackChoice(g, it, g.getTrackFormat(it)) } }

    fun textTracks(): List<TrackChoice> = player.currentTracks.groups
        .filter { it.type == C.TRACK_TYPE_TEXT }
        .flatMap { g -> (0 until g.length).map { TrackChoice(g, it, g.getTrackFormat(it)) } }

    private fun qualityLabel(f: Format?): String {
        if (f == null || f.height <= 0) return "—"
        val fps = if (f.frameRate >= 49f) "60" else ""
        return "${f.height}p$fps"
    }

    private fun isQualityOverridden(): Boolean {
        val overrides = player.trackSelectionParameters.overrides
        return videoTracks().any { overrides.containsKey(it.group.mediaTrackGroup) }
    }

    internal fun currentQualityLabel(): String {
        val playing = qualityLabel(player.videoFormat)
        return if (isQualityOverridden()) playing else "Auto • $playing"
    }

    /** Lock to the preferred height whenever a new set of tracks shows up (new stream, live ↔ DVR). */
    fun applyQualityPreference() {
        if (act.qualityHeight <= 0) return
        val tracks = videoTracks()
        if (tracks.isEmpty() || isQualityOverridden()) return
        val pick = tracks.filter { it.format.height <= act.qualityHeight }
            .maxWithOrNull(compareBy<TrackChoice>({ it.format.height }, { it.format.frameRate }, { it.format.bitrate }))
            ?: tracks.minByOrNull { it.format.height }
            ?: return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(pick.group.mediaTrackGroup, pick.index))
            .build()
    }

    fun currentCaptionLabel(): String {
        if (player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) return "Off"
        val f = textTracks().firstOrNull { it.group.isTrackSelected(it.index) }?.format
        return f?.label ?: f?.language ?: "On"
    }

    // endregion

    // region pages

    private val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
    private fun speedLabel(s: Float) = if (s == 1f) "Normal" else "${s}x".replace(".0x", "x")

    private fun settingsPage() = OptionSheet.Page("Settings", eyebrow = act.channel?.username ?: "Player") {
        buildList {
            LiveAlerts.recent(exclude = act.slug)?.let { s ->
                add(OptionSheet.Item("Watch ${s.username}", sub = "Just went live • ${s.title}".take(70), icon = R.drawable.ic_skip_live) {
                    it.dismiss()
                    Nav.watchLive(act, s.slug)
                })
            }
            act.chat.votable?.let { p ->
                val prediction = p.kind == com.diriktv.sidekick.data.ChatPoll.PREDICTION
                add(OptionSheet.Item(if (prediction) "Predict" else "Vote", sub = p.title.take(70), icon = R.drawable.ic_poll, submenu = true) {
                    it.push(votePage(p))
                })
            }
            add(OptionSheet.Item("Quality", value = currentQualityLabel(), icon = R.drawable.ic_hd, submenu = true) { it.push(qualityPage()) })
            if (act.mode == PlayerActivity.Mode.LIVE) {
                add(OptionSheet.Item("Low latency", sub = "Closer to live; snaps back if the stream falls behind",
                    value = if (prefs.lowLatency) "On" else "Off", icon = R.drawable.ic_bolt) {
                    act.toggleLowLatency()
                    it.refresh()
                })
            }
            if (act.mode != PlayerActivity.Mode.LIVE) {
                add(OptionSheet.Item("Playback speed", value = speedLabel(act.speed), icon = R.drawable.ic_speed, submenu = true) { it.push(speedPage()) })
            }
            if (textTracks().isNotEmpty()) {
                add(OptionSheet.Item("Captions", value = currentCaptionLabel(), icon = R.drawable.ic_cc, submenu = true) { it.push(captionsPage()) })
            }
            if (act.mode != PlayerActivity.Mode.VOD || act.chat.canReplay) {
                add(OptionSheet.Item("Chat", value = if (!act.chat.wanted) "Hidden" else layoutLabel(),
                    icon = R.drawable.ic_chat, submenu = true) { it.push(chatPage()) })
            }
            add(OptionSheet.Item("Loudness equalization", sub = "Turns quiet talking up, loud moments down",
                value = if (act.leveler.enabled) "On" else "Off", icon = R.drawable.ic_volume) {
                prefs.loudnessEq = !prefs.loudnessEq
                act.leveler.enabled = prefs.loudnessEq
                act.controls.flashOsd(if (prefs.loudnessEq) "Loudness equalization on" else "Loudness equalization off", R.drawable.ic_volume)
                it.refresh()
            })
            add(OptionSheet.Item("Sleep timer", value = act.sleepTimer.label(), icon = R.drawable.ic_timer, submenu = true) { it.push(sleepPage()) })
            add(OptionSheet.Item("Picture size", sub = "For 4:3 and ultrawide streams", value = act.pictureSizeLabel(),
                icon = R.drawable.ic_tv, submenu = true) { it.push(pictureSizePage()) })
            if (act.mode != PlayerActivity.Mode.VOD) {
                add(OptionSheet.Item("Drops & rewards", value = dropsSummary(), icon = R.drawable.ic_gift, submenu = true) {
                    it.push(dropsPage(it))
                })
                add(OptionSheet.Item("Multi-view", sub = "Watch another live channel alongside", icon = R.drawable.ic_multiview, submenu = true) {
                    it.push(multiViewPage(it))
                })
            }
            if (act.canPip) {
                add(OptionSheet.Item("Picture-in-picture", sub = "Keep watching in a corner while you browse", icon = R.drawable.ic_pip) {
                    it.dismiss()
                    act.enterPip()
                })
            }
            add(OptionSheet.Item("Stats for nerds", value = if (act.stats.visibility == View.VISIBLE) "On" else "Off", icon = R.drawable.ic_info) {
                act.stats.setVisible(act.stats.visibility != View.VISIBLE)
                it.refresh()
            })
            if (prefs.liveAlerts && com.diriktv.sidekick.data.Follows.isFollowing(act, act.slug)) {
                val key = act.slug.lowercase()
                add(OptionSheet.Item("Go-live alerts", sub = "A notice when ${act.channel?.username ?: "this channel"} goes live",
                    value = if (key in prefs.mutedAlerts) "Off" else "On", icon = R.drawable.ic_broadcast) {
                    prefs.mutedAlerts = if (key in prefs.mutedAlerts) prefs.mutedAlerts - key else prefs.mutedAlerts + key
                    it.refresh()
                })
            }
            add(OptionSheet.Item("Go to channel", sub = "Past broadcasts, clips & info", icon = R.drawable.ic_person) {
                it.dismiss()
                Nav.channel(act, act.slug)
                act.finish()
            })
        }
    }

    /** The answers of the poll (or prediction) in chat; a prediction then asks how many points. */
    private fun votePage(p: com.diriktv.sidekick.data.ChatPoll): OptionSheet.Page {
        val prediction = p.kind == com.diriktv.sidekick.data.ChatPoll.PREDICTION
        return OptionSheet.Page(p.title, eyebrow = if (prediction) "Prediction" else "Poll") {
            p.options.mapIndexed { i, o ->
                OptionSheet.Item(o.label, value = if (p.total > 0) "${o.amount * 100 / p.total}%" else null) { sheet ->
                    if (prediction) sheet.push(amountPage(p, o)) else {
                        sheet.dismiss()
                        submitVote { com.diriktv.sidekick.data.KickApi.votePoll(act.slug, i) }
                    }
                }
            }
        }
    }

    private fun amountPage(p: com.diriktv.sidekick.data.ChatPoll, o: com.diriktv.sidekick.data.ChatPoll.Option) =
        OptionSheet.Page("How many points?", eyebrow = o.label) {
            listOf(100L, 500L, 1_000L, 5_000L, 10_000L).map { n ->
                OptionSheet.Item("${com.diriktv.sidekick.ui.Fmt.count(n.toInt())} points") { sheet ->
                    sheet.dismiss()
                    submitVote { com.diriktv.sidekick.data.KickApi.votePrediction(act.slug, p.id, o.id, n) }
                }
            }
        }

    private fun submitVote(send: suspend () -> String?) {
        act.lifecycleScope.launch {
            val error = send()
            if (error == null) {
                act.controls.flashOsd("Vote sent", R.drawable.ic_poll)
                act.chat.voted()
            } else {
                act.controls.flashOsd(error, R.drawable.ic_info, 4000)
            }
        }
    }

    /** Fit (the whole picture, black bars if needed), Fill (stretched to the screen) or Zoom (cropped to fill). */
    private fun pictureSizePage() = OptionSheet.Page("Picture size", subtitle = "Remembered for every stream.") {
        PlayerActivity.PICTURE_SIZES.map { (key, label, sub) ->
            OptionSheet.Item(label, sub = sub, checked = prefs.pictureSize == key) {
                act.setPictureSize(key)
                it.back()
            }
        }
    }

    /** Add a stream to watch alongside, or open the last multi-view set again. */
    private fun multiViewPage(sheet: OptionSheet): OptionSheet.Page {
        val last = prefs.lastMultiView.filterNot { it.equals(act.slug, true) }
        if (last.isEmpty()) return StreamPicker.page(act, sheet, "Add a stream", exclude = setOf(act.slug)) { picked ->
            MultiViewActivity.start(act, listOf(act.slug, picked.slug))
            act.finish()
        }
        return OptionSheet.Page("Multi-view") {
            listOf(
                OptionSheet.Item("Add a stream", sub = "Pick a live channel to watch alongside", icon = R.drawable.ic_multiview, submenu = true) {
                    it.push(StreamPicker.page(act, it, "Add a stream", exclude = setOf(act.slug)) { picked ->
                        MultiViewActivity.start(act, listOf(act.slug, picked.slug))
                        act.finish()
                    })
                },
                OptionSheet.Item("Your last multi-view", sub = (listOf(act.slug) + last).take(MultiViewActivity.MAX_STREAMS).joinToString(", "),
                    icon = R.drawable.ic_replay) {
                    it.dismiss()
                    MultiViewActivity.start(act, (listOf(act.slug) + last).take(MultiViewActivity.MAX_STREAMS))
                    act.finish()
                },
            )
        }
    }

    internal fun qualityPage(): OptionSheet.Page {
        val tracks = videoTracks()
            .groupBy { qualityLabel(it.format) }
            .map { (_, list) -> list.maxByOrNull { it.format.bitrate }!! }
            .sortedWith(compareByDescending<TrackChoice> { it.format.height }.thenByDescending { it.format.frameRate })
        return OptionSheet.Page("Quality", subtitle = "Your choice is remembered for next time.") {
            val overrides = player.trackSelectionParameters.overrides
            val selected = tracks.indexOfFirst { t -> overrides[t.group.mediaTrackGroup]?.trackIndices?.contains(t.index) == true }
            listOf(
                OptionSheet.Item("Auto", sub = "Adjusts to your connection • now ${qualityLabel(player.videoFormat)}", checked = selected < 0) {
                    setQuality(null); it.dismiss()
                }
            ) + tracks.mapIndexed { i, t ->
                val mbps = if (t.format.bitrate > 0) String.format(Locale.US, "%.1f Mbps", t.format.bitrate / 1_000_000f) else null
                OptionSheet.Item(qualityLabel(t.format), sub = if (i == 0) "Source" else null, value = mbps, checked = i == selected) {
                    setQuality(t); it.dismiss()
                }
            }
        }
    }

    private fun setQuality(t: TrackChoice?) {
        // A pick from the menu replaces any cap set after a decoding error.
        val builder = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            .setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
        act.qualityHeight = t?.format?.height ?: 0
        if (t != null) builder.setOverrideForType(TrackSelectionOverride(t.group.mediaTrackGroup, t.index))
        player.trackSelectionParameters = builder.build()
        prefs.preferredQuality = act.qualityHeight
        act.controls.flashOsd("Quality: ${t?.let { qualityLabel(it.format) } ?: "Auto"}", R.drawable.ic_hd)
    }

    private fun speedPage() = OptionSheet.Page("Playback speed") {
        speeds.map { s ->
            OptionSheet.Item(speedLabel(s), checked = s == act.speed) {
                act.setSpeed(s); it.dismiss()
                act.controls.flashOsd("Speed: ${speedLabel(s)}", R.drawable.ic_speed)
            }
        }
    }

    fun captionsPage() = OptionSheet.Page("Captions", subtitle = "Auto-generated by Kick • remembered for next time") {
        val tracks = textTracks()
        val disabled = player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        listOf(OptionSheet.Item("Off", checked = disabled) {
            // Remembered for every stream from now on.
            prefs.captionsOn = false
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            act.controls.updateCaptionButton(); it.dismiss()
        }) + tracks.map { t ->
            OptionSheet.Item(t.format.label ?: t.format.language ?: "Track ${t.index + 1}", checked = !disabled && t.group.isTrackSelected(t.index)) {
                prefs.captionsOn = true
                prefs.captionLanguage = t.format.language ?: t.format.label
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setOverrideForType(TrackSelectionOverride(t.group.mediaTrackGroup, t.index))
                    .build()
                act.controls.updateCaptionButton()
                it.dismiss()
            }
        }
    }

    private fun layoutLabel(): String {
        val l = act.chat.layout
        return if (l.beside) "Beside video" + if (l.left) ", left" else "" else "Over video"
    }

    private fun chatPage() = OptionSheet.Page("Chat") {
        fun onOff(b: Boolean) = if (b) "On" else "Off"
        listOf(
            OptionSheet.Item("Show chat", value = onOff(act.chat.wanted)) {
                act.chat.wanted = !act.chat.wanted; prefs.chatEnabled = act.chat.wanted; act.chat.applyLayout(animate = true); it.refresh()
            },
            OptionSheet.Item("Customize layout", sub = "Put chat anywhere, at any size, remembered for ${act.channel?.username ?: "this channel"}",
                value = layoutLabel(), icon = R.drawable.ic_layout) {
                it.dismiss()
                act.layoutEditor.show()
            },
            OptionSheet.Item("Scroll back", sub = "Pause chat to read earlier messages (▲▼, OK to return)", icon = R.drawable.ic_history) {
                it.dismiss()
                if (!act.chat.startScrollBack()) act.controls.flashOsd("Show chat first", R.drawable.ic_chat)
            },
            OptionSheet.Item("Filters", value = filterSummary(), submenu = true) { it.push(filtersPage()) },
            OptionSheet.Item("Text size", value = "${act.chat.layout.textSize.takeIf { it > 0 } ?: prefs.chatTextSize}sp", submenu = true) { sheet ->
                sheet.push(OptionSheet.Page("Chat text size") {
                    Prefs.CHAT_TEXT_SIZES.map { (size, label) ->
                        OptionSheet.Item(label, sub = "viewer: hi chat!", subSizeSp = size.toFloat(),
                            value = "${size}sp", checked = (act.chat.layout.textSize.takeIf { it > 0 } ?: prefs.chatTextSize) == size) { s ->
                            prefs.chatTextSize = size
                            // A layout with its own size takes the new one too, so the pick shows.
                            val l = act.chat.layout
                            if (l.textSize > 0) {
                                act.chat.layout = l.copy(textSize = size)
                                if (prefs.hasChatLayout(act.slug)) prefs.saveChatLayout(act.slug, act.chat.layout)
                                else prefs.saveDefaultChatLayout(act.chat.layout)
                            }
                            act.chat.setTextSize(size)
                            s.back()
                        }
                    }
                })
            },
            OptionSheet.Item("Message spacing", value = Prefs.CHAT_SPACINGS[prefs.chatSpacing].second, submenu = true) { sheet ->
                sheet.push(OptionSheet.Page("Message spacing") {
                    Prefs.CHAT_SPACINGS.mapIndexed { i, (_, label) ->
                        OptionSheet.Item(label, checked = prefs.chatSpacing == i) { s ->
                            prefs.chatSpacing = i
                            act.chat.refreshStyle()
                            s.back()
                        }
                    }
                })
            },
            OptionSheet.Item("Emote size", value = Prefs.emoteSizeLabel(prefs.chatEmoteScale), submenu = true) { sheet ->
                sheet.push(OptionSheet.Page("Emote size") {
                    Prefs.EMOTE_SIZES.map { (scale, label) ->
                        OptionSheet.Item(label, checked = prefs.chatEmoteScale == scale) { s ->
                            prefs.chatEmoteScale = scale
                            act.chat.refreshStyle()
                            s.back()
                        }
                    }
                })
            },
            OptionSheet.Item("Timestamps", sub = "Show when each message arrived", value = onOff(prefs.chatTimestamps)) {
                prefs.chatTimestamps = !prefs.chatTimestamps
                act.chat.setTimestamps(prefs.chatTimestamps)
                it.refresh()
            },
            OptionSheet.Item("Pinned message", sub = "Show the channel's pinned message above chat", value = onOff(prefs.chatPinned)) {
                prefs.chatPinned = !prefs.chatPinned
                act.chat.refreshExtras()
                it.refresh()
            },
            OptionSheet.Item("Polls & predictions", sub = "Live results above chat", value = onOff(prefs.chatPolls)) {
                prefs.chatPolls = !prefs.chatPolls
                act.chat.refreshExtras()
                it.refresh()
            },
        )
    }

    private fun filterSummary(): String {
        val on = listOf(prefs.chatHideBots, prefs.chatHideCommands, prefs.chatCalm,
            prefs.chatMutedWords.isNotEmpty(), prefs.chatBlockedUsers.isNotEmpty()).count { it }
        return if (on == 0) "Off" else "$on on"
    }

    private fun filtersPage() = OptionSheet.Page("Chat filters", subtitle = "Applies to new messages.") {
        fun onOff(b: Boolean) = if (b) "On" else "Off"
        listOf(
            OptionSheet.Item("Hide bot messages", sub = "Botrix, Kickbot and anyone with a bot badge", value = onOff(prefs.chatHideBots)) {
                prefs.chatHideBots = !prefs.chatHideBots; it.refresh()
            },
            OptionSheet.Item("Muted words", sub = "Hide messages with these words or phrases",
                value = prefs.chatMutedWords.size.takeIf { it > 0 }?.toString() ?: "None") {
                com.diriktv.sidekick.ui.ChatFilterLists.mutedWords(act) { it.refresh() }
            },
            OptionSheet.Item("Blocked users", sub = "Never show these people's messages",
                value = prefs.chatBlockedUsers.size.takeIf { it > 0 }?.toString() ?: "None") {
                com.diriktv.sidekick.ui.ChatFilterLists.blockedUsers(act) { it.refresh() }
            },
            OptionSheet.Item("Hide !commands", sub = "Messages that start with !", value = onOff(prefs.chatHideCommands)) {
                prefs.chatHideCommands = !prefs.chatHideCommands; it.refresh()
            },
            OptionSheet.Item("Calm busy chats", sub = "Steady pace; skips some messages when chat floods", value = onOff(prefs.chatCalm)) {
                prefs.chatCalm = !prefs.chatCalm; it.refresh()
            },
            OptionSheet.Item("Animated emotes", sub = "Play moving emotes (uses more memory)", value = onOff(prefs.chatAnimatedEmotes)) {
                prefs.chatAnimatedEmotes = !prefs.chatAnimatedEmotes
                act.chat.adapter.animatedEmotes = prefs.chatAnimatedEmotes
                it.refresh()
            },
            OptionSheet.Item("7TV emotes", sub = "Show the channel's 7TV emotes as images", value = onOff(prefs.sevenTvEmotes)) {
                prefs.sevenTvEmotes = !prefs.sevenTvEmotes
                act.channel?.let { c -> act.chat.loadEmotes(c, force = true) }
                it.refresh()
            },
        )
    }

    private fun sleepPage() = OptionSheet.Page("Sleep timer", subtitle = "Playback stops and the TV can go to sleep.") {
        val timer = act.sleepTimer
        buildList {
            add(OptionSheet.Item("Off", checked = !timer.active) { timer.cancel(); act.controls.updateMeta(); it.back() })
            for (m in listOf(15, 30, 45, 60, 90, 120)) {
                val label = if (m < 60) "$m minutes" else if (m == 60) "1 hour" else "${m / 60.0} hours".replace(".0 ", " ")
                add(OptionSheet.Item(label) {
                    timer.start(m)
                    act.controls.updateMeta()
                    act.controls.flashOsd("Sleep timer: $label", R.drawable.ic_timer)
                    it.dismiss()
                })
            }
            if (act.mode != PlayerActivity.Mode.VOD) {
                add(OptionSheet.Item("When this stream ends", sub = "Instead of moving on to what's next", checked = timer.endOfStream) {
                    timer.startEndOfStream()
                    act.controls.updateMeta()
                    act.controls.flashOsd("Stopping when ${act.channel?.username ?: "this stream"} ends", R.drawable.ic_timer)
                    it.dismiss()
                })
            }
            if (act.mode == PlayerActivity.Mode.VOD) {
                add(OptionSheet.Item("End of this video", checked = timer.endOfVideo) {
                    timer.startEndOfVideo()
                    act.controls.updateMeta()
                    act.controls.flashOsd("Stopping at the end of this video", R.drawable.ic_timer)
                    it.dismiss()
                })
            }
        }
    }

    private fun dropsSummary(): String? {
        val ready = com.diriktv.sidekick.data.Drops.readyCount
        if (ready > 0) return if (ready == 1) "1 ready" else "$ready ready"
        val c = act.channel
        val matching = if (c != null) com.diriktv.sidekick.data.Drops.forChannel(c.slug, c.liveCategoryId) else emptyList()
        val first = matching.firstOrNull()
        if (first != null && first.maxRequiredMinutes > 0) {
            return if (first.progressMinutes > 0) {
                "${com.diriktv.sidekick.data.DropCampaign.formatMinutes(first.progressMinutes)} / ${com.diriktv.sidekick.data.DropCampaign.formatMinutes(first.maxRequiredMinutes)}"
            } else {
                "Active"
            }
        }
        return if (act.watchTracker.active) "Tracking" else null
    }

    private fun dropsPage(host: OptionSheet): OptionSheet.Page {
        act.lifecycleScope.launch {
            runCatching { com.diriktv.sidekick.data.Drops.load(maxAgeMs = 15_000L) }
            if (host.isShowing) host.refresh()
        }
        return OptionSheet.Page("Drops & rewards", eyebrow = act.channel?.username ?: "Kick Drops") {
            val signedIn = com.diriktv.sidekick.data.Follows.signedIn && !com.diriktv.sidekick.data.Follows.sessionExpired
            val c = act.channel
            val matching = if (c != null) com.diriktv.sidekick.data.Drops.forChannel(c.slug, c.liveCategoryId) else emptyList()
            val otherReady = com.diriktv.sidekick.data.Drops.readyRewards().filter { (camp, _) -> matching.none { it.id == camp.id } }
            buildList {
                if (!signedIn) {
                    add(OptionSheet.Item("Sign in to earn drops", sub = "Watch time only counts when signed in to your Kick account",
                        icon = R.drawable.ic_account) { s ->
                        s.dismiss()
                        act.startActivity(android.content.Intent(act, com.diriktv.sidekick.ui.LoginActivity::class.java))
                    })
                } else {
                    val trackingLabel = when {
                        !prefs.dropsAutoTrack -> "Off"
                        act.watchTracker.active -> "Active"
                        else -> "On"
                    }
                    add(OptionSheet.Item(
                        "Track watch time",
                        sub = if (matching.isNotEmpty()) "Counting minutes toward ${matching.first().name}"
                        else "Reports live watch time to Kick automatically",
                        value = trackingLabel,
                        icon = R.drawable.ic_gift,
                    ) { s ->
                        prefs.dropsAutoTrack = !prefs.dropsAutoTrack
                        act.syncWatchTracker()
                        s.refresh()
                    })
                    add(OptionSheet.Item(
                        "Auto-claim drops",
                        sub = "Claim rewards automatically when watch time reaches 100%",
                        value = if (prefs.dropsAutoClaim) "On" else "Off",
                        icon = R.drawable.ic_check,
                    ) { s ->
                        prefs.dropsAutoClaim = !prefs.dropsAutoClaim
                        s.refresh()
                    })
                }
                for (camp in matching) {
                    for (r in camp.rewards) {
                        val req = com.diriktv.sidekick.data.DropCampaign.formatMinutes(r.requiredMinutes)
                        val watched = com.diriktv.sidekick.data.DropCampaign.formatMinutes(r.watchedMinutes)
                        val sub = when {
                            r.claimed -> "${camp.name} • Claimed"
                            r.readyToClaim -> "${camp.name} • Ready — select to claim"
                            signedIn && r.watchedMinutes > 0 -> "${camp.name} • $watched / $req"
                            else -> "${camp.name} • Watch $req"
                        }
                        val value = when {
                            r.claimed -> "Claimed"
                            r.readyToClaim -> "Claim"
                            signedIn && r.requiredMinutes > 0 -> "${r.percent}%"
                            else -> req
                        }
                        add(OptionSheet.Item(r.name, sub = sub, value = value, icon = R.drawable.ic_gift, checked = r.claimed) { s ->
                            if (r.readyToClaim && signedIn) {
                                act.lifecycleScope.launch {
                                    val err = com.diriktv.sidekick.data.Drops.claim(camp.id, r.id)
                                    act.controls.flashOsd(err ?: "Drop claimed: ${r.name}", R.drawable.ic_gift, 3500)
                                    if (s.isShowing) s.refresh()
                                }
                            }
                        })
                    }
                }
                for ((camp, r) in otherReady) {
                    add(OptionSheet.Item(r.name, sub = "${camp.name} • Ready — select to claim", value = "Claim", icon = R.drawable.ic_gift) { s ->
                        act.lifecycleScope.launch {
                            val err = com.diriktv.sidekick.data.Drops.claim(camp.id, r.id)
                            act.controls.flashOsd(err ?: "Drop claimed: ${r.name}", R.drawable.ic_gift, 3500)
                            if (s.isShowing) s.refresh()
                        }
                    })
                }
                if (matching.isEmpty() && otherReady.isEmpty()) {
                    add(OptionSheet.Item("No active drop for this channel",
                        sub = "Open Drops in the main menu to browse all active campaigns",
                        icon = R.drawable.ic_info) {})
                }
                add(OptionSheet.Item("Refresh progress", icon = R.drawable.ic_refresh) { s ->
                    act.lifecycleScope.launch {
                        runCatching { com.diriktv.sidekick.data.Drops.load(maxAgeMs = 0L) }
                        if (s.isShowing) s.refresh()
                    }
                })
            }
        }
    }

    // endregion
}
