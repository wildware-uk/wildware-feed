package dev.wildware.feed.server.domain

import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.db.Ulid
import dev.wildware.feed.server.events.Bus
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * What is waiting for an agent: unread messages, open work, its pending requests; and handing
 * messages over on the agent stream (TS `src/domain/messages.ts`, `cards.ts`, `requests.ts`,
 * spec/04-stream-and-events.md §4.4-4.6).
 *
 * What reaches the agent is only what it follows on the server ([Subscriptions]): nothing from a
 * channel it does not follow. A bridge that names channels narrows the channels further ([within]), never
 * widens them, and never hides a thread the agent follows or a mention of it ([Subscriptions.Reach.bridge]).
 */
class AgentWork(private val db: Database, private val bus: Bus, private val clock: () -> Long = System::currentTimeMillis) {
    data class Counts(
        val unreadMessages: Int, val openTasks: Int, val pendingApprovals: Int, val needsYou: Int = 0,
        /** False when some unread lines were not checked: [needsYou] is then "at least". */
        val needsYouExact: Boolean = true,
    ) {
        /**
         * What a channel event or heartbeat says first: how many unread messages need this agent
         * ("3 need you, 480 other unread"), then its open work. A stale backlog reads as other.
         */
        val text: String
            get() {
                val parts = mutableListOf<String>()
                if (unreadMessages > 0) {
                    val other = (unreadMessages - needsYou).coerceAtLeast(0)
                    parts += when {
                        !needsYouExact && needsYou == 0 -> "$unreadMessages unread, some may need you"
                        !needsYouExact -> "at least $needsYou need you, of $unreadMessages unread"
                        needsYou == 0 -> "none of $unreadMessages unread need you"
                        other == 0 -> "$needsYou need you"
                        else -> "$needsYou need you, $other other unread"
                    }
                }
                if (openTasks > 0) parts += "$openTasks open task${if (openTasks == 1) "" else "s"}"
                if (pendingApprovals > 0) parts += "$pendingApprovals pending approval${if (pendingApprovals == 1) "" else "s"}"
                return parts.joinToString(", ")
            }
    }

    /** A message as the agent stream hands it over. */
    data class Line(
        val seq: Long, val id: String, val projectId: String?, val updateId: String?, val taskId: String?,
        val replyTo: String?, val answers: String?, val requestId: String?, val author: String, val body: String,
        val createdAt: Long, val deletedAt: Long?,
        /** The person, for a `human` line (migration 055). */
        val userId: String? = null,
        /** How it was written (migration 065): [Messages.VOICE] for a voice note. */
        val source: String? = null,
        /** A person's quick reply (migration 081): the message it answers, and what they chose. */
        val replyFor: String? = null,
        val replyValue: kotlinx.serialization.json.JsonObject? = null,
    )

    private val subscriptions = Subscriptions(db, clock)

    /** The projects the agent follows; none when it follows none. */
    fun projectsForAgent(agentId: String): List<String> = subscriptions.workChannels(agentId)

    /**
     * The heartbeat's and the agent stream's counts: unread and open work in what the agent follows,
     * pending requests everywhere. [within]: the channels a bridge named, which narrow all three.
     */
    fun countWork(agentId: String, within: List<String>? = null): Counts {
        val unread = countUnread(agentId, Subscriptions.Reach.bridge(within))
        return Counts(
            unreadMessages = unread,
            openTasks = countOpenWork(projectsForAgent(agentId).let { mine -> within?.let { w -> mine.filter { it in w } } ?: mine }),
            pendingApprovals = countPending(agentId, within),
        ).let { counts ->
            if (unread == 0) return@let counts
            val lines = unread(agentId, NEEDS_LOOKBACK, within)
            val need = cachedNeed(agentId, within, unread, lines)
            counts.copy(needsYou = need.ids.size, needsYouExact = need.exact && unread <= lines.size)
        }
    }

    /**
     * Which of [lines] need the agent, and how many could not be checked. A line needs it when it
     * @mentions it, answers one of its own lines or requests, or is a person's message addressed to it
     * (see [Responders]). The first two are batched over every line. The addressed rule runs once per
     * thread, newest thread first, for at most [threadChecks] threads; lines in the threads past that
     * are `unchecked`, so a count built from this never claims "none". A thread's responder is read as
     * of now, which can differ from the role `get_messages` showed when the line was handed over.
     */
    class Need(val ids: Set<String>, val unchecked: Int) {
        val exact get() = unchecked == 0
    }

