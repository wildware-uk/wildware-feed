package dev.wildware.feed.server.domain

import dev.wildware.feed.server.db.Viewer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Who follows a thread (docs/THREAD_FOLLOWERS.md): the agents that hear its new messages, and the
 * lines in the thread that say when one starts or stops. Which agents hear a thread is the same
 * reach the stream uses ([Subscriptions]): an agent hears it when it follows the thread itself, or
 * hears its channel. A thread-level unfollow does not shut out a channel an agent still hears, so
 * only an agent that follows the thread itself can be taken off it here.
 *
 * Each start or stop of a thread-level follow leaves a small line in the thread, in order with the
 * replies (source [Messages.FOLLOW]). A call that changes nothing leaves none. The lines are never
 * unread, never a notification, and never a message an agent hears.
 */
class ThreadFollowers(private val feed: Feed) {
    private val db get() = feed.db
    private val subs get() = Subscriptions(feed.db, feed.clock)

    /**
     * An agent that hears the thread. [via] is `thread` (it follows the thread itself, so it can be
     * taken off it) or `channel` (it hears the thread's channel, or the project that holds it).
     */
    class Follower(val agentId: String, val name: String, val via: String) {
        val json: JsonObject get() = buildJsonObject {
            put("agentId", agentId)
            put("name", name)
            put("via", via)
            put("canRemove", via == THREAD)
        }
    }

    /** A live agent of the team that could be added: [canRead] says whether it can read the channel. */
    class Candidate(val agentId: String, val name: String, val canRead: Boolean) {
        val json: JsonObject get() = buildJsonObject {
            put("agentId", agentId)
            put("name", name)
            put("canRead", canRead)
        }
    }

    private fun agents(): List<Pair<String, String>> =
        db.query("SELECT id, name FROM agents WHERE team_id = :team AND revoked_at IS NULL ORDER BY lower(name), seq") { it.getString(1) to it.getString(2) }

    /** The agents that hear [card]'s thread now: who follows it, then who hears its channel. */
    fun of(card: CardRef): List<Follower> {
        feed.cards.resolve(card)
        val (thread, projectId) = subs.threadAt(card)
        return agents().mapNotNull { (id, name) ->
            when {
                hidden(id, projectId) -> null
                subs.threadState(Subscriptions.agent(id), thread) == true -> Follower(id, name, THREAD)
                projectId != null && projectId in subs.followedProjects(id) -> Follower(id, name, CHANNEL)
                else -> null
            }
        }.sortedBy { if (it.via == THREAD) 0 else 1 }
    }

    /** The agents of the team that do not hear the thread: the picker's list. */
    fun candidates(card: CardRef, hearing: List<Follower>): List<Candidate> {
        val (_, projectId) = subs.threadAt(card)
        val hear = hearing.map { it.agentId }.toSet()
        return agents().filter { it.first !in hear }.map { (id, name) -> Candidate(id, name, feed.access.canRead(Subscriptions.agent(id), projectId)) }
    }

    private fun hidden(agentId: String, projectId: String?): Boolean = !feed.access.canRead(Subscriptions.agent(agentId), projectId)

    /**
     * The owner ([by], a person) adds [agentId] to the thread or takes it off. An agent that hears the
     * thread only through its channel can't be taken off it here (that is the channel's setting).
     * Leaves a line, and the agent's stream reads its reach again.
     */
    fun set(card: CardRef, agentId: String, follows: Boolean, by: String): Follower? = feed.op {
        val row = feed.cards.resolveToWrite(card)
        val name = db.one("SELECT name FROM agents WHERE team_id = :team AND id = ? AND revoked_at IS NULL", agentId) { it.getString(1) }
            ?: throw notFound("no such agent: $agentId")
        val (thread, projectId) = subs.threadAt(card)
        val me = Subscriptions.agent(agentId)
        val who = personName(by)
        if (follows) {
            if (!feed.access.canRead(me, projectId)) {
                throw conflict("$name has no access to this channel: give it Read or Post in Permissions first")
            }
            // It already hears the thread through its channel: nothing to add, so no row and no line.
            val heard = projectId != null && projectId in subs.followedProjects(agentId)
            if (!heard && subs.followThread(me, thread, projectId)) {
                line(thread, row.projectId, "$who added $name", by)
                changedFor(agentId, thread)
            }
        } else {
            if (subs.threadState(me, thread) != true) {
                val channel = projectId != null && projectId in subs.followedProjects(agentId)
                if (channel) throw conflict("$name hears this thread through its channel, so it can't be taken off the thread alone")
            } else if (subs.unfollowThread(me, thread)) {
                line(thread, row.projectId, "$who removed $name", by)
                changedFor(agentId, thread)
            }
        }
        of(card).firstOrNull { it.agentId == agentId }
    }

    /** An agent started following the thread by its own `subscribe`. */
    fun agentFollowed(agentId: String, name: String, thread: Subscriptions.Thread, projectId: String?) {
        line(thread, projectId, "$name followed this thread", null)
    }

    /** An agent stopped following the thread by its own `unsubscribe`. */
    fun agentStopped(agentId: String, name: String, thread: Subscriptions.Thread, projectId: String?) {
        line(thread, projectId, "$name stopped following this thread", null)
    }

    /** Agents that began following because a message @mentioned them. */
    fun mentioned(message: MessageRow, agentIds: List<String>) {
        val thread = Subscriptions.threadOf(message) ?: return
        for (id in agentIds.distinct()) {
            val name = db.one("SELECT name FROM agents WHERE team_id = :team AND id = ? AND revoked_at IS NULL", id) { it.getString(1) } ?: continue
            line(thread, message.projectId, "$name followed this thread", null)
        }
    }

    /** One line in the thread. It never fails the follow it describes. */
    private fun line(thread: Subscriptions.Thread, projectId: String?, body: String, by: String?) {
        // The server's own line: an agent that may only read the channel can still follow its threads,
        // so the line skips the viewer's Post check (and nothing else does).
        runCatching { Viewer.system {
            feed.messages.post(
                Messages.Post(
                    author = Messages.HUMAN,
                    body = body,
                    updateId = if (thread.kind == "update") thread.id else null,
                    replyTo = if (thread.kind == "message") thread.id else null,
                    requestId = if (thread.kind == "request") thread.id else null,
                    userId = by,
                    followLine = true,
                ),
            )
        } }
    }

    private fun changedFor(agentId: String, thread: Subscriptions.Thread) {
        feed.publish("subscriptions.updated", buildJsonObject { put("subscriber", Subscriptions.agent(agentId)) })
        feed.publish("thread.followers", buildJsonObject { put("kind", thread.kind); put("id", thread.id) })
    }

    private fun personName(memberId: String): String =
        db.one("SELECT u.name FROM memberships AS m JOIN users AS u ON u.id = m.user_id WHERE m.team_id = :team AND m.id = ?", memberId) { it.getString(1) } ?: "The owner"

    companion object {
        const val THREAD = "thread"
        const val CHANNEL = "channel"
    }
}

val Feed.threadFollowers: ThreadFollowers get() = ThreadFollowers(this)
