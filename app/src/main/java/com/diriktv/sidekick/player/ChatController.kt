package com.diriktv.sidekick.player

import android.animation.ValueAnimator
import android.view.View
import android.widget.FrameLayout
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.diriktv.sidekick.R
import com.diriktv.sidekick.data.ChannelInfo
import com.diriktv.sidekick.data.ChatClient
import com.diriktv.sidekick.data.ChatMessage
import com.diriktv.sidekick.data.Deletions
import com.diriktv.sidekick.data.HeldChat
import com.diriktv.sidekick.data.KickApi
import com.diriktv.sidekick.data.PhoneChat
import com.diriktv.sidekick.data.Prefs
import com.diriktv.sidekick.data.Removal
import com.diriktv.sidekick.data.SevenTv
import com.diriktv.sidekick.data.UiText
import com.diriktv.sidekick.data.moderate
import com.diriktv.sidekick.data.uiText
import com.diriktv.sidekick.ui.Fmt
import com.diriktv.sidekick.ui.dp
import com.diriktv.sidekick.ui.setVisible
import kotlinx.coroutines.launch

/** The chat panel: connecting, filtering and pacing messages, and placing it beside or over the video. */
internal class ChatController(private val act: PlayerActivity) {
    companion object {
        /** Calm chat shows one message per interval and lets the queue run at most this far behind. */
        private const val CALM_INTERVAL_MS = 450L
        private const val CALM_BACKLOG = 12
        /** Messages arriving within this long of each other go into chat together. */
        private const val FLUSH_MS = 100L
        /** Polls arrive live over the socket; the API is only asked this often, and only while chat shows. */
        private const val POLL_CHECK_MS = 60_000L
        /** How often messages waiting for the picture are looked at. */
        private const val HELD_CHECK_MS = 150L
        /** The picture going back further than this is a rewind, not the player settling. */
        private const val REWIND_MS = 3_000L
        /** Assumed distance from live until the player knows: more than usual, so nothing is given away. */
        private const val ASSUMED_BEHIND_MS = 20_000L
    }

    private val prefs = act.prefs
    private val panel: View = act.findViewById(R.id.chatPanel)
    private val list: RecyclerView = act.findViewById(R.id.chatList)
    private val stage: View = act.findViewById(R.id.stage)
    val adapter = ChatAdapter(act, prefs.chatTextSize).apply {
        showTimestamps = prefs.chatTimestamps
        spacingDp = com.diriktv.sidekick.data.Prefs.CHAT_SPACINGS[prefs.chatSpacing.coerceIn(0, 2)].first
        emoteScale = prefs.chatEmoteScale
    }
    private val pinnedView: android.widget.TextView = act.findViewById(R.id.chatPinned)
    private val modesView: android.widget.TextView = act.findViewById(R.id.chatModes)
    private val pollView: android.widget.LinearLayout = act.findViewById(R.id.chatPoll)
    private var pinned: ChatMessage? = null
    private var poll: com.diriktv.sidekick.data.ChatPoll? = null
    private var liveChannel: ChannelInfo? = null
    private val pollTick = object : Runnable {
        override fun run() {
            if (shown && System.currentTimeMillis() - lastPollCheck >= POLL_CHECK_MS) checkPolls()
            act.ui.postDelayed(this, 15_000)
        }
    }
    private var lastPollCheck = 0L
    /** A prediction event came in: look it up once things settle (they come in bursts). */
    private val predictionCheck = Runnable { checkPolls() }
    private val filter = ChatFilter(prefs)
    /** What moderators removed in this channel, for messages that turn up after they were deleted. */
    private val deletions = Deletions()

    private var client: ChatClient? = null
    private var connecting = false
    private var emotesFor = -1

    /** Whether the viewer wants chat open; it only shows on live streams. */
    var wanted = false

    private val backlog = ArrayDeque<ChatMessage>()
    /** Messages waiting for the next flush into the list. */
    private val incoming = ArrayList<ChatMessage>()
    private var flushPosted = false
    private val flushRunnable = Runnable { flush() }
    /** When the last live message arrived (local time), to tell which recent ones were missed in an outage. */
    private var lastLiveAt = 0L
    private var draining = false
    private val drainNext = Runnable { drain() }
    private var animator: ValueAnimator? = null

    // New messages slide in gently; changes (emotes arriving) redraw without flashing.
    private val slideIn = androidx.recyclerview.widget.DefaultItemAnimator().apply {
        addDuration = 140
        moveDuration = 140
        removeDuration = 0
        changeDuration = 0
        supportsChangeAnimations = false
    }
    private var lastAddAt = 0L

    init {
        list.layoutManager = LinearLayoutManager(act).apply { stackFromEnd = true }
        list.adapter = adapter
        list.itemAnimator = slideIn
        adapter.mentionName = prefs.accountName?.takeIf { com.diriktv.sidekick.data.Follows.signedIn }
        adapter.animatedEmotes = prefs.chatAnimatedEmotes
    }

    /** Chat is on screen: live, or replaying a past broadcast's chat, and not in picture-in-picture. */
    val shown get() = wanted && (act.mode != PlayerActivity.Mode.VOD || canReplay) && !act.inPip && !covered

