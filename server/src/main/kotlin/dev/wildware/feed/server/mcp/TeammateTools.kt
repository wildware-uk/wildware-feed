package dev.wildware.feed.server.mcp

import dev.wildware.feed.server.App
import dev.wildware.feed.server.domain.CardRef
import dev.wildware.feed.server.domain.ChannelAccess
import dev.wildware.feed.server.domain.Subscriptions
import dev.wildware.feed.server.domain.Teammates
import dev.wildware.feed.server.domain.feed
import dev.wildware.feed.server.domain.access
import dev.wildware.feed.server.domain.invalid
import dev.wildware.feed.server.domain.jsNumber
import dev.wildware.feed.server.domain.notFound
import dev.wildware.feed.server.http.Wire
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Teammates (migration 091, spec/05-mcp.md "Teammates"): `register_teammate`, `release_teammate` and
 * `list_teammates` for a lead agent, and `wait_for_messages`, a short long-poll any agent can use to
 * hear its next message without a channel bridge (a sub-agent has none).
 */
fun ToolRegistry.registerTeammateTools(app: App) {
    register("register_teammate") { call ->
        val channels = call.args["channels"]?.takeIf { it !is JsonNull }?.let { list ->
            (list as JsonArray).map { (it as JsonPrimitive).content }.map { ref ->
                // Each one a channel the lead can post in: a teammate never gets more than its lead.
                val project = app.reads.findProject(ref) ?: throw notFound("no such channel: $ref")
                if (app.feed.access.level(project.id).rank < ChannelAccess.Level.POST.rank) {
                    throw invalid("you can't post in #${project.slug}, so a teammate of yours can't either")
                }
                project.id
            }
        }
        val idle = call.args["idle_minutes"]?.jsNumber?.toInt()
        val made = app.teammates.register(call.agent, call.args.string("name"), call.args.stringOrNull("about"), channels, idle)
        val address = app.teams.address().trimEnd('/')
        val name = made.teammate.agent.name
        val summary = buildString {
            append(if (made.created) "Registered teammate $name." else "$name is already your teammate: here is a new claim code (its old token stops once this is claimed).")
            append(" Hand the claim code to that helper and nobody else, and never post it: it is good once, for ${Teammates.CLAIM_MS / 60_000} minutes. ")
            append("Swap it for the helper's token at once, straight into a file only you can read: `node <plugin>/bin/feed.mjs mate claim $name <code>` ")
            append("(then brief the helper with the file's path), or POST $address/api/agent/teammates/claim {\"code\": \"…\"}. ")
            append("It then calls tools at $address/mcp with that token, follows only its own threads, and its token dies after ")
            append("${made.teammate.idleLimitMs / 60_000} idle minutes or when you release_teammate it.")
        }
        ToolResult.ok(summary, buildJsonObject {
            put("teammate", view(app, made.teammate))
            put("created", made.created)
            put("claim_code", made.claimCode)
            put("claim_expires_at", Wire.isoOf(made.claimExpiresAt))
            put("claim_url", "$address/api/agent/teammates/claim")
        })
    }

    register("release_teammate") { call ->
        val gone = app.teammates.release(call.agent, call.args.stringOrNull("name"))
        app.agentGone(gone.agent.id)
        val self = gone.agent.id == call.agent.id
        ToolResult.ok(
            if (self) "Released. Your token stops working now." else "Released ${gone.agent.name}. Its token stops working now.",
            buildJsonObject { put("released", gone.agent.name) },
        )
    }

    register("list_teammates") { call ->
        val mates = app.teammates.live(call.agent.id)
        val summary = if (mates.isEmpty()) "You have no teammates." else "Your teammates: ${mates.joinToString(", ") { it.agent.name }}."
        ToolResult.ok(summary, buildJsonObject {
            put("teammates", JsonArray(mates.map { view(app, it) }))
            put("limit", Teammates.MAX_PER_LEAD)
        })
    }

    register("wait_for_messages") { call ->
        val seconds = (call.args["timeout_seconds"]?.jsNumber?.toInt() ?: MAX_WAIT_SECONDS).coerceIn(1, MAX_WAIT_SECONDS)
        val me = call.agent.id
        val author = "agent:$me"
        // Listen first, then look: a message landing between the two still wakes the wait.
        // The listener only signals and notes answers (it runs under the bus lock); the counting happens here.
        val signal = Channel<Unit>(Channel.CONFLATED)
        val answered = java.util.concurrent.ConcurrentLinkedQueue<Pair<String, String>>()
        val stop = app.bus.subscribe { e ->
            when (e.type) {
                "message.created" -> if ((e.payload["author"] as? JsonPrimitive)?.content != author) signal.trySend(Unit)
                // An answer to one of this agent's own request_input calls (or its timeout or withdrawal).
                "request.answered" -> if ((e.payload["agentId"] as? JsonPrimitive)?.content == me) {
                    val id = (e.payload["requestId"] as? JsonPrimitive)?.content
                    val state = (e.payload["state"] as? JsonPrimitive)?.content
                    if (id != null && state != null) answered.add(id to state)
                    signal.trySend(Unit)
                }
            }
        }
        val waited = try {
            withTimeoutOrNull(seconds * 1000L) {
                while (answered.isEmpty() && app.work.countWork(me).unreadMessages == 0) signal.receive()
                true
            } ?: false
        } finally {
            stop()
        }
        if (!waited) {
            return@register ToolResult.ok("Nothing new in $seconds s. Call wait_for_messages again to keep listening.", buildJsonObject {
                put("messages", JsonArray(emptyList()))
                put("answers", JsonArray(emptyList()))
                put("timed_out", true)
            })
        }
        val answers = JsonArray(answered.distinctBy { it.first }.map { (id, state) ->
            buildJsonObject { put("request_id", id); put("state", state) }
        })
        if (app.work.countWork(me).unreadMessages == 0) {
            return@register ToolResult.ok(
                "${answers.size} of your requests settled. Read each answer with get_messages({request_id}).",
                buildJsonObject {
                    put("messages", JsonArray(emptyList()))
                    put("answers", answers)
                    put("timed_out", false)
                },
            )
        }
        val read = buildJsonObject {
            put("name", "get_messages")
            put("arguments", buildJsonObject {
                call.args["brief"]?.let { put("brief", it) }
                call.args["only_mine"]?.let { put("only_mine", it) }
            })
        }
        val messages = app.tools.call(app, call.agent, read)
        if (answers.isEmpty()) messages
        else messages.withHint("Also settled: ${answers.joinToString(", ") { it.jsonObject["request_id"]!!.jsonPrimitive.content }}. Read each answer with get_messages({request_id}).")
    }
}

