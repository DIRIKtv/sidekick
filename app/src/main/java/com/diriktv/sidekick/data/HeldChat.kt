package com.diriktv.sidekick.data

/**
 * Chat messages waiting for the picture to catch up with them (Settings → Chat → Chat delay),
 * oldest first. What moderators remove meanwhile is removed (or marked) here too, so it never
 * shows up as if nothing had happened to it.
 */
class HeldChat {
    companion object {
        /** Two minutes of a very busy chat. */
        private const val MAX = 4_000
    }

    private val waiting = ArrayDeque<ChatMessage>()

    val isEmpty get() = waiting.isEmpty()

    /** Puts [m] in by its time: earlier messages can turn up after later ones. */
    fun add(m: ChatMessage) {
        var i = waiting.size
        while (i > 0 && waiting[i - 1].receivedAt > m.receivedAt) i--
        waiting.add(i, m)
        if (waiting.size > MAX) waiting.removeFirst()
    }

    /** Takes out the messages from [upTo] or earlier. */
    fun release(upTo: Long): List<ChatMessage> {
        val due = ArrayList<ChatMessage>()
        while (true) {
            val next = waiting.firstOrNull() ?: break
            if (next.receivedAt > upTo) break
            due += waiting.removeFirst()
        }
        return due
    }

    fun contains(id: String) = waiting.any { it.id == id }

    fun moderate(keep: Boolean, by: Removal = Removal.MODERATOR, which: (ChatMessage) -> Boolean) = waiting.moderate(keep, by, which)

    fun removeAll(which: (ChatMessage) -> Boolean) {
        waiting.removeAll(which)
    }

    fun clear() = waiting.clear()
}