    /** Shows or hides chat; [remember]ed for the next stream, unless it's only for this spell of listening. */
    fun toggle(remember: Boolean) {
        wanted = !wanted
        if (remember && !act.audioOnly) prefs.chatEnabled = wanted
        applyLayout(animate = true)
    }

    /** Something (the ▼ live rail) has the screen for a moment: chat steps aside, then comes back. */
    var covered = false
        set(value) {
            if (field == value) return
            field = value
            applyLayout(animate = true)
        }

    // region delay: live chat waits for the picture (Settings → Chat → Chat delay)

    private val held = HeldChat()
    private var heldPosted = false
    private val heldTick = Runnable { heldPosted = false; if (!replayingLive) showHeld() }
    /** How far behind live the picture was when the player last knew. */
    private var behindMs = ASSUMED_BEHIND_MS
    /** Chat has shown what was said up to here (this TV's clock). */
    private var shownUpTo = 0L

    private val delayed get() = prefs.chatDelay != 0

    /** Rewound into the recording with the delay on automatic: chat is played back from there too. */
    private var replayingLive = false
    private val wantsLiveReplay get() = act.mode == PlayerActivity.Mode.DVR && prefs.chatDelay == Prefs.CHAT_DELAY_AUTO &&
        act.streamStartMs > 0 && act.channel != null

    /** Called a couple of times a second, and when the delay is changed. */
    fun tick() {
        if (act.mode != PlayerActivity.Mode.VOD && wantsLiveReplay != replayingLive) {
            replayingLive = !replayingLive
            if (replayingLive) {
                act.channel?.let { startReplay(it, act.streamStartMs) }
            } else {
                // Back to live: what came in meanwhile takes over from the recording's chat.
                stopReplay()
                forgetShown()
            }
        }
        if (act.mode == PlayerActivity.Mode.VOD || replayingLive) tickReplay(act.player.currentPosition) else showHeld()
    }

    private fun forgetShown() {
        adapter.clear()
        incoming.clear()
        backlog.clear()
        shownUpTo = 0
    }

    /** What was said until when (this TV's clock) can show now. */
    private fun dueUpTo(): Long {
        val now = System.currentTimeMillis()
        return when (val delay = prefs.chatDelay) {
            0 -> Long.MAX_VALUE
            Prefs.CHAT_DELAY_AUTO -> {
                // Grows while paused, so chat stands still with the picture.
                act.player.currentLiveOffset.takeIf { it != androidx.media3.common.C.TIME_UNSET }?.let { behindMs = it }
                now - behindMs
            }
            else -> now - delay * 1_000L
        }
    }

    private fun hold(m: ChatMessage) {
        held.add(m)
        waitForHeld()
    }

    private fun waitForHeld() {
        if (heldPosted || held.isEmpty || replayingLive) return
        heldPosted = true
        act.ui.postDelayed(heldTick, HELD_CHECK_MS)
    }

    /** Shows the messages the picture has caught up with; after a rewind, takes back the ones it hasn't got to yet. */
    private fun showHeld() {
        val upTo = dueUpTo()
        if (upTo < shownUpTo - REWIND_MS) {
            val later = { m: ChatMessage -> !m.isSystem && m.receivedAt > upTo }
            (adapter.take(later) + backlog.filter(later) + incoming.filter(later)).forEach { held.add(it) }
            backlog.removeAll(later)
            incoming.removeAll(later)
        }
        shownUpTo = upTo
        val due = held.release(upTo).takeLast(ChatAdapter.MAX_MESSAGES)
        // The first ones are from before joining: they go in at once, above the connection's own lines.
        if (due.size > 1 && !adapter.hasMessages && incoming.all { it.isSystem }) showEarlier(due) else due.forEach { show(it) }
        waitForHeld()
    }

    /** [m] from Kick's list of recent messages, with its time on this TV's clock like the ones heard live. */
    private fun onThisClock(m: ChatMessage) =
        if (KickApi.serverClockSkewMs == 0L) m else m.copy(receivedAt = m.receivedAt + KickApi.serverClockSkewMs)

    // endregion

    // region replay: a past broadcast's chat, played back in step with the video

    private var replayChannelId = 0
    /** Wall-clock time (UTC) of the video's first frame; 0 when there's nothing to replay. */
    private var replayStart = 0L
    /** Video position of the next five-second window of chat to fetch. */
    private var replayNext = 0L
    private var replayLastPos = -1L
    private var replayFetching = false
    private var replayRetryAt = 0L
    private var replayGen = 0
    private val replayQueue = ArrayDeque<Pair<Long, ChatMessage>>()

    /** This is a past broadcast (not a clip) whose chat Kick kept, or a live one's recording (see [tick]). */
    val canReplay get() = replayStart > 0 && (replayingLive || act.mode == PlayerActivity.Mode.VOD && !act.isClip && prefs.chatReplay)

    fun startReplay(c: ChannelInfo, startUtcMs: Long) {
        if (replayStart == startUtcMs && replayChannelId == c.id) return
        replayChannelId = c.id
        replayStart = startUtcMs
        replayLastPos = -1
        loadEmotes(c)
        prefetchEmotes(c)
    }

