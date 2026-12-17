package dev.wildware.feed.server.domain

import dev.wildware.feed.server.domain.Rows.str
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `thread.responder`: the agent answering a thread changed (docs/THREAD_RESPONDER.md), so open apps
 * redraw the card's chip and the thread's header at once. Like every event it carries ids, not words.
 *
 * Only the writes that can change it look: a person's line naming agents (a handover), an assignment,
 * an agent's line in a thread nothing named an agent for yet (first to reply), and a claim in one
 * that had none. Each works out the responder before and after, and says so only when they differ.
 */
internal class ResponderEvents(private val feed: Feed) {
    private val responders get() = Responders(feed.db)

    /** After [message] is stored: a person's @mentions may hand the thread over; an agent's line may be its first reply. */
    fun afterPost(message: MessageRow, mentioned: List<String>) {
        val source = message.json.str("source")
        if (source in Messages.SYSTEM_SOURCES) return
        val thread = Subscriptions.threadOf(message) ?: return
        // A handoff line is a hand-over, like a person's @mention.
        val human = message.author == Messages.HUMAN || source == Messages.HANDOFF
        if (human && mentioned.isEmpty()) return
        if (!human && !message.author.startsWith(AGENT)) return
        val before = responders.before(thread, message.seq)
        // An agent's line changes nothing when a hand-over, an assignee, the author or an earlier reply already decides.
        if (!human && before != null && before.rule <= 4) return
        val after = responders.upTo(thread, message.seq)
        publish(thread, message.projectId, before?.agent, after?.agent)
    }

    /** Before a change to a card's assignees: call [Watch.done] after it. */
    fun watch(thread: Subscriptions.Thread?, projectId: String?): Watch = Watch(thread, projectId, thread?.let { responders.now(it) }?.agent)

    inner class Watch(private val thread: Subscriptions.Thread?, private val projectId: String?, private val before: Responders.Agent?) {
        fun done() {
            val t = thread ?: return
            publish(t, projectId, before, responders.now(t)?.agent)
        }
    }

    /** Around an agent's "thinking" or "done" on [message]: a first claim decides a thread nothing else did. */
    fun <T> aroundClaim(message: MessageRow?, write: () -> T): T {
        val thread = message?.let(Subscriptions::threadOf) ?: return write()
        val before = responders.now(thread)
        if (before != null && before.rule <= 4) return write()
        val result = write()
        publish(thread, message.projectId, before?.agent, responders.now(thread)?.agent)
        return result
    }

    private fun publish(thread: Subscriptions.Thread, projectId: String?, before: Responders.Agent?, after: Responders.Agent?) {
        if (before?.id == after?.id) return
        feed.publish(EVENT, buildJsonObject {
            put("card", buildJsonObject {
                put("kind", thread.kind)
                put("id", thread.id)
            })
            put("projectId", projectId?.let(::JsonPrimitive) ?: JsonNull)
            put("agentId", after?.id?.let(::JsonPrimitive) ?: JsonNull)
            put("previousAgentId", before?.id?.let(::JsonPrimitive) ?: JsonNull)
        })
    }

    companion object {
        const val EVENT = "thread.responder"
        private const val AGENT = "agent:"
    }
}