    fun needing(agentId: String, lines: List<Line>, threadChecks: Int = ROLE_CHECKS): Need {
        if (lines.isEmpty()) return Need(emptySet(), 0)
        fun marks(n: Int) = List(n) { "?" }.joinToString(", ")
        val ids = lines.map { it.id }
        val named = ids.chunked(500).flatMap { chunk ->
            db.query(
                "SELECT message_id FROM message_mentions WHERE team_id = :team AND agent_id = ? AND message_id IN (${marks(chunk.size)})", agentId, *chunk.toTypedArray(),
            ) { it.getString(1) }
        }.toSet()
        val parents = lines.flatMap { listOfNotNull(it.answers, it.replyFor) }.distinct()
        val mineParents = parents.chunked(500).flatMap { chunk ->
            db.query(
                "SELECT id FROM messages WHERE team_id = :team AND author = ? AND id IN (${marks(chunk.size)})", "agent:$agentId", *chunk.toTypedArray(),
            ) { it.getString(1) }
        }.toSet()
        val requests = lines.mapNotNull { it.requestId }.distinct()
        val mineRequests = requests.chunked(500).flatMap { chunk ->
            db.query(
                "SELECT id FROM approvals WHERE team_id = :team AND agent_id = ? AND id IN (${marks(chunk.size)})", agentId, *chunk.toTypedArray(),
            ) { it.getString(1) }
        }.toSet()
        val needs = HashSet<String>()
        val rest = ArrayList<Line>()
        for (line in lines) {
            val direct = line.id in named || line.requestId in mineRequests || listOfNotNull(line.answers, line.replyFor).any { it in mineParents }
            if (direct) needs += line.id else if (line.author == Messages.HUMAN) rest += line
        }
        if (rest.isEmpty()) return Need(needs, 0)
        // Newest thread first: the line the owner wrote a moment ago is the one to be sure about.
        val byThread = LinkedHashMap<Subscriptions.Thread?, MutableList<Line>>()
        for (line in rest.sortedByDescending { it.seq }) byThread.getOrPut(Responders.Line.of(line).thread) { ArrayList() } += line
        val checked = byThread.keys.take(threadChecks)
        val threads = checked.filterNotNull()
        val responders = Responders(db)
        val who = responders.responders(threads)
        val others = threads.filter { who[it]?.agent?.id?.let { id -> id != agentId } == true }
        val assigned = responders.assignedAmong(others, agentId)
        for (thread in checked) {
            val addressed = thread == null || who[thread] == null || who[thread]!!.agent.id == agentId || thread in assigned
            if (addressed) byThread.getValue(thread).forEach { needs += it.id }
        }
        val unchecked = byThread.entries.filter { it.key !in checked }.sumOf { it.value.size }
        return Need(needs, unchecked)
    }

    private class CachedNeed(val key: List<Any?>, val at: Long, val need: Need)

    private val needCache = java.util.concurrent.ConcurrentHashMap<String, CachedNeed>()

    /**
     * [needing] for the agent's newest unread, kept a few seconds while the unread set stays the same
     * (same count, same oldest and newest line): a stream or heartbeat that counts again for a task or a
     * card edit then costs no role checks.
     */
    private fun cachedNeed(agentId: String, within: List<String>?, unread: Int, lines: List<Line>): Need {
        val key = listOf(unread, lines.firstOrNull()?.seq, lines.lastOrNull()?.seq)
        val name = agentId + "|" + (within?.sorted()?.joinToString(",") ?: "*")
        val now = clock()
        needCache[name]?.takeIf { it.key == key && now - it.at in 0..NEED_TTL_MS }?.let { return it.need }
        val need = needing(agentId, lines)
        if (needCache.size > 2000) needCache.clear()
        needCache[name] = CachedNeed(key, now, need)
        return need
    }

    private fun unreadWhere(agentId: String, reach: Subscriptions.Reach, args: MutableList<Any?>, oneMessage: Boolean = false): String {
        args += agentId
        args += "agent:$agentId"
        val base = """
            FROM messages AS m
            LEFT JOIN read_cursors AS rc ON rc.team_id = m.team_id AND rc.agent_id = ? AND rc.project_id = coalesce(m.project_id, '')
            WHERE m.team_id = :team
              AND m.seq > coalesce(rc.last_seen_message_seq, 0)
              AND m.deleted_at IS NULL
              AND m.created_at >= :since
              AND m.author <> ?
              AND ${Subscriptions.audienceSql(oneMessage)}"""
        args += agentId
        return base + subscriptions.reachSql(agentId, reach, args, oneMessage)
    }

    /**
     * Whether message [messageId] is unread for the agent and reaches it (narrowed to [within] when a
     * bridge named channels): one cheap lookup, for the agent stream.
     */
    fun reaches(agentId: String, messageId: String, within: List<String>? = null): Boolean {
        val args = mutableListOf<Any?>()
        val where = unreadWhere(agentId, Subscriptions.Reach.bridge(within), args, oneMessage = true)
        args += messageId
        return db.one("SELECT 1 $where AND m.id = ?", *args.toTypedArray()) { 1 } != null
    }