    /** Called a couple of times a second with the video position. */
    private fun tickReplay(pos: Long) {
        if (!canReplay || !shown) return
        // First run, or a jump (seek, or chat reopened after a while): start over a little before here.
        if (replayLastPos < 0 || pos < replayLastPos - 3_000 || pos > replayLastPos + 20_000) {
            replayGen++
            replayQueue.clear()
            replayFetching = false
            adapter.clear()
            replayNext = (pos - 15_000).coerceAtLeast(0) / 5_000 * 5_000
        }
        replayLastPos = pos
        while (true) {
            val next = replayQueue.firstOrNull() ?: break
            if (next.first > pos) break
            replayQueue.removeFirst()
            if (filter.allows(next.second)) add(next.second)
        }
        if (!replayFetching && replayNext <= pos + 10_000 && System.currentTimeMillis() >= replayRetryAt) fetchReplay()
    }

    private fun fetchReplay() {
        val gen = replayGen
        val from = replayNext
        replayFetching = true
        act.lifecycleScope.launch {
            val msgs = runCatching { KickApi.chatHistory(replayChannelId, replayStart + from) }.getOrNull()
            if (gen != replayGen) return@launch
            replayFetching = false
            if (msgs == null) {
                replayRetryAt = System.currentTimeMillis() + 5_000
                return@launch
            }
            replayQueue.addAll(deletions.applyTo(msgs, prefs.chatShowDeleted).map { (it.receivedAt - replayStart) to it }.sortedBy { it.first })
            replayNext = from + 5_000
        }
    }

    private fun stopReplay() {
        replayGen++
        replayStart = 0
        replayQueue.clear()
        replayFetching = false
    }

    // endregion

    /**
     * Bumped by [reset] (switching channels) and [disconnect]. Every lookup started for a channel
     * checks it when it returns, so a slow answer for the previous channel can't land in this one.
     */
    private var generation = 0

    fun connect(c: ChannelInfo) {
        val gen = generation
        refreshDeleted()
        if (liveChannel?.id != c.id) {
            liveChannel = c
            modes = c.chatModes
            showModes()
            // The pinned message and the latest messages, so chat isn't empty on joining.
            act.lifecycleScope.launch {
                val recent = runCatching { KickApi.recentChat(c.id) }.getOrNull() ?: return@launch
                if (gen != generation) return@launch
                pinned = recent.pinned
                showPinned()
                if (!adapter.hasMessages) {
                    val earlier = deletions.applyTo(recent.messages.map { onThisClock(it) }.filter { filter.allows(it) && !has(it.id) }, prefs.chatShowDeleted)
                    if (delayed) earlier.forEach { hold(it) } else showEarlier(earlier)
                }
            }
            lastPollCheck = 0
            act.ui.removeCallbacks(pollTick)
            act.ui.post(pollTick)
        }
        loadEmotes(c)
        prefetchEmotes(c)
        if (c.chatroomId == 0 || client != null || connecting) return
        connecting = true
        act.lifecycleScope.launch {
            val (key, cluster) = KickApi.pusherConfig(c.id)
            // Switched channels (or left) while asking: the newer connect() owns chat now.
            if (gen != generation) return@launch
            connecting = false
            if (act.isDestroyed || client != null) return@launch
            client = ChatClient(
                chatroomId = c.chatroomId,
                appKey = key,
                cluster = cluster,
                onMessage = { receive(it) },
                onDeleted = { id, by ->
                    deletions.deleted(id, by)
                    moderate(by) { it.id == id }
                    PhoneChat.delete(id, by)
                },
                onStatus = { system(it) },
                channelId = c.id,
                onRaid = { act.onRaid(it) },
                onPinned = { pinned = it; showPinned() },
                onPoll = { poll = it; showPoll() },
                onBan = { user, line ->
                    deletions.banned(user)
                    moderate { !it.isSystem && it.username.equals(user, true) }
                    PhoneChat.removeUser(user)
                    system(line)
                },
                onCleared = {
                    moderate { !it.isSystem }
                    PhoneChat.clear()
                    if (!prefs.chatShowDeleted) adapter.clear()
                    system(uiText(R.string.chat_cleared))
                },
                // Subs and hosts are part of what happens on the stream, so they wait for it too.
                onEvent = { if (delayed) hold(systemLine(it.text)) else system(it.text) },
                onModes = { modes = it; showModes() },
                onStreamEnded = { act.onStreamEnded() },
                onPrediction = {
                    act.ui.removeCallbacks(predictionCheck)
                    act.ui.postDelayed(predictionCheck, 1_500)
                },
                onReconnected = { catchUp(c, gen) },
            ).also { it.connect() }
            PhoneChat.target = PhoneChat.Target(c.slug, c.username, c.avatar, c.chatroomId, c.subscriberBadges)
            PhoneChat.sevenTv = adapter.thirdPartyEmotes
        }
    }

    private fun systemLine(text: UiText) = ChatMessage("sys-${System.nanoTime()}", "", null, text.resolve(act), emptyList(), isSystem = true)

    private fun system(text: UiText) = add(systemLine(text))

