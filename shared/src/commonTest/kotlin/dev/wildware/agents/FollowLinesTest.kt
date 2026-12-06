package dev.wildware.agents

import kotlin.test.Test
import kotlin.test.assertEquals

/** A follow line (docs/THREAD_FOLLOWERS.md) is not a reply: it moves no card up the feed and is never new. */
class FollowLinesTest {
    private fun line(id: String, at: Long, source: String? = null, author: String = "agent:a1", updateId: String? = "u1") =
        MessageView(id = id, author = author, body = id, createdAt = at, updateId = updateId, source = source)

    @Test
    fun aFollowLineDoesNotBumpACardsActivity() {
        val replies = listOf(line("m1", 200), line("m2", 900, source = "follow"))
        assertEquals(200, lastActivityAt(100, replies, null))
        assertEquals(100, lastActivityAt(100, listOf(line("m2", 900, source = "follow")), null))
    }

    @Test
    fun aFollowLineIsNeverUnread() {
        val marks = ReadMarks()
        marks.seed("u1", listOf(line("m1", 100)))
        val comments = listOf(line("m1", 100), line("m2", 200, source = "follow"), line("m3", 300))
        assertEquals(1, marks.unread("u1", comments))
        // Marking unread looks only at real lines: a card with only follow lines has nothing to mark.
        marks.markRead("u1", comments)
        marks.markUnread("u1", listOf(line("m2", 900, source = "follow")))
        assertEquals(0, marks.unread("u1", comments))
    }
}