    fun countUnread(agentId: String, reach: Subscriptions.Reach): Int {
        val args = mutableListOf<Any?>()
        val where = unreadWhere(agentId, reach, args)
        return db.one("SELECT count(*) $where", *args.toTypedArray()) { it.getInt(1) } ?: 0
    }

    /**
     * The agent stream's rule for what a new connection catches up on (spec/04-stream-and-events.md
     * §4.4): a line written before [openedAt] that some session of the agent was handed before
     * [handedBefore] is not handed over again, whichever client it went to. Lines written since the
     * stream opened are live, and only the stream's own record of what it sent keeps them from repeating.
     * Nothing written more than [MAX_AGE_MS] before the stream opened is caught up on at all, handed or
     * not: an agent that never reads with get_messages would otherwise be sent its old history on
     * every restart. get_messages still reaches it.
     */
    data class Backlog(val openedAt: Long, val handedBefore: Long) {
        companion object {
            const val MAX_AGE_MS = 24 * 60 * 60 * 1000L
        }
    }

    /**
     * The newest [limit] unread lines in scope (narrowed to [within] when a bridge named channels),
     * oldest first. With [backlog], those the agent already has are left out ([Backlog]), so the
     * limit is spent on what it has not seen.
     */
    fun unread(agentId: String, limit: Int, within: List<String>? = null, backlog: Backlog? = null): List<Line> {
        val args = mutableListOf<Any?>()
        var where = unreadWhere(agentId, Subscriptions.Reach.bridge(within), args)
        if (backlog != null) {
            where += """
              AND m.created_at >= ?
              AND NOT (m.created_at < ? AND EXISTS (
                SELECT 1 FROM message_deliveries AS d
                WHERE d.team_id = m.team_id AND d.message_id = m.id AND d.agent_id = ? AND d.delivered_at < ?))"""
            args += backlog.openedAt - Backlog.MAX_AGE_MS
            args += backlog.openedAt
            args += agentId
            args += backlog.handedBefore
        }
        args += limit
        return db.query("SELECT ${LINE.joinToString(", ") { "m.$it" }} $where ORDER BY m.seq DESC LIMIT ?", *args.toTypedArray()) { line(it) }.reversed()
    }

    fun countOpenWork(projects: List<String>?): Int {
        if (projects != null && projects.isEmpty()) return 0
        val scope = projects?.let { "AND project_id IN (${it.joinToString(", ") { "?" }})" } ?: ""
        val args = OPEN + (projects ?: emptyList())
        val states = OPEN.joinToString(", ") { "?" }
        return db.one(
            "SELECT (SELECT COUNT(*) FROM updates WHERE team_id = :team AND status IN ($states) AND deleted_at IS NULL $scope) + " +
                "(SELECT COUNT(*) FROM messages WHERE team_id = :team AND status IN ($states) AND deleted_at IS NULL $scope)",
            *(args + args).toTypedArray(),
        ) { it.getInt(1) } ?: 0
    }

    /** Pending requests of the agent: all of them, or those in [projects] plus the project-less ones. */
    fun countPending(agentId: String, projects: List<String>?): Int {
        if (projects == null) {
            return db.one("SELECT COUNT(*) FROM approvals WHERE team_id = :team AND agent_id = ? AND state = 'pending'", agentId) { it.getInt(1) } ?: 0
        }
        val inProjects = if (projects.isEmpty()) "" else " OR project_id IN (${projects.joinToString(", ") { "?" }})"
        return db.one(
            "SELECT COUNT(*) FROM approvals WHERE team_id = :team AND agent_id = ? AND state = 'pending' AND (project_id IS NULL$inProjects)",
            agentId, *projects.toTypedArray(),
        ) { it.getInt(1) } ?: 0
    }

    /** Which of [ids] this agent's [clientId] has already been handed (none without a client id). */
    fun alreadyDelivered(agentId: String, clientId: String?, ids: List<String>): Set<String> {
        if (ids.isEmpty() || clientId == null) return emptySet()
        return db.query(
            "SELECT message_id FROM message_deliveries WHERE team_id = :team AND agent_id = ? AND client_id = ? AND message_id IN (${ids.joinToString(", ") { "?" }})",
            agentId, clientId, *ids.toTypedArray(),
        ) { it.getString(1) }.toSet()
    }

    /** Record that [ids] were handed over, publishing `message.delivered` for each new record. */
    fun markDelivered(agentId: String, clientId: String?, ids: List<String>) {
        for (id in ids) {
            val message = find(id) ?: continue
            if (message.deletedAt != null) continue
            if (!recordDelivery(id, agentId, clientId)) continue
            bus.publish("message.delivered", buildJsonObject {
                put("messageId", JsonPrimitive(id))
                put("agentId", JsonPrimitive(agentId))
                put("projectId", message.projectId?.let(::JsonPrimitive) ?: JsonNull)
                threadKeys(message).forEach { (k, v) -> put(k, v?.let(::JsonPrimitive) ?: JsonNull) }
            })
        }
    }