    /** Messages from before joining, above anything already in chat. */
    private fun showEarlier(earlier: List<ChatMessage>) {
        adapter.prepend(earlier)
        if (act.mode != PlayerActivity.Mode.VOD) earlier.forEach { PhoneChat.record(it) }
        if (panel.visibility == View.VISIBLE) list.scrollToPosition((adapter.itemCount - 1).coerceAtLeast(0))
    }

    /** Back after an outage: adds the messages Kick has from while chat was down. */
    private fun catchUp(c: ChannelInfo, gen: Int) {
        val since = lastLiveAt - 3_000
        act.lifecycleScope.launch {
            val recent = runCatching { KickApi.recentChat(c.id) }.getOrNull() ?: return@launch
            if (gen != generation) return@launch
            val missed = recent.messages.map { onThisClock(it) }.filter { it.receivedAt > since && filter.allows(it) && !has(it.id) }
            deletions.applyTo(missed, prefs.chatShowDeleted).forEach { if (delayed) hold(it) else add(it) }
        }
    }

    /** Message [id] is in chat already, or on its way in. */
    private fun has(id: String) = adapter.contains(id) || held.contains(id) || incoming.any { it.id == id } || backlog.any { it.id == id }

    /**
     * A moderator removed the messages [which] picks, wherever they've got to: marked as removed
     * [by] them if the viewer keeps deleted messages, gone otherwise.
     */
    private fun moderate(by: Removal = Removal.MODERATOR, which: (ChatMessage) -> Boolean) {
        val keep = prefs.chatShowDeleted
        PhoneChat.keepDeleted = keep
        held.moderate(keep, by, which)
        if (!keep) replayQueue.removeAll { which(it.second) }
        else for (i in replayQueue.indices) replayQueue[i].let { (at, m) -> if (!m.deleted && which(m)) replayQueue[i] = at to m.copy(removal = by) }
        backlog.moderate(keep, by, which)
        incoming.moderate(keep, by, which)
        if (keep) adapter.markDeleted(by, which) else adapter.remove(which)
    }

    /** "Show deleted messages" may have changed: turned off, the ones marked so far go. */
    fun refreshDeleted() {
        PhoneChat.keepDeleted = prefs.chatShowDeleted
        if (prefs.chatShowDeleted) return
        held.removeAll { it.deleted }
        replayQueue.removeAll { it.second.deleted }
        backlog.removeAll { it.deleted }
        incoming.removeAll { it.deleted }
        adapter.remove { it.deleted }
    }

    private var modes = com.diriktv.sidekick.data.ChatModes()

    /** A small line under the chat title when chat is restricted (slow mode, followers-only…). */
    private fun showModes() {
        if (act.mode != PlayerActivity.Mode.VOD) PhoneChat.modes = modes
        val text = modes.describe()?.takeIf { act.mode != PlayerActivity.Mode.VOD }
        modesView.setVisible(text != null)
        modesView.text = text?.resolve(act)
    }

    /** (Re)loads 7TV emotes for [c], or clears them when they're turned off. */
    fun loadEmotes(c: ChannelInfo, force: Boolean = false) {
        if (!prefs.sevenTvEmotes) {
            emotesFor = -1
            adapter.thirdPartyEmotes = emptyMap()
            return
        }
        if (emotesFor == c.userId && !force) return
        emotesFor = c.userId
        val gen = generation
        act.lifecycleScope.launch {
            val emotes = SevenTv.emotes(c.userId)
            if (gen != generation || emotesFor != c.userId) return@launch
            adapter.thirdPartyEmotes = emotes
            if (act.mode != PlayerActivity.Mode.VOD) PhoneChat.sevenTv = adapter.thirdPartyEmotes
            // Most channels have a modest 7TV set; warm it too (a huge one is left to load as used).
            if (adapter.thirdPartyEmotes.size <= 300) adapter.prefetch(adapter.thirdPartyEmotes.values)
        }
    }

    fun setSubscriberBadges(c: ChannelInfo) {
        if (adapter.subscriberBadges.isEmpty()) {
            adapter.subscriberBadges = c.subscriberBadges
            adapter.prefetch(c.subscriberBadges.map { it.second })
        }
    }

    private var prefetchedFor: String? = null

    /** Warms the image cache with the channel's Kick emotes so busy chat isn't waiting on each one. */
    private fun prefetchEmotes(c: ChannelInfo) {
        if (prefetchedFor == c.slug) return
        prefetchedFor = c.slug
        val gen = generation
        act.lifecycleScope.launch {
            val urls = runCatching { KickApi.emoteUrls(c.slug) }.getOrNull()
            if (gen == generation) urls?.let { adapter.prefetch(it) }
        }
    }

    /** Spacing or emote size changed in the menu. */
    fun refreshStyle() {
        adapter.spacingDp = com.diriktv.sidekick.data.Prefs.CHAT_SPACINGS[prefs.chatSpacing.coerceIn(0, 2)].first
        adapter.emoteScale = prefs.chatEmoteScale
        adapter.restyle()
        showPinned()
    }

    /** The pinned message or poll settings changed. */
    fun refreshExtras() {
        showPinned()
        showPoll()
        if (prefs.chatPolls) checkPolls()
    }

