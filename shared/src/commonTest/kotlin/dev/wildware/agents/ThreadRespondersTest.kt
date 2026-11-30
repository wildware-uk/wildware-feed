package dev.wildware.agents

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Who answers each thread (docs/THREAD_RESPONDER.md), as reads and `thread.responder` events say it: the newest wins. */
class ThreadRespondersTest {
    private val card = CardRef(CardKinds.Update, "u1")

    private fun read(agent: String?, vararg others: String) = ResponderView(card, agent, agent?.replaceFirstChar { it.uppercase() }, others.map { ResponderOther(it) })

    private fun event(seq: Long, agent: String?, previous: String?) = StreamEvent(
        ThreadResponders.EventType, seq,
        buildJsonObject {
            put("card", buildJsonObject { put("kind", "update"); put("id", "u1") })
            put("projectId", "p1")
            put("agentId", agent?.let(::JsonPrimitive) ?: JsonNull)
            put("previousAgentId", previous?.let(::JsonPrimitive) ?: JsonNull)
        },
    )

    @Test
    fun aReadSaysWhoAnswersAndANewerReadReplacesIt() {
        val held = ThreadResponders()
        assertNull(held.on(card))
        assertTrue(held.merge(5, listOf(read("rover", "scout"))))
        assertEquals("rover", held.on(card)?.agentId)
        assertFalse(held.merge(6, listOf(read("rover", "scout"))), "the same answer again changes nothing")
        assertTrue(held.merge(7, listOf(read("scout"))))
        assertEquals("scout", held.on(card)?.agentId)
    }

    @Test
    fun anEventHandsItOverAndTheOneBeforeJoinsTheOthers() {
        val held = ThreadResponders()
        held.merge(5, listOf(read("rover", "scout")))
        assertTrue(held.receive(event(6, "scout", "rover")))
        val now = held.on(card)!!
        assertEquals("scout", now.agentId)
        assertEquals(listOf("rover"), now.others.map { it.agentId })
        assertEquals("Rover", now.others.single().agentName)
    }

    @Test
    fun aSlowReadNeverUndoesANewerEventNorAnOldEventANewerRead() {
        val held = ThreadResponders()
        held.receive(event(9, "scout", "rover"))
        // A read that set off before the hand-over lands after it.
        assertFalse(held.merge(8, listOf(read("rover"))))
        assertEquals("scout", held.on(card)?.agentId)
        // A read after it is newer than the event.
        held.merge(12, listOf(read("pixel")))
        assertFalse(held.receive(event(10, "scout", "rover")))
        assertEquals("pixel", held.on(card)?.agentId)
    }

    @Test
    fun afterAResyncTheNextReadWinsWhateverItsSeq() {
        val held = ThreadResponders()
        held.merge(500, listOf(read("rover")))
        held.receive(StreamEvent(StreamEvent.Resync, 0, null))
        // A restarted server counts from the start again.
        assertTrue(held.merge(3, listOf(read("scout"))))
        assertEquals("scout", held.on(card)?.agentId)
    }

    @Test
    fun aThreadNoAgentAnswersAnyMoreHasNone() {
        val held = ThreadResponders()
        held.merge(5, listOf(read("rover")))
        held.receive(event(6, null, "rover"))
        assertNull(held.on(card)?.agentId)
        assertEquals(listOf("rover"), held.on(card)?.others?.map { it.agentId })
    }
}
