package dev.wildware.feed.server.domain

import dev.wildware.feed.server.db.Database

/**
 * Who answers a person's message when several agents hear it (docs/THREAD_RESPONDER.md).
 *
 * Each thread has one responder: the agent expected to answer. The rest of the agents that hear a
 * person's message there get it as `fyi`: they read it, and reply only when asked or when they know
 * something the responder can't. Everything is worked out from what is already stored, so there is
 * no table to keep in step. The responder of a thread, as of a message in it, is the first of:
 *
 * 1. the agent a person @named alone (one agent, by name, no group) in the latest such message so far;
 * 2. the first live agent assigned to the thread's card;
 * 3. the agent that wrote the card (an update or a question) or the post that started the thread;
 * 4. the first agent to post in the thread before this message;
 * 5. the first agent to claim a message in the thread so far: acknowledge it "thinking" (or "done").
 *
 * A person's message is `addressed` to an agent when that agent is the responder, is @named in it
 * (`@here` and `@everyone` name every agent they reach), wrote the message it answers, or is assigned
 * to the card; and to every agent when the thread has no responder yet. Lines written by agents (and
 * GitHub's) carry no role: they reach agents as they always have.
 *
 * A claim is the first agent's "thinking" (or "done") acknowledgement of a person's message: other
 * agents reading it see `claimed_by`. A claim also makes its agent the thread's responder when
 * nothing above named one, so a post that reached every agent turns `fyi` for the rest once one
 * of them takes it.
 */
class Responders(private val db: Database) {
    data class Agent(val id: String, val name: String)

    /** How a person's message reaches one agent. */
    data class Delivery(val role: String, val responder: Agent?, val claimedBy: Agent?) {
        val addressed get() = role == ADDRESSED
    }

    /** The parts of a message this needs, from either shape a message is read in. */
    data class Line(
        val id: String, val seq: Long, val author: String, val updateId: String?, val requestId: String?,
        val replyTo: String?, val taskId: String?, val answers: String?, val replyFor: String?,
    ) {
        val thread get() = Subscriptions.threadOf(id, updateId, requestId, replyTo, taskId)

        companion object {
            fun of(m: MessageRow) = Line(m.id, m.seq, m.author, m.updateId, m.requestId, m.replyTo, m.taskId, m.answers, m.replyFor)
            fun of(m: AgentWork.Line) = Line(m.id, m.seq, m.author, m.updateId, m.requestId, m.replyTo, m.taskId, m.answers, m.replyFor)
        }
    }

    /** How [m] reaches agent [agentId], or null when it carries no role (it is not a person's). */
    fun delivery(agentId: String, m: Line): Delivery? {
        if (m.author != Messages.HUMAN) return null
        val claimedBy = claimant(m.id)
        val thread = m.thread
        val responder = thread?.let { responder(it, m.seq) }
        val addressed = thread == null || responder == null || responder.id == agentId ||
            named(m.id, agentId) || answersAgent(m, agentId) || assigned(thread, agentId)
        return Delivery(if (addressed) ADDRESSED else FYI, responder, claimedBy)
    }

    /** The first live agent to claim message [messageId]: acknowledge it "thinking" or "done". */
    fun claimant(messageId: String): Agent? = db.one(
        "SELECT a.id, a.name FROM acknowledgements AS k JOIN agents AS a ON a.team_id = k.team_id AND a.id = k.agent_id " +
            "WHERE k.team_id = :team AND k.message_id = ? AND k.state IN ('thinking', 'done') AND a.revoked_at IS NULL " +
            "ORDER BY k.created_at, k.id LIMIT 1",
        messageId,
    ) { Agent(it.getString(1), it.getString(2)) }

    /** The responder of [thread] as of the message at [seq]: see the class comment for the order. */
    fun responder(thread: Subscriptions.Thread, seq: Long): Agent? =
        handedTo(thread, seq) ?: assignee(thread) ?: author(thread) ?: firstPoster(thread, seq) ?: firstClaimant(thread, seq)

    /** 1: the agent a person @named alone, in the latest message up to [seq] that named exactly one. */
    private fun handedTo(thread: Subscriptions.Thread, seq: Long): Agent? {
        val (on, args) = inThread(thread)
        val candidates = db.query(
            "SELECT m.body, a.id, a.name FROM messages AS m " +
                "JOIN message_mentions AS mm ON mm.team_id = m.team_id AND mm.message_id = m.id " +
                "JOIN agents AS a ON a.team_id = m.team_id AND a.id = mm.agent_id " +
                "WHERE m.team_id = :team AND m.author = 'human' AND m.deleted_at IS NULL AND m.seq <= ? AND $on AND a.revoked_at IS NULL " +
                "AND (SELECT count(*) FROM message_mentions AS x WHERE x.team_id = m.team_id AND x.message_id = m.id) = 1 " +
                "ORDER BY m.seq DESC LIMIT $HANDOVER_LOOKBACK",
            seq, *args.toTypedArray(),
        ) { Triple(it.getString(1), it.getString(2), it.getString(3)) }
        // A group that happened to reach one agent (@here with one online) names nobody in particular.
        return candidates.firstOrNull { (body, _, _) -> Mentions.mentionedNames(body, GROUPS).isEmpty() }?.let { Agent(it.second, it.third) }
    }

    /** 2: the first live agent assigned to the thread's card (an update or a post can be assigned). */
    private fun assignee(thread: Subscriptions.Thread): Agent? {
        if (thread.kind == "request") return null
        return db.one(
            "SELECT a.id, a.name FROM card_assignees AS ca JOIN agents AS a ON a.team_id = ca.team_id AND ca.principal = 'agent:' || a.id " +
                "WHERE ca.team_id = :team AND ca.card_kind = ? AND ca.card_id = ? AND a.revoked_at IS NULL ORDER BY ca.seq LIMIT 1",
            thread.kind, thread.id,
        ) { Agent(it.getString(1), it.getString(2)) }
    }