    private fun showPinned() {
        val m = pinned
        val show = m != null && prefs.chatPinned && act.mode != PlayerActivity.Mode.VOD
        pinnedView.setVisible(show)
        if (!show || m == null) return
        pinnedView.text = adapter.renderMessage(m, pinnedView.lineHeight)
        val pin = act.getDrawable(R.drawable.ic_pin)!!.mutate()
        val size = act.dp(15)
        pin.setBounds(0, 0, size, size)
        pinnedView.setCompoundDrawablesRelative(pin, null, null, null)
    }

    /**
     * Checks Kick for a running poll and the latest prediction. Polls also arrive live over the
     * socket, so this only runs every [POLL_CHECK_MS] while chat is on screen, and when a
     * prediction event comes in.
     */
    private fun checkPolls() {
        val c = liveChannel ?: return
        if (!prefs.chatPolls || act.mode == PlayerActivity.Mode.VOD) return
        lastPollCheck = System.currentTimeMillis()
        act.lifecycleScope.launch {
            val p = runCatching { KickApi.poll(c.slug) }.getOrNull()
                ?: runCatching { KickApi.prediction(c.slug, com.diriktv.sidekick.ui.Fmt.parseUtc(c.liveStartTime) ?: 0) }.getOrNull()
            if (liveChannel?.id != c.id) return@launch
            poll = p
            showPoll()
        }
    }

    /** The poll card's top line, kept to update the countdown in place. */
    private var pollHead: android.widget.TextView? = null
    /** Which poll the card shows now (kind + title + answers), to tell an update from a new poll. */
    private var pollShown: String? = null

    /** Ticks the poll's time left down every second, between Kick's updates. */
    private val pollCountdown = object : Runnable {
        override fun run() {
            val p = poll ?: return
            pollHead?.text = pollHeadText(p)
            if (p.state == "ACTIVE" && p.secondsLeftNow() > 0) act.ui.postDelayed(this, 1000)
        }
    }

    private fun pollHeadText(p: com.diriktv.sidekick.data.ChatPoll): String {
        val left = p.secondsLeftNow()
        val prediction = p.kind == com.diriktv.sidekick.data.ChatPoll.PREDICTION
        val state = when {
            prediction && p.state == "RESOLVED" -> R.string.chat_poll_decided
            prediction && p.state == "CANCELLED" -> R.string.chat_poll_cancelled
            prediction && (p.state == "LOCKED" || (p.state == "ACTIVE" && left == 0)) -> R.string.chat_poll_locked
            !prediction && (p.state == "ENDED" || left == 0 && p.secondsLeft > 0) -> R.string.chat_poll_results
            else -> null
        }
        val head = listOfNotNull(if (prediction) R.string.chat_poll_prediction else R.string.chat_poll_poll, state).joinToString(" • ") { act.getString(it) }
        return if (left > 0) "$head  •  ${act.getString(R.string.chat_poll_time_left, Fmt.time(left * 1000L))}" else head
    }

