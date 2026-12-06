package dev.wildware.feed.server.mcp

import dev.wildware.feed.server.App
import dev.wildware.feed.server.domain.AgentWork
import dev.wildware.feed.server.domain.Messages
import dev.wildware.feed.server.domain.Notifications
import dev.wildware.feed.server.domain.Subscriptions
import dev.wildware.feed.server.domain.feed
import dev.wildware.feed.server.http.Wire
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The most threads catch_up lists; `more` counts the rest. */
const val CATCH_UP_THREADS = 30

/** How many of the newest unread lines catch_up sorts into threads. */
private const val CATCH_UP_LINES = 1000
private const val TITLE_MAX = 100

private fun plural(n: Int) = if (n == 1) "" else "s"

/**
 * catch_up: a cheap picture of what is waiting, for the start of a session. Read-only: no cursor moves,
 * nothing is marked read or delivered.
 */
internal fun ToolRegistry.registerCatchUp(app: App) {
    register("catch_up") { call ->
        val agentId = call.agent.id
        val counts = app.work.countWork(agentId)
        val lines = app.work.unread(agentId, CATCH_UP_LINES)
        val subscriptions = Subscriptions(app.db, app.clock)
        val grouped = lines.groupBy { Subscriptions.threadOf(it.id, it.updateId, it.requestId, it.replyTo, it.taskId) ?: Subscriptions.Thread("message", it.id) }
        val threads = grouped.entries.sortedByDescending { (_, group) -> group.maxOf { it.seq } }
        val shown = threads.take(CATCH_UP_THREADS)
        val threadViews = shown.map { (thread, group) ->
            val last = group.maxBy { it.seq }
            val title = subscriptions.title(thread, call.author) ?: Notifications.firstLine(last.body, TITLE_MAX)
            lean(buildJsonObject {
                put("kind", thread.kind)
                put("id", thread.id)
                last.projectId?.let { id -> app.feed.projects.byId(id)?.slug?.let { put("channel", it) } }
                put("title_or_first_line", title.take(TITLE_MAX))
                put("unread", group.size)
                put("needs_you", app.work.needsYou(agentId, group))
                put("last_author", app.feed.messages.authorName(last.author, last.userId) ?: if (last.author == Messages.HUMAN) "owner" else last.author)
                put("last_at", Wire.isoOf(last.createdAt))
            })
        }
        // My questions: the ones still open, and the ones answered whose answer is among the unread.
        val answeredUnread = grouped.keys.filter { it.kind == "request" }.map { it.id }
        val pending = app.db.query(
            "SELECT id FROM approvals WHERE team_id = :team AND agent_id = ? AND state = 'pending' ORDER BY seq DESC LIMIT 20", agentId,
        ) { it.getString(1) }
        val requests = (pending + answeredUnread).distinct().mapNotNull { app.requests.find(it) }.filter { it.agentId == agentId }.map { r ->
            lean(buildJsonObject {
                put("request_id", r.id)
                put("question", r.question.replace(Regex("\\s+"), " ").trim().take(TITLE_MAX))
                put("state", r.state)
                r.answeredAt?.let { put("answered_at", Wire.isoOf(it)) }
            })
        }
        val mine = app.feed.cards.listWork(null, AgentWork.OPEN, 20, reader = call.author, assignedTo = "agent:$agentId").map { item ->
            lean(buildJsonObject {
                put("kind", item.kind)
                put("id", item.id)
                item.projectId?.let { id -> app.feed.projects.byId(id)?.slug?.let { put("channel", it) } }
                put("title", (item.title ?: item.summary).take(TITLE_MAX))
                put("status", item.status)
            })
        }
        val more = threads.size - shown.size
        val summary = buildString {
            append(if (counts.unreadMessages == 0) "Nothing unread." else "${counts.unreadMessages} unread in ${threads.size} thread${plural(threads.size)}${if (counts.needsYou > 0) ", ${counts.needsYou} need you" else ", none need you"}.")
            if (requests.isNotEmpty()) append(" ${requests.size} of your question${plural(requests.size)} open or answered.")
            if (mine.isNotEmpty()) append(" ${mine.size} open card${plural(mine.size)} assigned to you.")
            append(" Nothing was marked read.")
        }
        ToolResult.ok(summary, buildJsonObject {
            put("unread", counts.unreadMessages)
            put("needs_you", counts.needsYou)
            put("threads", JsonArray(threadViews))
            if (more > 0) put("more", more)
            put("my_requests", JsonArray(requests))
            put("open_tasks", counts.openTasks)
            put("assigned_to_me", JsonArray(mine))
        })
    }
}