/** At most this long per call, under the usual 30 s proxy and client timeouts. */
private const val MAX_WAIT_SECONDS = 25

private fun view(app: App, t: Teammates.Teammate): JsonObject = buildJsonObject {
    put("id", t.agent.id)
    put("name", t.agent.name)
    put("claimed", !t.claimPending)
    put("last_seen_at", t.agent.lastSeenAt?.let { JsonPrimitive(Wire.isoOf(it)) } ?: JsonNull)
    put("idle_minutes", t.idleLimitMs / 60_000)
    put("channels", t.channels?.let { ids ->
        val slugs = app.reads.projectSlugsById()
        JsonArray(ids.map { JsonPrimitive(slugs[it] ?: it) })
    } ?: JsonNull)
}

/**
 * A teammate that takes a card on (acknowledges it, or sets its work status) follows its thread, so
 * replies there reach it: its own tickets are what it hears (migration 091).
 */
internal fun followOwnCard(app: App, call: ToolCall, card: CardRef) {
    if (call.agent.parentId == null) return
    val subs = Subscriptions(app.db, app.clock)
    val (thread, projectId) = subs.threadAt(card)
    if (subs.followThread(Subscriptions.agent(call.agent.id), thread, projectId)) {
        app.feed.publish("subscriptions.updated", buildJsonObject { put("subscriber", JsonPrimitive(Subscriptions.agent(call.agent.id))) })
    }
}