    /**
     * The poll or prediction card: its question, then each answer with a bar of its share. An
     * update to the same poll moves the bars to their new shares instead of redrawing the card.
     */
    private fun showPoll() {
        val p = poll
        val show = p != null && prefs.chatPolls && act.mode != PlayerActivity.Mode.VOD && p.options.isNotEmpty()
        pollView.setVisible(show)
        act.ui.removeCallbacks(pollCountdown)
        PhoneChat.poll = p.takeIf { show }
        if (!show || p == null) {
            pollShown = null
            return
        }
        val total = p.total.coerceAtLeast(1)
        val leader = p.options.maxOf { it.amount }
        val options = p.options.take(5)
        val identity = p.kind + "|" + p.title + "|" + options.joinToString("|") { it.label }
        if (identity == pollShown) {
            pollHead?.text = pollHeadText(p)
            options.forEachIndexed { i, o ->
                (pollView.getChildAt(i + 2) as? PollBar)?.update(o.amount.toFloat() / total, o.won || (o.amount == leader && o.amount > 0))
            }
        } else {
            pollShown = identity
            pollView.removeAllViews()
            pollHead = android.widget.TextView(act).apply {
                text = pollHeadText(p)
                textSize = 11f
                letterSpacing = Fmt.spacing(act, 0.08f)
                com.diriktv.sidekick.ui.AppFonts.get(act, com.diriktv.sidekick.ui.AppFonts.Weight.MEDIUM).let { typeface = it }
                setTextColor(act.getColor(R.color.kick_green))
            }
            pollView.addView(pollHead)
            pollView.addView(android.widget.TextView(act).apply {
                text = p.title
                textSize = 14f
                typeface = com.diriktv.sidekick.ui.AppFonts.get(act, com.diriktv.sidekick.ui.AppFonts.Weight.BOLD)
                setTextColor(act.getColor(R.color.text_primary))
                setPadding(0, act.dp(2), 0, act.dp(6))
            })
            for (o in options) {
                pollView.addView(PollBar(act, o.label, o.amount.toFloat() / total, highlight = o.won || (o.amount == leader && o.amount > 0)),
                    android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, act.dp(24)).apply {
                        topMargin = act.dp(4)
                    })
            }
            if (canVote(p)) pollView.addView(android.widget.TextView(act).apply {
                setText(R.string.chat_poll_vote_hint)
                textSize = 11f
                setTextColor(act.getColor(R.color.text_secondary))
                setPadding(0, act.dp(6), 0, 0)
            })
        }
        if (p.state == "ACTIVE" && p.secondsLeftNow() > 0) act.ui.postDelayed(pollCountdown, 1000)
    }

    /** Signed in, and the poll or prediction still takes votes. */
    fun canVote(p: com.diriktv.sidekick.data.ChatPoll? = poll) =
        p != null && com.diriktv.sidekick.data.Follows.signedIn && p.state == "ACTIVE" &&
            (p.secondsLeft == 0 || p.secondsLeftNow() > 0)

    /** The poll or prediction on screen, if there's one to vote in. */
    val votable get() = poll?.takeIf { canVote(it) && act.mode != PlayerActivity.Mode.VOD }

    /** A vote went in (from the TV): look again soon so the card shows it. */
    fun voted() {
        act.ui.removeCallbacks(predictionCheck)
        act.ui.postDelayed(predictionCheck, 1_500)
    }

    fun setTimestamps(on: Boolean) {
        adapter.showTimestamps = on
        adapter.restyle()
    }

    fun setTextSize(sp: Int) {
        adapter.textSizeSp = sp
        adapter.restyle()
    }

    /**
     * The player went into the background: drop the connection and stop the poll checks, keeping
     * what's on screen. The next [connect] starts them again.
     */
    fun disconnect() {
        generation++
        close()
        client = null
        connecting = false
        liveChannel = null
    }

    /** Drops the connection and messages (switching to another channel). */
    fun reset() {
        stopScrollBack()
        generation++
        close()
        client = null
        connecting = false
        emotesFor = -1
        prefetchedFor = null
        stopReplay()
        replayingLive = false
        behindMs = ASSUMED_BEHIND_MS
        shownUpTo = 0
        act.ui.removeCallbacks(pollTick)
        liveChannel = null
        pinned = null
        poll = null
        pollShown = null
        act.ui.removeCallbacks(pollCountdown)
        modes = com.diriktv.sidekick.data.ChatModes()
        showModes()
        showPinned()
        showPoll()
        incoming.clear()
        deletions.clear()
        adapter.clear()
        adapter.subscriberBadges = emptyList()
        adapter.thirdPartyEmotes = emptyMap()
    }

    fun close() {
        act.ui.removeCallbacks(drainNext)
        act.ui.removeCallbacks(flushRunnable)
        act.ui.removeCallbacks(predictionCheck)
        act.ui.removeCallbacks(heldTick)
        heldPosted = false
        held.clear()
        flushPosted = false
        // Messages already in hand still go in; only the live connection stops.
        if (incoming.isNotEmpty()) flush()
        backlog.clear()
        draining = false
        client?.close()
        act.ui.removeCallbacks(pollTick)
        if (PhoneChat.target?.slug.equals(act.slug, true)) PhoneChat.target = null
    }

    private fun receive(m: ChatMessage) {
        lastLiveAt = System.currentTimeMillis()
        if (!filter.allows(m)) return
        if (delayed) hold(m) else show(m)
    }

    private fun show(m: ChatMessage) {
        if (!prefs.chatCalm || m.isSystem) {
            add(m)
            return
        }
        backlog.addLast(m)
        // Far behind: skip the oldest so chat stays roughly in step with the stream.
        while (backlog.size > CALM_BACKLOG) backlog.removeFirst()
        if (!draining) drain()
    }

    private fun drain() {
        val m = backlog.removeFirstOrNull()
        if (m == null) {
            draining = false
            return
        }
        draining = true
        add(m)
        act.ui.postDelayed(drainNext, CALM_INTERVAL_MS)
    }

    // region scroll back

    /** Chat is paused to read back through it: new messages wait below, and the list doesn't jump. */
    var paused = false
        private set
    private var newWhilePaused = 0
    private val pill: android.widget.TextView by lazy {
        android.widget.TextView(act).apply {
            textSize = 13f
            com.diriktv.sidekick.ui.AppFonts.get(act, com.diriktv.sidekick.ui.AppFonts.Weight.BOLD).let { typeface = it }
            setTextColor(0xFF000000.toInt())
            gravity = android.view.Gravity.CENTER
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(act.getColor(R.color.kick_green)); cornerRadius = act.dp(16).toFloat()
            }
            setPadding(act.dp(14), act.dp(7), act.dp(14), act.dp(7))
            visibility = View.GONE
            (panel as android.view.ViewGroup).addView(this, android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                setMargins(0, act.dp(6), 0, act.dp(10))
            })
        }
    }
    private val pausedOutline by lazy {
        android.graphics.drawable.GradientDrawable().apply { setStroke(act.dp(2), act.getColor(R.color.kick_green)) }
    }

    /** ▲▼ move through earlier messages; OK, Back or ◀▶ go back to the newest. */
    fun startScrollBack(): Boolean {
        if (!shown || adapter.itemCount == 0) return false
        paused = true
        newWhilePaused = 0
        adapter.maxMessages = ChatAdapter.MAX_PAUSED
        act.controls.hide()
        panel.setVisible(true)
        panel.foreground = pausedOutline
        updatePill()
        pill.setVisible(true)
        list.smoothScrollBy(0, -list.height / 3)
        return true
    }

    fun stopScrollBack() {
        if (!paused) return
        paused = false
        panel.foreground = null
        pill.setVisible(false)
        adapter.maxMessages = ChatAdapter.MAX_MESSAGES
        list.scrollToPosition((adapter.itemCount - 1).coerceAtLeast(0))
        if (!layout.beside && act.controls.up) panel.setVisible(false)
    }

    private fun updatePill() {
        val back = act.getString(R.string.chat_back_to_newest)
        pill.text = if (newWhilePaused > 0) "$back  •  ${act.resources.getQuantityString(R.plurals.chat_new_messages, newWhilePaused, newWhilePaused)}" else back
    }

    /** Keys while chat is paused. */
    fun onScrollKey(event: android.view.KeyEvent): Boolean {
        if (event.action != android.view.KeyEvent.ACTION_DOWN) return true
        val step = list.height / 3
        when (event.keyCode) {
            android.view.KeyEvent.KEYCODE_DPAD_UP -> list.smoothScrollBy(0, -step)
            android.view.KeyEvent.KEYCODE_DPAD_DOWN ->
                if (list.canScrollVertically(1)) list.smoothScrollBy(0, step) else stopScrollBack()
            else -> stopScrollBack()
        }
        return true
    }

    // endregion

    /**
     * Queues [m] for chat. Busy chat would otherwise insert and scroll once per message; instead
     * whatever arrives within [FLUSH_MS] goes in together, with one scroll.
     */
    private fun add(m: ChatMessage) {
        if (!m.isSystem && m.id.isNotEmpty() && adapter.contains(m.id)) return
        incoming.add(m)
        if (act.mode != PlayerActivity.Mode.VOD) PhoneChat.record(m)
        if (!flushPosted) {
            flushPosted = true
            act.ui.postDelayed(flushRunnable, FLUSH_MS)
        }
    }

    private fun flush() {
        flushPosted = false
        if (incoming.isEmpty()) return
        // In a fast chat the slide-ins overlap and rows land on top of each other: only animate
        // a lone message arriving after a quiet spell.
        val now = android.os.SystemClock.uptimeMillis()
        val busy = incoming.size > 1 || now - lastAddAt < 400
        lastAddAt = now
        val wantAnimator = if (busy) null else slideIn
        if (list.itemAnimator !== wantAnimator) list.itemAnimator = wantAnimator
        if (paused) {
            newWhilePaused += incoming.count { !it.isSystem }
            updatePill()
            // Keep what's being read in place: no slide-ins, no scrolling.
            list.itemAnimator = null
        }
        adapter.addAll(ArrayList(incoming))
        incoming.clear()
        if (panel.visibility == View.VISIBLE && !paused) list.scrollToPosition(adapter.itemCount - 1)
    }

    /** Where chat sits for this channel (its own saved layout, or the default). */
    var layout = com.diriktv.sidekick.data.ChatLayout()

    /** How far in from the edge chat reaches when it's over the video in the clock's corner, or 0. */
    val cornerTaken: Int
        get() {
            if (!shown || layout.beside) return 0
            val lp = panel.layoutParams as FrameLayout.LayoutParams
            val across = (panel.parent as View).width
            val besideIt = across - lp.marginStart - lp.width
            return if (lp.topMargin < act.dp(80) && besideIt < act.dp(140)) across - lp.marginStart else 0
        }

    /** With overlay chat, the panel steps aside while the controls are up. */
    fun onControlsShown() {
        stopScrollBack()
        if (!layout.beside) panel.setVisible(false)
    }

    fun onControlsHidden() {
        panel.setVisible(shown)
    }

    /**
     * Places chat per [layout]: beside the video on either side (the video moves over to make
     * room), or floating over it at any height and position. With [animate], chat slides in from
     * its side while the video eases over (and the reverse when closing).
     */
    fun applyLayout(animate: Boolean = false) {
        val l = layout
        val show = shown
        // Back from picture-in-picture, the setting may have been changed in Settings meanwhile.
        if (show) refreshDeleted()
        val beside = l.beside
        val panelVisible = show && (beside || !act.controls.up)
        panel.setBackgroundColor(if (beside) act.getColor(R.color.chat_bg) else (l.backing * 255 / 100 shl 24))
        adapter.textShadow = !beside && l.backing < 50
        // The layout may have its own text size: smaller fits more chat in a small box.
        val textSize = if (l.textSize > 0) l.textSize else prefs.chatTextSize
        if (adapter.textSizeSp != textSize) setTextSize(textSize)
        // A small see-through chat over the video looks like a streamer's overlay: no title bar.
        act.findViewById<View>(R.id.chatHeader).setVisible(beside || l.backing >= 50)
        act.controls.btnChat.isActivated = show
        if (show) list.scrollToPosition((adapter.itemCount - 1).coerceAtLeast(0))
        // Chat just came on screen with a stale poll: check now rather than at the next tick.
        if (show && liveChannel != null && System.currentTimeMillis() - lastPollCheck >= POLL_CHECK_MS) checkPolls()
        act.controls.setCompact(show && beside)

        val chatWidth = act.dp(l.width)
        val parentW = (panel.parent as View).width
        val parentH = (panel.parent as View).height
        if (!beside && parentH == 0) panel.post { applyLayout() } // sized once the screen is laid out
        val plp = panel.layoutParams as FrameLayout.LayoutParams
        val h = if (beside || parentH == 0) FrameLayout.LayoutParams.MATCH_PARENT else parentH * l.height / 100
        val top = if (beside || parentH == 0) 0 else (parentH - h) * l.top / 100
        // Over the video it can sit anywhere: placed from the left by its share of the free width.
        val free = !beside && parentW > 0
        val start = if (free) ((parentW - chatWidth).coerceAtLeast(0) * l.x / 100) else 0
        val gravity = (if (free || l.left) android.view.Gravity.START else android.view.Gravity.END) or android.view.Gravity.TOP
        if (plp.width != chatWidth || plp.height != h || plp.gravity != gravity || plp.topMargin != top || plp.marginStart != start) {
            plp.width = chatWidth; plp.height = h; plp.gravity = gravity; plp.topMargin = top; plp.marginStart = start
            panel.layoutParams = plp
        }

        val lp = stage.layoutParams as FrameLayout.LayoutParams
        val targetStart = if (show && beside && l.left) chatWidth else 0
        val targetEnd = if (show && beside && !l.left) chatWidth else 0
        animator?.cancel()
        if (!animate) {
            panel.setVisible(panelVisible)
            panel.translationX = 0f
            panel.alpha = 1f
            lp.marginStart = targetStart
            lp.marginEnd = targetEnd
            stage.layoutParams = lp
            return
        }
        val fromLeft = if (beside) l.left else l.x < 50
        val away = (if (fromLeft) -1 else 1) * chatWidth.toFloat()
        val startStart = lp.marginStart
        val startEnd = lp.marginEnd
        val startShift = if (panel.visibility == View.VISIBLE) panel.translationX else away
        val endShift = if (panelVisible) 0f else away
        panel.visibility = View.VISIBLE
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 280
            interpolator = android.view.animation.DecelerateInterpolator(1.6f)
            addUpdateListener {
                val f = it.animatedValue as Float
                panel.translationX = startShift + (endShift - startShift) * f
                panel.alpha = if (beside) 1f else 1f - kotlin.math.abs(panel.translationX / away)
                lp.marginStart = (startStart + (targetStart - startStart) * f).toInt()
                lp.marginEnd = (startEnd + (targetEnd - startEnd) * f).toInt()
                stage.layoutParams = lp
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!panelVisible) panel.visibility = View.GONE
                    panel.translationX = 0f
                    panel.alpha = 1f
                }
            })
            start()
        }
    }
}

