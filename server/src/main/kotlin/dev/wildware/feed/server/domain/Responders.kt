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
 * 1. the agent a person handed the thread to last: @named it alone (one agent, by name, no group), or
 *    assigned it (while it stays assigned), whichever came later;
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
    fun responder(thread: Subscriptions.Thread, seq: Long): Agent? = found(listOf(thread), Bounds.asOf(seq), others = false)[thread]?.agent

    /** Who is on a thread now: its responder, and the other agents taking part (repliers, then followers). */
    data class Taking(val responder: Agent?, val others: List<Agent>)

    /**
     * Who is on each of [threads] now, for the apps' reads: one query per rule and kind of thread,
     * however many threads, so a feed page costs the same for 3 cards as for 300.
     */
    fun taking(threads: Collection<Subscriptions.Thread>): Map<Subscriptions.Thread, Taking> {
        val distinct = threads.distinct()
        if (distinct.isEmpty()) return emptyMap()
        val others = HashMap<Subscriptions.Thread, List<Agent>>()
        val found = found(distinct, Bounds.NOW, others = true, othersOut = others)
        return distinct.associateWith { t ->
            val responder = found[t]?.agent
            Taking(responder, others[t].orEmpty().filter { it.id != responder?.id }.take(MAX_OTHERS))
        }
    }

    /** The responder of [thread] now, and which rule (1 to 5) named it; null when nothing does. */
    fun now(thread: Subscriptions.Thread): Found? = found(listOf(thread), Bounds.NOW, others = false)[thread]

    /** The responder of [thread] counting only messages before [seq]: as it was just before that message. */
    fun before(thread: Subscriptions.Thread, seq: Long): Found? = found(listOf(thread), Bounds(seq, seq, seq), others = false)[thread]

    /** The responder of [thread] counting the line at [seq] and everything before it, but no later line. */
    fun upTo(thread: Subscriptions.Thread, seq: Long): Found? = before(thread, if (seq == Long.MAX_VALUE) seq else seq + 1)

    /** Each of [threads]' responder as of now, in one pass; a thread nobody answers for is left out. */
    fun responders(threads: Collection<Subscriptions.Thread>): Map<Subscriptions.Thread, Found> =
        if (threads.isEmpty()) emptyMap() else found(threads.toList(), Bounds.NOW, others = false)

    /** Which of [threads] are cards [agentId] is assigned to. */
    fun assignedAmong(threads: Collection<Subscriptions.Thread>, agentId: String): Set<Subscriptions.Thread> {
        val out = HashSet<Subscriptions.Thread>()
        for ((kind, ofKind) in threads.filter { it.kind != "request" }.groupBy { it.kind }) {
            for (chunk in ofKind.map { it.id }.distinct().chunked(CHUNK)) {
                db.query(
                    "SELECT card_id FROM card_assignees WHERE team_id = :team AND card_kind = ? AND principal = ? AND card_id IN (${chunk.joinToString(", ") { "?" }})",
                    kind, AGENT + agentId, *chunk.toTypedArray(),
                ) { it.getString(1) }.forEach { out += Subscriptions.Thread(kind, it) }
            }
        }
        return out
    }

    /** A responder and the rule (1 to 5, as in the class comment) that named it. */
    data class Found(val agent: Agent, val rule: Int)

    /**
     * Exclusive upper bounds on message seq: [hand] for rule 1, [post] for rule 4, [claim] for rule 5.
     * As of a message, its own @mention and claims on it count, but it is not its own first reply.
     */
    data class Bounds(val hand: Long, val post: Long, val claim: Long) {
        companion object {
            val NOW = Bounds(Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE)
            fun asOf(seq: Long) = if (seq == Long.MAX_VALUE) NOW else Bounds(seq + 1, seq, seq + 1)
        }
    }

    /**
     * The rules, each run once for every thread still without an answer, one kind of thread at a time.
     * With [others], also who else takes part, into [othersOut].
     */
    private fun found(
        threads: List<Subscriptions.Thread>, bounds: Bounds, others: Boolean,
        othersOut: MutableMap<Subscriptions.Thread, List<Agent>> = HashMap(),
    ): Map<Subscriptions.Thread, Found> {
        val out = HashMap<Subscriptions.Thread, Found>()
        for ((kind, ofKind) in threads.groupBy { it.kind }) {
            for (chunk in ofKind.map { it.id }.distinct().chunked(CHUNK)) {
                val shape = Shape(kind, chunk)
                fun open() = chunk.filter { Subscriptions.Thread(kind, it) !in out }
                fun take(rule: Int, hits: Map<String, Agent>) = hits.forEach { (id, agent) ->
                    out.putIfAbsent(Subscriptions.Thread(kind, id), Found(agent, rule))
                }
                take(1, handedTo(shape, bounds.hand))
                open().takeIf { it.isNotEmpty() && kind != "request" }?.let { take(2, assignees(kind, it)) }
                open().takeIf { it.isNotEmpty() }?.let { take(3, authors(kind, it)) }
                if (others || open().isNotEmpty()) {
                    val posters = posters(shape, bounds.post)
                    take(4, posters.mapValues { it.value.first() })
                    if (others) {
                        val followers = followers(kind, chunk)
                        for (id in chunk) {
                            val all = (posters[id].orEmpty() + followers[id].orEmpty()).distinctBy { it.id }
                            if (all.isNotEmpty()) othersOut[Subscriptions.Thread(kind, id)] = all
                        }
                    }
                }
                open().takeIf { it.isNotEmpty() }?.let { take(5, firstClaimants(Shape(kind, it), bounds.claim)) }
            }
        }
        return out
    }

    /**
     * How to find the lines of threads of one [kind], for messages aliased `m`: [key] is the SQL for
     * the thread a line is in, [where] picks the lines of the threads in [ids].
     */
    private class Shape(val kind: String, val ids: List<String>) {
        private val marks = ids.joinToString(", ") { "?" }
        val key: String = when (kind) {
            "request" -> "m.request_id"
            "update" -> "m.update_id"
            else -> "coalesce(m.reply_to, m.id)"
        }
        val where: String = when (kind) {
            "request" -> "m.request_id IN ($marks)"
            "update" -> "m.update_id IN ($marks) AND m.request_id IS NULL"
            else -> "(m.id IN ($marks) OR m.reply_to IN ($marks)) AND m.update_id IS NULL AND m.request_id IS NULL AND m.task_id IS NULL"
        }
        val args: List<Any?> = if (kind == "request" || kind == "update") ids else ids + ids
    }

    /**
     * 1: the agent most recently handed the thread before [below]: @named alone by a person (among the
     * latest few lines that named exactly one agent, the newest that wasn't a group), or assigned by a
     * person, by the line that assigned it while it is still assigned.
     */
    private fun handedTo(shape: Shape, below: Long): Map<String, Agent> {
        val named = db.query(
            "SELECT ${shape.key}, m.seq, m.body, a.id, a.name, m.source FROM messages AS m " +
                "JOIN message_mentions AS mm ON mm.team_id = m.team_id AND mm.message_id = m.id " +
                "JOIN agents AS a ON a.team_id = m.team_id AND a.id = mm.agent_id " +
                "WHERE m.team_id = :team AND m.deleted_at IS NULL AND m.seq < ? AND ${shape.where} AND a.revoked_at IS NULL " +
                "AND ((m.author = 'human' AND coalesce(m.source, '') <> '${Messages.ASSIGNMENT}' " +
                "AND (SELECT count(*) FROM message_mentions AS x WHERE x.team_id = m.team_id AND x.message_id = m.id) = 1) " +
                // An agent's handoff line names its target first ("Handed to @name"), whatever its note mentions.
                "OR (m.source = '${Messages.HANDOFF}' AND substr(m.body, 1, length('Handed to @' || a.name) + 1) IN " +
                "('Handed to @' || a.name || '.', 'Handed to @' || a.name || ':'))) " +
                "ORDER BY m.seq DESC, length(a.name) DESC",
            below, *shape.args.toTypedArray(),
        ) { Hand(it.getString(1), it.getLong(2), it.getString(3), Agent(it.getString(4), it.getString(5)), it.getString(6) == Messages.HANDOFF) }
            .groupBy { it.thread }
            // A group that happened to reach one agent (@here with one online) names nobody in particular.
            .mapValues { (_, lines) -> lines.take(HANDOVER_LOOKBACK).firstOrNull { it.handoff || Mentions.mentionedNames(it.body, GROUPS).isEmpty() } }
        val assigned = if (shape.kind == "request") emptyMap() else db.query(
            "SELECT ${shape.key}, m.seq, a.id, a.name FROM messages AS m " +
                "JOIN card_assignees AS ca ON ca.team_id = m.team_id AND ca.message_id = m.id " +
                "JOIN agents AS a ON a.team_id = m.team_id AND ca.principal = 'agent:' || a.id " +
                "WHERE m.team_id = :team AND m.author = 'human' AND m.source = '${Messages.ASSIGNMENT}' AND m.deleted_at IS NULL AND m.seq < ? " +
                "AND ${shape.where} AND a.revoked_at IS NULL ORDER BY m.seq DESC, ca.seq",
            below, *shape.args.toTypedArray(),
        ) { Hand(it.getString(1), it.getLong(2), "", Agent(it.getString(3), it.getString(4)), false) }
            .groupBy { it.thread }.mapValues { it.value.first() }
        return (named.keys + assigned.keys).mapNotNull { thread ->
            listOfNotNull(named[thread], assigned[thread]).maxByOrNull { it.seq }?.let { thread to it.agent }
        }.toMap()
    }

    private class Hand(val thread: String, val seq: Long, val body: String, val agent: Agent, val handoff: Boolean)

    /** 2: the first live agent assigned to each card (an update or a post can be assigned). */
    private fun assignees(kind: String, ids: List<String>): Map<String, Agent> = db.query(
        "SELECT ca.card_id, a.id, a.name FROM card_assignees AS ca JOIN agents AS a ON a.team_id = ca.team_id AND ca.principal = 'agent:' || a.id " +
            "WHERE ca.team_id = :team AND ca.card_kind = ? AND ca.card_id IN (${ids.joinToString(", ") { "?" }}) AND a.revoked_at IS NULL ORDER BY ca.seq",
        kind, *ids.toTypedArray(),
    ) { it.getString(1) to Agent(it.getString(2), it.getString(3)) }.firstPer()

    /** 3: the live agent that wrote each card, or the post that started each thread. */
    private fun authors(kind: String, ids: List<String>): Map<String, Agent> {
        val marks = ids.joinToString(", ") { "?" }
        val sql = when (kind) {
            "update" -> "SELECT u.id, a.id, a.name FROM updates AS u JOIN agents AS a ON a.team_id = u.team_id AND a.id = u.agent_id " +
                "WHERE u.team_id = :team AND u.id IN ($marks) AND a.revoked_at IS NULL"
            "request" -> "SELECT r.id, a.id, a.name FROM approvals AS r JOIN agents AS a ON a.team_id = r.team_id AND a.id = r.agent_id " +
                "WHERE r.team_id = :team AND r.id IN ($marks) AND a.revoked_at IS NULL"
            else -> "SELECT m.id, a.id, a.name FROM messages AS m JOIN agents AS a ON a.team_id = m.team_id AND m.author = 'agent:' || a.id " +
                "WHERE m.team_id = :team AND m.id IN ($marks) AND a.revoked_at IS NULL"
        }
        return db.query(sql, *ids.toTypedArray()) { it.getString(1) to Agent(it.getString(2), it.getString(3)) }.firstPer()
    }

    /**
     * 4: every live agent that posted in each thread before [below], first poster first; lines the
     * server writes for it don't count. The first is rule 4; all of them are who takes part.
     */
    private fun posters(shape: Shape, below: Long): Map<String, List<Agent>> = db.query(
        "SELECT ${shape.key}, a.id, a.name, min(m.seq) AS first_seq FROM messages AS m JOIN agents AS a ON a.team_id = m.team_id AND m.author = 'agent:' || a.id " +
            "WHERE m.team_id = :team AND m.seq < ? AND ${shape.where} AND m.deleted_at IS NULL AND a.revoked_at IS NULL AND $NOT_SERVER_LINE " +
            "GROUP BY ${shape.key}, a.id, a.name ORDER BY first_seq",
        below, *shape.args.toTypedArray(),
    ) { it.getString(1) to Agent(it.getString(2), it.getString(3)) }.groupBy({ it.first }, { it.second })

    /** The live agents following each thread, oldest follower first. */
    private fun followers(kind: String, ids: List<String>): Map<String, List<Agent>> = db.query(
        "SELECT ts.thread_id, a.id, a.name FROM thread_subscriptions AS ts JOIN agents AS a ON a.team_id = ts.team_id AND ts.subscriber = 'agent:' || a.id " +
            "WHERE ts.team_id = :team AND ts.kind = ? AND ts.thread_id IN (${ids.joinToString(", ") { "?" }}) AND ts.unsubscribed_at IS NULL AND a.revoked_at IS NULL " +
            "ORDER BY ts.seq",
        kind, *ids.toTypedArray(),
    ) { it.getString(1) to Agent(it.getString(2), it.getString(3)) }.groupBy({ it.first }, { it.second })

    /** 5: the first agent to claim any message in each thread, on messages before [below]. */
    private fun firstClaimants(shape: Shape, below: Long): Map<String, Agent> = db.query(
        "SELECT ${shape.key}, a.id, a.name FROM acknowledgements AS k JOIN messages AS m ON m.team_id = k.team_id AND m.id = k.message_id " +
            "JOIN agents AS a ON a.team_id = k.team_id AND a.id = k.agent_id " +
            "WHERE k.team_id = :team AND k.state IN ('thinking', 'done') AND m.seq < ? AND ${shape.where} AND a.revoked_at IS NULL " +
            "ORDER BY k.created_at, k.id",
        below, *shape.args.toTypedArray(),
    ) { it.getString(1) to Agent(it.getString(2), it.getString(3)) }.firstPer()

    private fun List<Pair<String, Agent>>.firstPer(): Map<String, Agent> {
        val out = LinkedHashMap<String, Agent>()
        for ((id, agent) in this) out.putIfAbsent(id, agent)
        return out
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

    companion object {
        const val ADDRESSED = "addressed"
        const val FYI = "fyi"
        private const val AGENT = "agent:"
        private val GROUPS = listOf(Mentions.EVERYONE, Mentions.HERE)

        /** How many single-mention messages to look back through for one that isn't a group. */
        private const val HANDOVER_LOOKBACK = 5

        /** At most this many other agents are listed as taking part in a thread. */
        const val MAX_OTHERS = 6
        private const val CHUNK = 200

        private const val NOT_SERVER_LINE = "coalesce(m.source, '') NOT IN ('${Messages.ASSIGNMENT}', '${Messages.STATUS_LINE}', '${Messages.GITHUB}', '${Messages.FOLLOW}')"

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
