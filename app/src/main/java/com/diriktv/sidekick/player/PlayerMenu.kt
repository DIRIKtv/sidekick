package com.diriktv.sidekick.player

import android.view.View
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import com.diriktv.sidekick.R
import com.diriktv.sidekick.data.Prefs
import com.diriktv.sidekick.data.UiText
import com.diriktv.sidekick.ui.LiveAlerts
import com.diriktv.sidekick.ui.Nav
import com.diriktv.sidekick.ui.OptionSheet
import com.diriktv.sidekick.ui.setVisible
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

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

    /** Drops & rewards, where a finished one can be claimed. */
    fun showDrops() = show(dropsPage(sheet))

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

    /** What's playing, "720p" or "1080p60". */
    internal fun playingQuality() = qualityLabel(player.videoFormat)

    internal fun currentQualityLabel(): String {
        val playing = playingQuality()
        if (act.audioOnly) return act.getString(R.string.audio_only)
        return if (isQualityOverridden()) playing else "${act.getString(R.string.quality_auto)} • $playing"
    }

    private fun onOff(b: Boolean) = act.getString(if (b) R.string.on else R.string.off)

    /** Lock to the preferred height whenever a new set of tracks shows up (new stream, live ↔ DVR). */
    fun applyQualityPreference() {
        if (act.qualityHeight <= 0 || act.audioOnly) return
        val tracks = videoTracks()
        if (tracks.isEmpty() || isQualityOverridden()) return
        val pick = tracks.filter { it.format.height <= act.qualityHeight }
            .maxWithOrNull(compareBy<TrackChoice>({ it.format.height }, { it.format.frameRate }, { it.format.bitrate }))
            ?: tracks.minByOrNull { it.format.height }
            ?: return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setOverrideForType(lockTo(pick))
            .build()
    }

    /**
     * Locks the quality to [pick], with the lower ones along for [SteadyQuality] to fall back on:
     * [QualitySteer] keeps to the pick until then.
     */
    private fun lockTo(pick: TrackChoice): TrackSelectionOverride {
        val lower = videoTracks().filter {
            it.group.mediaTrackGroup == pick.group.mediaTrackGroup && it.format.height in 1 until pick.format.height && it.format.sampleMimeType == pick.format.sampleMimeType
        }
        return TrackSelectionOverride(pick.group.mediaTrackGroup, (listOf(pick) + lower).map { it.index })
    }

    fun currentCaptionLabel(): String {
        if (player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) return act.getString(R.string.off)
        val f = textTracks().firstOrNull { it.group.isTrackSelected(it.index) }?.format
        return f?.label ?: f?.language ?: act.getString(R.string.on)
    }

    // endregion

    // region pages

    private val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
    private fun speedLabel(s: Float) = if (s == 1f) act.getString(R.string.speed_normal)
        else act.getString(R.string.speed_times, java.text.NumberFormat.getInstance().format(s.toDouble()))

    private fun settingsPage() = OptionSheet.Page(act.getString(R.string.nav_settings), eyebrow = act.channel?.username ?: act.getString(R.string.menu_player)) {
        buildList {
            LiveAlerts.recent(exclude = act.slug)?.let { s ->
                add(OptionSheet.Item(act.getString(R.string.watch_channel, s.username), sub = "${act.getString(R.string.menu_went_live)} • ${s.title}".take(70), icon = R.drawable.ic_skip_live) {
                    it.dismiss()
                    Nav.watchLive(act, s.slug)
                })
            }
            act.chat.votable?.let { p ->
                val prediction = p.kind == com.diriktv.sidekick.data.ChatPoll.PREDICTION
                add(OptionSheet.Item(act.getString(if (prediction) R.string.menu_predict else R.string.menu_vote), sub = p.title.take(70), icon = R.drawable.ic_poll, submenu = true) {
                    it.push(votePage(p))
                })
            }
            if (!act.audioOnly) {
                add(OptionSheet.Item(act.getString(R.string.quality), value = currentQualityLabel(), icon = R.drawable.ic_hd, submenu = true) { it.push(qualityPage()) })
            }
            // Clips are over in a moment, and come in one quality.
            if (!act.isClip) {
                add(OptionSheet.Item(act.getString(R.string.audio_only), sub = act.getString(R.string.menu_audio_only_about), value = onOff(act.audioOnly), icon = R.drawable.ic_headphones) {
                    it.dismiss()
                    act.toggleAudioOnly()
                })
            }
            if (act.mode == PlayerActivity.Mode.LIVE) {
                val paused = prefs.lowLatency && !act.lowLatencyNow
                add(OptionSheet.Item(act.getString(R.string.settings_low_latency),
                    sub = act.getString(if (paused) R.string.menu_low_latency_paused_about else R.string.menu_low_latency_about),
                    value = if (paused) act.getString(R.string.paused) else onOff(prefs.lowLatency), icon = R.drawable.ic_bolt) {
                    act.toggleLowLatency()
                    it.refresh()
                })
            }
            if (act.mode != PlayerActivity.Mode.LIVE) {
                add(OptionSheet.Item(act.getString(R.string.menu_speed), value = speedLabel(act.speed), icon = R.drawable.ic_speed, submenu = true) { it.push(speedPage()) })
            }
            if (textTracks().isNotEmpty() && !act.audioOnly) {
                add(OptionSheet.Item(act.getString(R.string.captions), value = currentCaptionLabel(), icon = R.drawable.ic_cc, submenu = true) { it.push(captionsPage()) })
            }
            if (act.mode != PlayerActivity.Mode.VOD || act.chat.canReplay) {
                add(OptionSheet.Item(act.getString(R.string.chat), value = if (!act.chat.wanted) act.getString(R.string.menu_chat_hidden) else layoutLabel(),
                    icon = R.drawable.ic_chat, submenu = true) { it.push(chatPage()) })
            }
            add(OptionSheet.Item(act.getString(R.string.settings_loudness), sub = act.getString(R.string.menu_loudness_about),
                value = onOff(act.leveler.enabled), icon = R.drawable.ic_volume) {
                prefs.loudnessEq = !prefs.loudnessEq
                act.leveler.enabled = prefs.loudnessEq
                act.controls.flashOsd(act.getString(if (prefs.loudnessEq) R.string.loudness_turned_on else R.string.loudness_turned_off), R.drawable.ic_volume)
                it.refresh()
            })
            add(OptionSheet.Item(act.getString(R.string.sleep_timer), value = act.sleepTimer.label().resolve(act), icon = R.drawable.ic_timer, submenu = true) { it.push(sleepPage()) })
            if (!act.audioOnly) add(OptionSheet.Item(act.getString(R.string.picture_size), sub = act.getString(R.string.picture_size_about), value = act.pictureSizeLabel(),
                icon = R.drawable.ic_tv, submenu = true) { it.push(pictureSizePage()) })
            if (!act.audioOnly) add(OptionSheet.Item(act.getString(R.string.image_enhancement), value = act.getString(act.imageMode.label),
                icon = R.drawable.ic_appearance, submenu = true) { it.push(imagePage()) })
            add(OptionSheet.Item(act.getString(R.string.settings_clock), sub = act.getString(R.string.settings_clock_about), value = onOff(prefs.playerClock), icon = R.drawable.ic_clock) {
                prefs.playerClock = !prefs.playerClock
                act.controls.updateIdleClock()
                it.refresh()
            })
            if (act.mode != PlayerActivity.Mode.VOD) {
                add(OptionSheet.Item(act.getString(R.string.menu_drops), value = dropsSummary(), icon = R.drawable.ic_gift, submenu = true) {
                    it.push(dropsPage(it))
                })
                add(OptionSheet.Item(act.getString(R.string.multiview), sub = act.getString(R.string.menu_multiview_about), icon = R.drawable.ic_multiview, submenu = true) {
                    it.push(multiViewPage(it))
                })
            }
            if (act.canPip) {
                add(OptionSheet.Item(act.getString(R.string.settings_pip), sub = act.getString(R.string.menu_pip_about), icon = R.drawable.ic_pip) {
                    it.dismiss()
                    act.enterPip()
                })
            }
            add(OptionSheet.Item(act.getString(R.string.menu_stats), value = onOff(act.stats.visibility == View.VISIBLE), icon = R.drawable.ic_info) {
                act.stats.setVisible(act.stats.visibility != View.VISIBLE)
                it.refresh()
            })
            add(OptionSheet.Item(act.getString(R.string.settings_test_connection), sub = act.getString(R.string.menu_test_connection_about), icon = R.drawable.ic_speed) {
                it.dismiss()
                act.testConnection()
            })
            if (prefs.liveAlerts && com.diriktv.sidekick.data.Follows.isFollowing(act, act.slug)) {
                val key = act.slug.lowercase()
                add(OptionSheet.Item(act.getString(R.string.settings_live_alerts), sub = act.channel?.let { c -> act.getString(R.string.menu_alerts_about, c.username) } ?: act.getString(R.string.menu_alerts_about_channel),
                    value = onOff(key !in prefs.mutedAlerts), icon = R.drawable.ic_broadcast) {
                    prefs.mutedAlerts = if (key in prefs.mutedAlerts) prefs.mutedAlerts - key else prefs.mutedAlerts + key
                    it.refresh()
                })
            }
            add(OptionSheet.Item(act.getString(R.string.go_to_channel), sub = act.getString(R.string.menu_channel_about), icon = R.drawable.ic_person) {
                it.dismiss()
                Nav.channel(act, act.slug)
                act.finish()
            })
        }
    }

    /** The answers of the poll (or prediction) in chat; a prediction then asks how many points. */
    private fun votePage(p: com.diriktv.sidekick.data.ChatPoll): OptionSheet.Page {
        val prediction = p.kind == com.diriktv.sidekick.data.ChatPoll.PREDICTION
        return OptionSheet.Page(p.title, eyebrow = act.getString(if (prediction) R.string.menu_prediction else R.string.menu_poll)) {
            p.options.mapIndexed { i, o ->
                OptionSheet.Item(o.label, value = if (p.total > 0) com.diriktv.sidekick.ui.Fmt.percent((o.amount * 100 / p.total).toInt()) else null) { sheet ->
                    if (prediction) sheet.push(amountPage(p, o)) else {
                        sheet.dismiss()
                        submitVote { com.diriktv.sidekick.data.KickApi.votePoll(act.slug, i) }
                    }
                }
            }
        }
    }

    private fun amountPage(p: com.diriktv.sidekick.data.ChatPoll, o: com.diriktv.sidekick.data.ChatPoll.Option) =
        OptionSheet.Page(act.getString(R.string.predict_points_title), eyebrow = o.label) {
            listOf(100L, 500L, 1_000L, 5_000L, 10_000L).map { n ->
                OptionSheet.Item(act.resources.getQuantityString(R.plurals.predict_points, com.diriktv.sidekick.ui.Fmt.shown(n.toInt()), com.diriktv.sidekick.ui.Fmt.count(act, n.toInt()))) { sheet ->
                    sheet.dismiss()
                    submitVote { com.diriktv.sidekick.data.KickApi.votePrediction(act.slug, p.id, o.id, n) }
                }
            }
        }

    private fun submitVote(send: suspend () -> UiText?) {
        act.lifecycleScope.launch {
            val error = send()
            if (error == null) {
                act.controls.flashOsd(act.getString(R.string.vote_sent), R.drawable.ic_poll)
                act.chat.voted()
            } else {
                act.controls.flashOsd(error.resolve(act), R.drawable.ic_info, 4000)
            }
        }
    }

    /** Fit (the whole picture, black bars if needed), Fill (stretched to the screen) or Zoom (cropped to fill). */
    private fun pictureSizePage() = OptionSheet.Page(act.getString(R.string.picture_size), subtitle = act.getString(R.string.picture_size_remembered)) {
        PlayerActivity.PICTURE_SIZES.map { (key, label, sub) ->
            OptionSheet.Item(act.getString(label), sub = act.getString(sub), checked = prefs.pictureSize == key) {
                act.setPictureSize(key)
                it.back()
            }
        }
    }

    private fun imagePage() = OptionSheet.Page(act.getString(R.string.image_enhancement), subtitle = act.getString(R.string.image_enhancement_ask)) {
        com.diriktv.sidekick.data.ImageMode.entries.map { m ->
            OptionSheet.Item(act.getString(m.label), sub = act.getString(m.about), checked = act.imageMode == m) {
                it.dismiss()
                act.setImageMode(m)
            }
        }
    }

    /** Add a stream to watch alongside, or open the last multi-view set again. */
    private fun multiViewPage(sheet: OptionSheet): OptionSheet.Page {
        val last = prefs.lastMultiView.filterNot { it.equals(act.slug, true) }
        if (last.isEmpty()) return StreamPicker.page(act, sheet, act.getString(R.string.multiview_add), exclude = setOf(act.slug)) { picked ->
            MultiViewActivity.start(act, listOf(act.slug, picked.slug))
            act.finish()
        }
        return OptionSheet.Page(act.getString(R.string.multiview)) {
            listOf(
                OptionSheet.Item(act.getString(R.string.multiview_add), sub = act.getString(R.string.multiview_add_about), icon = R.drawable.ic_multiview, submenu = true) {
                    it.push(StreamPicker.page(act, it, act.getString(R.string.multiview_add), exclude = setOf(act.slug)) { picked ->
                        MultiViewActivity.start(act, listOf(act.slug, picked.slug))
                        act.finish()
                    })
                },
                OptionSheet.Item(act.getString(R.string.multiview_last), sub = (listOf(act.slug) + last).take(MultiViewActivity.MAX_STREAMS).joinToString(", "),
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
        val lowered = act.steady.loweredTo
        val subtitle = if (lowered > 0) act.getString(R.string.quality_held, "${lowered}p") else act.getString(R.string.quality_remembered)
        return OptionSheet.Page(act.getString(R.string.quality), subtitle = subtitle) {
            val overrides = player.trackSelectionParameters.overrides
            // The tallest of the locked qualities is the choice; the rest are only there to fall back on.
            val selected = tracks.indexOfFirst { t -> overrides[t.group.mediaTrackGroup]?.trackIndices?.let { on ->
                on.contains(t.index) && t.group.getTrackFormat(t.index).height == on.maxOf { t.group.getTrackFormat(it).height } } == true }
            listOf(
                OptionSheet.Item(act.getString(R.string.quality_auto), sub = act.getString(R.string.quality_auto_about, playingQuality()), checked = selected < 0) {
                    setQuality(null); it.dismiss()
                }
            ) + tracks.mapIndexed { i, t ->
                val mbps = if (t.format.bitrate > 0) act.getString(R.string.unit_mbps, t.format.bitrate / 1_000_000f) else null
                OptionSheet.Item(qualityLabel(t.format), sub = if (i == 0) act.getString(R.string.quality_source) else null, value = mbps, checked = i == selected) {
                    setQuality(t); it.dismiss()
                }
            }
        }
    }

    private fun setQuality(t: TrackChoice?) {
        // A pick from the menu replaces any cap set after a decoding error.
        if (act.audioOnly) act.toggleAudioOnly()
        val builder = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            .setMaxVideoSize(Int.MAX_VALUE, Int.MAX_VALUE)
        act.qualityHeight = t?.format?.height ?: 0
        act.steady.onQualityChosen()
        if (t != null) builder.setOverrideForType(lockTo(t))
        player.trackSelectionParameters = builder.build()
        prefs.preferredQuality = act.qualityHeight
        act.controls.flashOsd(act.getString(R.string.quality_changed, t?.let { qualityLabel(it.format) } ?: act.getString(R.string.quality_auto)), R.drawable.ic_hd)
    }

    private fun speedPage() = OptionSheet.Page(act.getString(R.string.menu_speed)) {
        speeds.map { s ->
            OptionSheet.Item(speedLabel(s), checked = s == act.speed) {
                act.setSpeed(s); it.dismiss()
                act.controls.flashOsd(act.getString(R.string.speed_changed, speedLabel(s)), R.drawable.ic_speed)
            }
        }
    }

    fun captionsPage() = OptionSheet.Page(act.getString(R.string.captions), subtitle = act.getString(R.string.captions_about)) {
        val tracks = textTracks()
        val disabled = player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        listOf(OptionSheet.Item(act.getString(R.string.off), checked = disabled) {
            // Remembered for every stream from now on.
            prefs.captionsOn = false
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            act.controls.updateCaptionButton(); it.dismiss()
        }) + tracks.map { t ->
            OptionSheet.Item(t.format.label ?: t.format.language ?: act.getString(R.string.captions_track, t.index + 1), checked = !disabled && t.group.isTrackSelected(t.index)) {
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
        return act.getString(when {
            !l.beside -> R.string.chat_over_short
            l.left -> R.string.chat_beside_left_short
            else -> R.string.chat_beside_short
        })
    }

    private fun chatPage() = OptionSheet.Page(act.getString(R.string.chat)) {
        listOfNotNull(
            OptionSheet.Item(act.getString(R.string.settings_show_chat), value = onOff(act.chat.wanted)) {
                act.chat.toggle(remember = true); it.refresh()
            },
            OptionSheet.Item(act.getString(R.string.menu_layout),
                sub = act.channel?.let { act.getString(R.string.menu_layout_about, it.username) } ?: act.getString(R.string.menu_layout_about_channel),
                value = layoutLabel(), icon = R.drawable.ic_layout) {
                it.dismiss()
                act.layoutEditor.show()
            },
            OptionSheet.Item(act.getString(R.string.menu_scroll_back), sub = act.getString(R.string.menu_scroll_back_about), icon = R.drawable.ic_history) {
                it.dismiss()
                if (!act.chat.startScrollBack()) act.controls.flashOsd(act.getString(R.string.menu_scroll_back_hidden), R.drawable.ic_chat)
            },
            // A past broadcast's chat goes with its video already.
            if (act.mode != PlayerActivity.Mode.VOD) OptionSheet.Item(act.getString(R.string.settings_chat_delay), sub = act.getString(R.string.settings_chat_delay_about),
                value = Prefs.chatDelayLabel(prefs.chatDelay).resolve(act), icon = R.drawable.ic_timer, submenu = true) { it.push(chatDelayPage()) } else null,
            OptionSheet.Item(act.getString(R.string.menu_filters), value = filterSummary(), submenu = true) { it.push(filtersPage()) },
            OptionSheet.Item(act.getString(R.string.menu_text_size), value = act.getString(R.string.unit_sp, act.chat.layout.textSize.takeIf { it > 0 } ?: prefs.chatTextSize), submenu = true) { sheet ->
                sheet.push(OptionSheet.Page(act.getString(R.string.settings_chat_text_size)) {
                    Prefs.CHAT_TEXT_SIZES.map { (size, label) ->
                        OptionSheet.Item(act.getString(label), sub = act.getString(R.string.chat_text_sample), subSizeSp = size.toFloat(),
                            value = act.getString(R.string.unit_sp, size), checked = (act.chat.layout.textSize.takeIf { it > 0 } ?: prefs.chatTextSize) == size) { s ->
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
            OptionSheet.Item(act.getString(R.string.settings_message_spacing), value = act.getString(Prefs.CHAT_SPACINGS[prefs.chatSpacing].second), submenu = true) { sheet ->
                sheet.push(OptionSheet.Page(act.getString(R.string.settings_message_spacing)) {
                    Prefs.CHAT_SPACINGS.mapIndexed { i, (_, label) ->
                        OptionSheet.Item(act.getString(label), checked = prefs.chatSpacing == i) { s ->
                            prefs.chatSpacing = i
                            act.chat.refreshStyle()
                            s.back()
                        }
                    }
                })
            },
            OptionSheet.Item(act.getString(R.string.settings_emote_size), value = act.getString(Prefs.emoteSizeLabel(prefs.chatEmoteScale)), submenu = true) { sheet ->
                sheet.push(OptionSheet.Page(act.getString(R.string.settings_emote_size)) {
                    Prefs.EMOTE_SIZES.map { (scale, label) ->
                        OptionSheet.Item(act.getString(label), checked = prefs.chatEmoteScale == scale) { s ->
                            prefs.chatEmoteScale = scale
                            act.chat.refreshStyle()
                            s.back()
                        }
                    }
                })
            },
            OptionSheet.Item(act.getString(R.string.settings_timestamps), sub = act.getString(R.string.settings_timestamps_about), value = onOff(prefs.chatTimestamps)) {
                prefs.chatTimestamps = !prefs.chatTimestamps
                act.chat.setTimestamps(prefs.chatTimestamps)
                it.refresh()
            },
            OptionSheet.Item(act.getString(R.string.settings_show_deleted), sub = act.getString(R.string.settings_show_deleted_about), value = onOff(prefs.chatShowDeleted)) {
                prefs.chatShowDeleted = !prefs.chatShowDeleted
                act.chat.refreshDeleted()
                it.refresh()
            },
            OptionSheet.Item(act.getString(R.string.settings_pinned_message), sub = act.getString(R.string.settings_pinned_message_about), value = onOff(prefs.chatPinned)) {
                prefs.chatPinned = !prefs.chatPinned
                act.chat.refreshExtras()
                it.refresh()
            },
            OptionSheet.Item(act.getString(R.string.settings_polls), sub = act.getString(R.string.settings_polls_about), value = onOff(prefs.chatPolls)) {
                prefs.chatPolls = !prefs.chatPolls
                act.chat.refreshExtras()
                it.refresh()
            },
        )
    }

    private fun chatDelayPage() = OptionSheet.Page(act.getString(R.string.settings_chat_delay), subtitle = act.getString(R.string.settings_chat_delay_ask)) {
        Prefs.CHAT_DELAYS.map { d ->
            OptionSheet.Item(Prefs.chatDelayLabel(d).resolve(act), sub = if (d == Prefs.CHAT_DELAY_AUTO) act.getString(R.string.chat_delay_auto_about) else null,
                checked = prefs.chatDelay == d) {
                prefs.chatDelay = d
                act.chat.tick()
                it.back()
            }
        }
    }

    private fun filterSummary(): String {
        val on = listOf(prefs.chatHideBots, prefs.chatHideCommands, prefs.chatCalm,
            prefs.chatMutedWords.isNotEmpty(), prefs.chatBlockedUsers.isNotEmpty()).count { it }
        return if (on == 0) act.getString(R.string.off) else act.resources.getQuantityString(R.plurals.menu_filters_on, on, on)
    }

    private fun filtersPage() = OptionSheet.Page(act.getString(R.string.chat_filters), subtitle = act.getString(R.string.menu_filters_about)) {
        listOf(
            OptionSheet.Item(act.getString(R.string.settings_hide_bots), sub = act.getString(R.string.settings_hide_bots_about), value = onOff(prefs.chatHideBots)) {
                prefs.chatHideBots = !prefs.chatHideBots; it.refresh()
            },
            OptionSheet.Item(act.getString(R.string.settings_muted_words), sub = act.getString(R.string.menu_muted_words_about),
                value = prefs.chatMutedWords.size.takeIf { it > 0 }?.let { com.diriktv.sidekick.ui.Fmt.number(it.toLong()) } ?: act.getString(R.string.settings_none)) {
                com.diriktv.sidekick.ui.ChatFilterLists.mutedWords(act) { it.refresh() }
            },
            OptionSheet.Item(act.getString(R.string.settings_blocked_users), sub = act.getString(R.string.settings_blocked_users_about),
                value = prefs.chatBlockedUsers.size.takeIf { it > 0 }?.let { com.diriktv.sidekick.ui.Fmt.number(it.toLong()) } ?: act.getString(R.string.settings_none)) {
                com.diriktv.sidekick.ui.ChatFilterLists.blockedUsers(act) { it.refresh() }
            },
            OptionSheet.Item(act.getString(R.string.settings_hide_commands), sub = act.getString(R.string.settings_hide_commands_about), value = onOff(prefs.chatHideCommands)) {
                prefs.chatHideCommands = !prefs.chatHideCommands; it.refresh()
            },
            OptionSheet.Item(act.getString(R.string.settings_calm_chat), sub = act.getString(R.string.menu_calm_chat_about), value = onOff(prefs.chatCalm)) {
                prefs.chatCalm = !prefs.chatCalm; it.refresh()
            },
            OptionSheet.Item(act.getString(R.string.settings_animated_emotes), sub = act.getString(R.string.menu_animated_emotes_about), value = onOff(prefs.chatAnimatedEmotes)) {
                prefs.chatAnimatedEmotes = !prefs.chatAnimatedEmotes
                act.chat.adapter.animatedEmotes = prefs.chatAnimatedEmotes
                it.refresh()
            },
            OptionSheet.Item(act.getString(R.string.settings_seventv), sub = act.getString(R.string.menu_seventv_about), value = onOff(prefs.sevenTvEmotes)) {
                prefs.sevenTvEmotes = !prefs.sevenTvEmotes
                act.channel?.let { c -> act.chat.loadEmotes(c, force = true) }
                it.refresh()
            },
        )
    }

    private fun sleepPage() = OptionSheet.Page(act.getString(R.string.sleep_timer), subtitle = act.getString(R.string.sleep_about)) {
        val timer = act.sleepTimer
        buildList {
            add(OptionSheet.Item(act.getString(R.string.off), checked = !timer.active) { timer.cancel(); act.controls.updateMeta(); it.back() })
            for (m in listOf(15, 30, 45, 60, 90, 120)) {
                val label = when {
                    m < 60 -> act.resources.getQuantityString(R.plurals.minutes, m, m)
                    m == 90 -> act.getString(R.string.sleep_hour_and_a_half)
                    else -> act.resources.getQuantityString(R.plurals.hours, m / 60, m / 60)
                }
                add(OptionSheet.Item(label) {
                    timer.start(m)
                    act.controls.updateMeta()
                    act.controls.flashOsd(act.getString(R.string.sleep_set, label), R.drawable.ic_timer)
                    it.dismiss()
                })
            }
            if (act.mode != PlayerActivity.Mode.VOD) {
                add(OptionSheet.Item(act.getString(R.string.sleep_stream_ends), sub = act.getString(R.string.sleep_stream_ends_about), checked = timer.endOfStream) {
                    timer.startEndOfStream()
                    act.controls.updateMeta()
                    act.controls.flashOsd(act.channel?.let { c -> act.getString(R.string.sleep_stopping_channel, c.username) } ?: act.getString(R.string.sleep_stopping_stream), R.drawable.ic_timer)
                    it.dismiss()
                })
            }
            if (act.mode == PlayerActivity.Mode.VOD) {
                add(OptionSheet.Item(act.getString(R.string.sleep_video_ends), checked = timer.endOfVideo) {
                    timer.startEndOfVideo()
                    act.controls.updateMeta()
                    act.controls.flashOsd(act.getString(R.string.sleep_stopping_video), R.drawable.ic_timer)
                    it.dismiss()
                })
            }
        }
    }

    private fun dropsSummary(): String? {
        val ready = com.diriktv.sidekick.data.Drops.readyCount
        if (ready > 0) return act.resources.getQuantityString(R.plurals.menu_drops_ready, ready, ready)
        val c = act.channel
        val matching = if (c != null) com.diriktv.sidekick.data.Drops.forChannel(c.slug, c.liveCategoryId) else emptyList()
        val first = matching.firstOrNull()
        if (first != null && first.maxRequiredMinutes > 0) {
            return if (first.progressMinutes > 0) {
                "${watchTime(first.progressMinutes)} / ${watchTime(first.maxRequiredMinutes)}"
            } else {
                act.getString(R.string.menu_drops_active)
            }
        }
        return if (act.watchTracker.active) act.getString(R.string.menu_drops_tracking) else null
    }

    private fun watchTime(minutes: Int) = com.diriktv.sidekick.data.DropCampaign.formatMinutes(minutes).resolve(act)

    private fun claim(sheet: OptionSheet, camp: com.diriktv.sidekick.data.DropCampaign, r: com.diriktv.sidekick.data.DropReward, onClaimed: () -> Unit) {
        act.lifecycleScope.launch {
            val err = com.diriktv.sidekick.data.Drops.claim(camp.id, r.id)
            if (err == null) onClaimed()
            act.controls.flashOsd(err?.text?.resolve(act) ?: act.getString(R.string.drop_claimed, r.title.resolve(act)), R.drawable.ic_gift, 3500)
            if (sheet.isShowing) sheet.refresh()
        }
    }

    private fun dropsPage(host: OptionSheet): OptionSheet.Page {
        act.lifecycleScope.launch {
            runCatching { com.diriktv.sidekick.data.Drops.load(maxAgeMs = 15_000L) }
            if (host.isShowing) host.refresh()
        }
        // Rewards offered on this page, and those claimed from it. A claimed one keeps its place:
        // the row that moved up instead would get focus, and a second OK.
        val offered = LinkedHashMap<String, Pair<com.diriktv.sidekick.data.DropCampaign, com.diriktv.sidekick.data.DropReward>>()
        val claimed = HashSet<String>()
        return OptionSheet.Page(act.getString(R.string.menu_drops), eyebrow = act.channel?.username ?: "Kick Drops", startAtChecked = false) {
            val signedIn = com.diriktv.sidekick.data.Follows.signedIn && !com.diriktv.sidekick.data.Follows.sessionExpired
            val c = act.channel
            val matching = if (c != null) com.diriktv.sidekick.data.Drops.forChannel(c.slug, c.liveCategoryId) else emptyList()
            val ready = if (signedIn) com.diriktv.sidekick.data.Drops.readyRewards() else emptyList()
            buildList {
                // First, so the reward card's "OK Claim it" lands on what it's about.
                for (it in ready) offered[it.second.id] = it
                for ((camp, r) in offered.values) {
                    if (r.id in claimed) {
                        add(OptionSheet.Item(r.title.resolve(act), sub = camp.name, value = act.getString(R.string.drops_value_claimed), icon = R.drawable.ic_gift, checked = true) {})
                    } else if (ready.any { it.second.id == r.id }) {
                        add(OptionSheet.Item(r.title.resolve(act), sub = com.diriktv.sidekick.ui.Fmt.join(act, listOf(camp.name, act.getString(R.string.menu_drops_select))),
                            value = act.getString(R.string.drops_value_claim), icon = R.drawable.ic_gift) { s -> claim(s, camp, r) { claimed += r.id } })
                    }
                }
                if (!signedIn) {
                    add(OptionSheet.Item(act.getString(R.string.menu_drops_sign_in), sub = act.getString(R.string.menu_drops_sign_in_about),
                        icon = R.drawable.ic_account) { s ->
                        s.dismiss()
                        act.startActivity(android.content.Intent(act, com.diriktv.sidekick.ui.LoginActivity::class.java))
                    })
                } else {
                    val trackingLabel = when {
                        !prefs.dropsAutoTrack -> act.getString(R.string.off)
                        act.watchTracker.active -> act.getString(R.string.menu_drops_active)
                        else -> act.getString(R.string.on)
                    }
                    add(OptionSheet.Item(
                        act.getString(R.string.menu_drops_track),
                        sub = if (matching.isNotEmpty()) act.getString(R.string.menu_drops_track_counting, matching.first().name)
                        else act.getString(R.string.menu_drops_track_about),
                        value = trackingLabel,
                        icon = R.drawable.ic_gift,
                    ) { s ->
                        prefs.dropsAutoTrack = !prefs.dropsAutoTrack
                        act.syncWatchTracker()
                        s.refresh()
                    })
                    add(OptionSheet.Item(
                        act.getString(R.string.settings_drops_auto_claim),
                        sub = act.getString(R.string.menu_drops_auto_claim_about),
                        value = onOff(prefs.dropsAutoClaim),
                        icon = R.drawable.ic_check,
                    ) { s ->
                        prefs.dropsAutoClaim = !prefs.dropsAutoClaim
                        s.refresh()
                    })
                }
                for (camp in matching) {
                    for (r in camp.rewards) {
                        if (signedIn && r.readyToClaim || r.id in claimed) continue // above
                        val req = watchTime(r.requiredMinutes)
                        val watched = watchTime(r.watchedMinutes)
                        val sub = when {
                            r.claimed -> com.diriktv.sidekick.ui.Fmt.join(act, listOf(camp.name, act.getString(R.string.drops_value_claimed)))
                            signedIn && r.watchedMinutes > 0 -> com.diriktv.sidekick.ui.Fmt.join(act, listOf(camp.name, "$watched / $req"))
                            else -> com.diriktv.sidekick.ui.Fmt.join(act, listOf(camp.name, act.getString(R.string.drops_watch, req)))
                        }
                        val value = when {
                            r.claimed -> act.getString(R.string.drops_value_claimed)
                            signedIn && r.requiredMinutes > 0 -> com.diriktv.sidekick.ui.Fmt.percent(r.percent)
                            else -> req
                        }
                        add(OptionSheet.Item(r.title.resolve(act), sub = sub, value = value, icon = R.drawable.ic_gift, checked = r.claimed) {})
                    }
                }
                if (matching.isEmpty() && ready.isEmpty() && claimed.isEmpty()) {
                    add(OptionSheet.Item(act.getString(R.string.menu_drops_none),
                        sub = act.getString(R.string.menu_drops_none_about),
                        icon = R.drawable.ic_info) {})
                }
                add(OptionSheet.Item(act.getString(R.string.menu_drops_refresh), icon = R.drawable.ic_refresh) { s ->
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
