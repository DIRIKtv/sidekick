package com.diriktv.sidekick.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DeletionsTest {
    private fun msg(id: String, user: String = "ann", at: Long = 1_000) =
        ChatMessage(id, user, null, "text of $id", emptyList(), receivedAt = at)

    @Test
    fun deletionNamesItsMessage() {
        assertEquals("m1" to Removal.MODERATOR, parseDeletion(JSONObject(
            """{"id":"e1","message":{"id":"m1"},"aiModerated":false,"violatedRules":[]}""")))
        assertEquals("m1" to Removal.AI, parseDeletion(JSONObject("""{"id":"e1","message":{"id":"m1"},"aiModerated":true}""")))
        assertEquals("m1" to Removal.MODERATOR, parseDeletion(JSONObject("""{"message":{"id":"m1"}}""")))
        // The event's own id isn't a message's.
        assertNull(parseDeletion(JSONObject("""{"id":"e1"}""")))
        assertNull(parseDeletion(JSONObject("""{"message":{}}""")))
    }

    @Test
    fun removedUnlessKept() {
        val queue = ArrayDeque(listOf(msg("a"), msg("b"), msg("c")))
        queue.moderate(keep = false) { it.id == "b" }
        assertEquals(listOf("a", "c"), queue.map { it.id })
        assertTrue(queue.none { it.deleted })
    }

    @Test
    fun keptInPlaceAndMarked() {
        val before = listOf(msg("a"), msg("b"), msg("c"))
        val queue = before.toMutableList()
        queue.moderate(keep = true) { it.id == "b" }
        assertEquals(listOf("a", "b", "c"), queue.map { it.id })
        assertEquals(listOf(false, true, false), queue.map { it.deleted })
        assertEquals("text of b", queue[1].content)
        // Chat keeps each message's finished text per object, so the marked one has to be another.
        assertNotSame(before[1], queue[1])
        assertSame(before[0], queue[0])
    }

    @Test
    fun aLaterBanKeepsWhoRemovedItFirst() {
        val list = mutableListOf(msg("a"), msg("b"))
        list.moderate(keep = true, by = Removal.AI) { it.id == "a" }
        list.moderate(keep = true) { it.username == "ann" }
        assertEquals(listOf(Removal.AI, Removal.MODERATOR), list.map { it.removal })
    }

    @Test
    fun recentMessagesRemovedMeanwhile() {
        val log = Deletions()
        log.deleted("b", Removal.MODERATOR)
        val recent = listOf(msg("a"), msg("b"), msg("c"))
        assertEquals(listOf("a", "c"), log.applyTo(recent, keep = false).map { it.id })
        assertEquals(listOf(false, true, false), log.applyTo(recent, keep = true).map { it.deleted })
        log.clear()
        assertEquals(recent, log.applyTo(recent, keep = false))
    }

    @Test
    fun aBanCoversOnlyWhatWasSaidBeforeIt() {
        val log = Deletions()
        log.banned("Ann", at = 5_000)
        val recent = listOf(msg("old", "ann", 4_000), msg("other", "bob", 4_000), msg("back", "ann", 6_000))
        assertEquals(listOf("other", "back"), log.applyTo(recent, keep = false).map { it.id })
        val kept = log.applyTo(recent, keep = true)
        assertTrue(kept[0].deleted)
        assertFalse(kept[1].deleted)
        assertFalse(kept[2].deleted)
    }

    @Test
    fun remembersOnlySoMany() {
        val log = Deletions()
        repeat(600) { log.deleted("m$it", Removal.MODERATOR) }
        assertEquals(listOf("m0"), log.applyTo(listOf(msg("m0"), msg("m599")), keep = false).map { it.id })
    }
}
