package com.diriktv.sidekick.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeldChatTest {
    private fun message(id: String, at: Long, by: String = "someone") =
        ChatMessage(id = id, username = by, color = null, content = "hi", badges = emptyList(), receivedAt = at)

    private fun HeldChat.ids(upTo: Long = Long.MAX_VALUE) = release(upTo).map { it.id }

    @Test
    fun messagesComeOutOnceTheirTimeHasCome() {
        val held = HeldChat()
        held.add(message("a", 1_000))
        held.add(message("b", 2_000))
        held.add(message("c", 3_000))
        assertEquals(emptyList<String>(), held.ids(upTo = 999))
        assertEquals(listOf("a", "b"), held.ids(upTo = 2_000))
        assertFalse(held.contains("a"))
        assertTrue(held.contains("c"))
        assertEquals(listOf("c"), held.ids())
        assertTrue(held.isEmpty)
    }

    @Test
    fun lateMessagesGoWhereTheyBelong() {
        val held = HeldChat()
        held.add(message("b", 2_000))
        held.add(message("d", 4_000))
        held.add(message("a", 1_000))
        held.add(message("c", 2_000))
        assertEquals(listOf("a", "b", "c", "d"), held.ids())
    }

    @Test
    fun removedMessagesNeverComeOutAsIfNothingHappened() {
        val held = HeldChat()
        held.add(message("a", 1_000))
        held.add(message("b", 2_000, by = "spammer"))
        held.moderate(keep = false) { it.username == "spammer" }
        assertEquals(listOf("a"), held.ids())
    }

    @Test
    fun removedMessagesAreMarkedWhenTheyStayVisible() {
        val held = HeldChat()
        held.add(message("a", 1_000))
        held.add(message("b", 2_000, by = "spammer"))
        held.moderate(keep = true) { it.username == "spammer" }
        assertEquals(listOf(false, true), held.release(Long.MAX_VALUE).map { it.deleted })
    }
}