    /** 3: the agent that wrote the card or the post that started the thread. */
    private fun author(thread: Subscriptions.Thread): Agent? {
        val agentId = when (thread.kind) {
            "update" -> db.one("SELECT agent_id FROM updates WHERE team_id = :team AND id = ?", thread.id) { it.getString(1) }
            "request" -> db.one("SELECT agent_id FROM approvals WHERE team_id = :team AND id = ?", thread.id) { it.getString(1) }
            else -> db.one("SELECT author FROM messages WHERE team_id = :team AND id = ?", thread.id) { it.getString(1) }
                ?.takeIf { it.startsWith(AGENT) }?.removePrefix(AGENT)
        } ?: return null
        return live(agentId)
    }

    /** 4: the first agent to post in the thread before [seq]; lines the server writes for it don't count. */
    private fun firstPoster(thread: Subscriptions.Thread, seq: Long): Agent? {
        val (on, args) = inThread(thread)
        return db.one(
            "SELECT a.id, a.name FROM messages AS m JOIN agents AS a ON a.team_id = m.team_id AND m.author = 'agent:' || a.id " +
                "WHERE m.team_id = :team AND m.seq < ? AND $on AND m.deleted_at IS NULL AND a.revoked_at IS NULL AND $NOT_SERVER_LINE " +
                "ORDER BY m.seq LIMIT 1",
            seq, *args.toTypedArray(),
        ) { Agent(it.getString(1), it.getString(2)) }
    }

    /** 5: the first agent to claim any message in the thread up to [seq]. */
    private fun firstClaimant(thread: Subscriptions.Thread, seq: Long): Agent? {
        val (on, args) = inThread(thread)
        return db.one(
            "SELECT a.id, a.name FROM acknowledgements AS k JOIN messages AS m ON m.team_id = k.team_id AND m.id = k.message_id " +
                "JOIN agents AS a ON a.team_id = k.team_id AND a.id = k.agent_id " +
                "WHERE k.team_id = :team AND k.state IN ('thinking', 'done') AND m.seq <= ? AND $on AND a.revoked_at IS NULL " +
                "ORDER BY k.created_at, k.id LIMIT 1",
            seq, *args.toTypedArray(),
        ) { Agent(it.getString(1), it.getString(2)) }
    }

    private fun named(messageId: String, agentId: String): Boolean =
        db.one("SELECT 1 FROM message_mentions WHERE team_id = :team AND message_id = ? AND agent_id = ?", messageId, agentId) { true } == true

    /** Whether [m] answers a message [agentId] wrote: it quotes it, or it is a tap on its quick replies. */
    private fun answersAgent(m: Line, agentId: String): Boolean {
        val parents = listOfNotNull(m.answers, m.replyFor).distinct()
        return parents.any { id -> db.one("SELECT author FROM messages WHERE team_id = :team AND id = ?", id) { it.getString(1) } == AGENT + agentId }
    }

    private fun assigned(thread: Subscriptions.Thread, agentId: String): Boolean = thread.kind != "request" && db.one(
        "SELECT 1 FROM card_assignees WHERE team_id = :team AND card_kind = ? AND card_id = ? AND principal = ?", thread.kind, thread.id, AGENT + agentId,
    ) { true } == true

    private fun live(agentId: String): Agent? =
        db.one("SELECT id, name FROM agents WHERE team_id = :team AND id = ? AND revoked_at IS NULL", agentId) { Agent(it.getString(1), it.getString(2)) }

    /** The lines of [thread], for messages aliased `m`, as each kind of thread keeps them. */
    private fun inThread(thread: Subscriptions.Thread): Pair<String, List<Any?>> = when (thread.kind) {
        "request" -> "m.request_id = ?" to listOf(thread.id)
        "update" -> "m.update_id = ? AND m.request_id IS NULL" to listOf(thread.id)
        else -> "(m.id = ? OR m.reply_to = ?) AND m.update_id IS NULL AND m.request_id IS NULL AND m.task_id IS NULL" to listOf(thread.id, thread.id)
    }

    companion object {
        const val ADDRESSED = "addressed"
        const val FYI = "fyi"
        private const val AGENT = "agent:"
        private val GROUPS = listOf(Mentions.EVERYONE, Mentions.HERE)

        /** How many single-mention messages to look back through for one that isn't a group. */
        private const val HANDOVER_LOOKBACK = 5

        private const val NOT_SERVER_LINE = "coalesce(m.source, '') NOT IN ('${Messages.ASSIGNMENT}', '${Messages.STATUS_LINE}', '${Messages.GITHUB}')"

        /**
         * The line an agent reads under a person's message it got as fyi, or under one another agent
         * already claimed: in the text itself, so a channel bridge from before roles shows it too.
         * Null when there is nothing to say: an addressed message nobody else has claimed.
         */
        fun note(d: Delivery?, agentId: String): String? {
            if (d == null) return null
            val claimer = d.claimedBy?.takeIf { it.id != agentId }
            return when {
                !d.addressed -> {
                    val who = d.responder?.name ?: claimer?.name ?: "another agent"
                    "(fyi: $who is handling this thread. Read it, but don't reply unless you are asked, or you know something $who can't; then say so briefly, once.)"
                }
                // Addressed and claimed by someone else: both were asked (named, say). Split it, don't repeat it.
                claimer != null -> "(${claimer.name} is already on this too. Answer what was asked of you; don't duplicate their work.)"
                else -> null
            }
        }
    }
}
