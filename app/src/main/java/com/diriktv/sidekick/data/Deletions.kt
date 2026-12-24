package com.diriktv.sidekick.data

import androidx.annotation.StringRes
import com.diriktv.sidekick.R
import org.json.JSONObject

/** Who took a message out, and what it's labelled with when deleted messages stay visible. */
enum class Removal(@StringRes val label: Int) {
    /** A person or a bot. */
    MODERATOR(R.string.chat_deleted),
    /** Kick's own AI moderation. */
    AI(R.string.chat_deleted_by_ai),
}

/** The message a MessageDeletedEvent removes and who did it, or null without a message id. */
fun parseDeletion(data: JSONObject): Pair<String, Removal>? {
    val id = data.optJSONObject("message")?.optStringOrNull("id") ?: return null
    return id to if (data.optBoolean("aiModerated")) Removal.AI else Removal.MODERATOR
}

/**
 * Applies a moderator's removal to the messages [which] picks: marked in place when [keep]
 * (Settings → Chat → Show deleted messages), removed otherwise. A marked message is a new object,
 * so nothing drawn or sent for the old one is reused.
 */
fun MutableList<ChatMessage>.moderate(keep: Boolean, by: Removal = Removal.MODERATOR, which: (ChatMessage) -> Boolean) {
    if (!keep) {
        removeAll { which(it) }
        return
    }
    for (i in indices) if (!this[i].deleted && which(this[i])) this[i] = this[i].copy(removal = by)
}

/**
 * Removals heard since joining a channel. Kick's list of recent messages is fetched separately
 * from the live events and doesn't say what was removed, so without this a message deleted while
 * the list was on its way, or missed in an outage, would show as if nothing had happened to it.
 */
class Deletions {
    companion object {
        private const val MAX = 500
    }

    private val ids = LinkedHashMap<String, Removal>()
    /** Who was banned or timed out (lowercase), and when: what they say afterwards is theirs to say. */
    private val bans = LinkedHashMap<String, Long>()

    fun deleted(id: String, by: Removal) {
        ids[id] = by
        trim(ids)
    }

    fun banned(username: String, at: Long = System.currentTimeMillis()) {
        bans[username.lowercase()] = at
        trim(bans)
    }

    private fun trim(map: LinkedHashMap<String, *>) {
        while (map.size > MAX) map.remove(map.keys.first())
    }

    /** [messages] with what was removed marked when [keep], or left out. */
    fun applyTo(messages: List<ChatMessage>, keep: Boolean): List<ChatMessage> = messages.mapNotNull { m ->
        val by = ids[m.id] ?: Removal.MODERATOR.takeIf { (bans[m.username.lowercase()] ?: 0L) >= m.receivedAt }
        when {
            by == null -> m
            keep -> m.copy(removal = by)
            else -> null
        }
    }

    fun clear() {
        ids.clear()
        bans.clear()
    }
}