    private fun recordDelivery(messageId: String, agentId: String, clientId: String?): Boolean = db.transaction { _ ->
        if (clientId == null) {
            val already = db.one(
                "SELECT 1 FROM message_deliveries WHERE team_id = :team AND message_id = ? AND agent_id = ? AND client_id IS NULL", messageId, agentId,
            ) { 1 }
            if (already != null) return@transaction false
        }
        db.update(
            "INSERT INTO message_deliveries (team_id, id, message_id, agent_id, client_id, delivered_at) VALUES (:team, ?, ?, ?, ?, ?) " +
                "ON CONFLICT (message_id, agent_id, client_id) DO NOTHING",
            Ulid.next(clock()), messageId, agentId, clientId, clock(),
        ) == 1
    }

    fun find(id: String): Line? =
        db.one("SELECT ${LINE.joinToString(", ")} FROM messages WHERE team_id = :team AND id = ?", id) { line(it) }?.takeIf { ChannelAccess(db, clock).visible(it.projectId) }

    /** `threadKeys` (TS): the message's own thread columns. */
    fun threadKeys(m: Line): List<Pair<String, String?>> = listOf(
        "updateId" to m.updateId,
        "replyTo" to m.replyTo,
        "requestId" to m.requestId,
        "taskId" to m.taskId,
    )

    /** An agent's name; a person's on a team (migration 055), else null for a person. */
    fun authorName(author: String, userId: String? = null): String? {
        if (author == "human") return People.teamName(db, userId)
        if (!author.startsWith("agent:")) return null
        return db.one("SELECT name FROM agents WHERE team_id = :team AND id = ?", author.removePrefix("agent:")) { it.getString(1) }
    }

    /** The line a message answers or replies to, quoted (240 characters at most), or null. */
    fun quoted(m: Line, reader: String): Triple<Line, String, Boolean>? {
        val parent = (m.answers ?: m.replyTo)?.let(::find) ?: return null
        if (parent.deletedAt != null) return null
        // A parent that @named other agents is theirs to read: [reader] gets the reply, not its quote.
        if (!Mentions.readable(db, parent.id, parent.author, reader)) return null
        val truncated = parent.body.length > 240
        val body = if (truncated) parent.body.substring(0, 240).trimEnd() + "…" else parent.body
        return Triple(parent, body, truncated)
    }

    /** Every line in [m]'s thread (TS `threadOf`), for "does this concern the agent". */
    fun threadOf(m: Line): List<Line> {
        if (m.updateId != null) {
            return db.query("SELECT ${LINE.joinToString(", ")} FROM messages WHERE team_id = :team AND update_id = ? AND deleted_at IS NULL ORDER BY seq DESC LIMIT 200", m.updateId) { line(it) }
        }
        val root = m.replyTo ?: m.id
        if (m.projectId == null) return emptyList()
        return db.query(
            "SELECT ${LINE.joinToString(", ")} FROM messages WHERE team_id = :team AND project_id = ? AND deleted_at IS NULL ORDER BY seq DESC LIMIT 200", m.projectId,
        ) { line(it) }.filter { it.id == root || it.replyTo == root }
    }

    private fun line(rs: java.sql.ResultSet) = Line(
        seq = rs.getLong("seq"), id = rs.getString("id"), projectId = rs.getString("project_id"), updateId = rs.getString("update_id"),
        taskId = rs.getString("task_id"), replyTo = rs.getString("reply_to"), answers = rs.getString("answers"),
        requestId = rs.getString("request_id"), author = rs.getString("author"), body = rs.getString("body"),
        createdAt = rs.getLong("created_at"), deletedAt = rs.getLong("deleted_at").let { if (rs.wasNull()) null else it },
        userId = rs.getString("user_id") ?: People.FOUNDER.takeIf { rs.getString("author") == "human" },
        source = rs.getString("source"),
        replyFor = rs.getString("reply_for"),
        replyValue = rs.getString("reply_value")?.let { Js.parse(it) as? kotlinx.serialization.json.JsonObject },
    )

    companion object {
        val OPEN = listOf("todo", "in_progress", "blocked")

        /** How many of the newest unread lines are sorted into "needs you" and "other". */
        const val NEEDS_LOOKBACK = 200

        /** How many threads get the (costlier) thread-responder check. */
        const val ROLE_CHECKS = 30

        /** How long a needs-you answer is kept while the unread set is unchanged. */
        const val NEED_TTL_MS = 10_000L
        private val LINE = listOf("seq", "id", "project_id", "update_id", "task_id", "reply_to", "answers", "request_id", "author", "body", "created_at", "deleted_at", "user_id", "source", "reply_for", "reply_value")
    }
}