/** One answer of a poll: a bar filled to its share, with the answer and the percentage on top. */
@android.annotation.SuppressLint("ViewConstructor") // only ever built in code, never from XML
private class PollBar(context: android.content.Context, private val label: String, private var share: Float, private var highlight: Boolean) :
    View(context) {
    private var animator: android.animation.ValueAnimator? = null

    /** New results: the bar slides to its new share. */
    fun update(newShare: Float, newHighlight: Boolean) {
        highlight = newHighlight
        fill.color = if (highlight) context.getColor(R.color.kick_green) else 0x66FFFFFF
        if (newShare == share) return invalidate()
        animator?.cancel()
        animator = android.animation.ValueAnimator.ofFloat(share, newShare).apply {
            duration = 500
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener {
                share = it.animatedValue as Float
                pct = com.diriktv.sidekick.ui.Fmt.percent((share * 100).toInt())
                invalidate()
            }
            start()
        }
    }

    private val track = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = 0x33FFFFFF }
    private val fill = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = if (highlight) context.getColor(R.color.kick_green) else 0x66FFFFFF
    }
    private val text = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        textSize = context.dp(12).toFloat()
        typeface = com.diriktv.sidekick.ui.AppFonts.get(context, com.diriktv.sidekick.ui.AppFonts.Weight.MEDIUM)
    }
    private val rect = android.graphics.RectF()
    private var pct = com.diriktv.sidekick.ui.Fmt.percent((share * 100).toInt())
    private var shown: CharSequence = label
    private var shownFor = -1f

    override fun onDraw(canvas: android.graphics.Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = h / 2
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, r, r, track)
        rect.set(0f, 0f, (w * share).coerceAtLeast(h), h)
        canvas.drawRoundRect(rect, r, r, fill)
        val y = h / 2 - (text.ascent() + text.descent()) / 2
        text.color = if (highlight && share > 0.6f) 0xFF000000.toInt() else 0xFFF2F2F2.toInt()
        val pctW = text.measureText(pct)
        val room = w - pctW - context.dp(26)
        // Shortened once per width, not on every frame.
        if (room != shownFor) {
            shown = android.text.TextUtils.ellipsize(label, android.text.TextPaint(text), room, android.text.TextUtils.TruncateAt.END)
            shownFor = room
        }
        canvas.drawText(shown, 0, shown.length, context.dp(10).toFloat(), y, text)
        canvas.drawText(pct, w - pctW - context.dp(10), y, text)
    }
}
