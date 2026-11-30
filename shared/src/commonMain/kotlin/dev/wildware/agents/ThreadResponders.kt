package dev.wildware.agents

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/*
 * Who handles each thread (docs/THREAD_RESPONDER.md): the one agent expected to answer it, and the
 * other agents taking part. The server works it out; the app only shows it.
 */

/** Who answers the thread [card] starts. [agentId] is null when no agent does yet. */
@Serializable
data class ResponderView(
    val card: CardRef,
    val agentId: String? = null,
    val agentName: String? = null,
    /** The other agents taking part (replied or follow it), first to join first. */
    val others: List<ResponderOther> = emptyList(),
)

/** Another agent taking part in a thread. */
@Serializable
data class ResponderOther(val agentId: String, val agentName: String? = null)

/**
 * Every thread's responder the open reads and the stream have said, by card. Each read is stamped
 * with the stream's seq it is good to, and so is each `thread.responder` event: the newest wins, so
 * a slow read can't undo an event that came after it, nor an event a read that came after it.
 */
internal class ThreadResponders {
    private class Held(val seq: Long, val view: ResponderView)

    /** Swapped whole on each change, never changed in place. */
    private var held: Map<CardRef, Held> = emptyMap()

    /** [card]'s responder as last said, or null when no read has covered it. */
    fun on(card: CardRef): ResponderView? = held[card]?.view

    /** A read good to [seq] said these. True when anything changed. */
    fun merge(seq: Long, views: List<ResponderView>?): Boolean {
        if (views.isNullOrEmpty()) return false
        var changed = false
        val next = HashMap(held)
        for (v in views) {
            val was = next[v.card]
            if (was != null && was.seq > seq) continue
            if (was?.view != v) changed = true
            next[v.card] = Held(seq, v)
        }
        held = next
        return changed
    }

    /**
     * A `thread.responder` event: [card][ResponderView.card] is now answered by `agentId`. The one
     * who answered before joins the others; the new one leaves them. Its name comes from the
     * directory, as the event carries ids only. True when it changed what is held.
     */
    fun receive(event: StreamEvent): Boolean {
        if (event.type == StreamEvent.Resync) {
            // Every reader reads again, and a restarted server counts its seq from the start: let them win.
            held = held.mapValues { (_, h) -> Held(Long.MIN_VALUE, h.view) }
            return false
        }
        if (event.type != EventType) return false
        val payload = event.payload ?: return false
        val card = payload["card"] as? JsonObject ?: return false
        val ref = CardRef(card.string("kind") ?: return false, card.string("id") ?: return false)
        val was = held[ref]
        if (was != null && was.seq > event.seq) return false
        val now = payload.string("agentId")
        val before = payload.string("previousAgentId") ?: was?.view?.agentId
        val others = (was?.view?.others.orEmpty() + listOfNotNull(before?.let { ResponderOther(it, was?.view?.agentName?.takeIf { _ -> was.view.agentId == before }) }))
            .filter { it.agentId != now }.distinctBy { it.agentId }
        val view = ResponderView(ref, now, null, others)
        held = held + (ref to Held(event.seq, view))
        return was?.view != view
    }

    companion object {
        const val EventType = "thread.responder"
    }
}
