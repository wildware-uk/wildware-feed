package dev.wildware.feed.server.mcp

import dev.wildware.feed.server.App
import dev.wildware.feed.server.domain.AckRow
import dev.wildware.feed.server.domain.Assignees
import dev.wildware.feed.server.domain.assignees
import dev.wildware.feed.server.domain.invalid
import dev.wildware.feed.server.domain.CardRef
import dev.wildware.feed.server.domain.BlockReads
import dev.wildware.feed.server.domain.CardRefs
import dev.wildware.feed.server.domain.CardSecrets
import dev.wildware.feed.server.domain.Cards
import dev.wildware.feed.server.domain.FeedAttachments
import dev.wildware.feed.server.domain.FieldRow
import dev.wildware.feed.server.domain.Given
import dev.wildware.feed.server.domain.JsText
import dev.wildware.feed.server.domain.MessageRow
import dev.wildware.feed.server.domain.Messages
import dev.wildware.feed.server.domain.QuickReplies
import dev.wildware.feed.server.domain.Responders
import dev.wildware.feed.server.domain.ProjectRow
import dev.wildware.feed.server.domain.Projects
import dev.wildware.feed.server.domain.GroupRow
import dev.wildware.feed.server.domain.groups
import dev.wildware.feed.server.domain.ReactionRow
import dev.wildware.feed.server.domain.Subscriptions
import dev.wildware.feed.server.domain.ThreadReads
import dev.wildware.feed.server.domain.UpdateRow
import dev.wildware.feed.server.domain.Updates
import dev.wildware.feed.server.domain.WorkDetails
import dev.wildware.feed.server.domain.work
import dev.wildware.feed.server.domain.feed
import dev.wildware.feed.server.domain.mayReadCard
import dev.wildware.feed.server.domain.jsBoolean
import dev.wildware.feed.server.domain.jsNumber
import dev.wildware.feed.server.domain.jsString
import dev.wildware.feed.server.domain.truthy
import dev.wildware.feed.server.http.Wire
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import dev.wildware.feed.server.domain.AgentWork
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The feed's MCP tools (spec/05-mcp.md §3, §7). Arguments arrive already checked against the advertised schema. */
fun ToolRegistry.registerFeedTools(app: App) {
    register("create_project") { call ->
        val (project, created) = app.feed.projects.create(call.text("name")!!, call.text("slug"), call.text("description"))
        // Setting up in a channel follows it, from now, as a top-level post there does. It never
        // undoes an unsubscribe or the owner's removal.
        Subscriptions(app.db, app.clock).followProject(Subscriptions.agent(call.agent.id), project.id)
        val summary = if (created) {
            "Created project \"${project.name}\" (slug ${project.slug})."
        } else {
            "Project \"${project.name}\" already exists (slug ${project.slug}); returning it unchanged."
        }
        ToolResult.ok(summary, buildJsonObject { put("project", FeedViews.project(project)); put("created", created) })
    }

    register("list_projects") { call ->
        val projects = app.feed.projects.list(call.text("status"))
        val groups = app.feed.groups.list()
        val byId = groups.associateBy { it.id }
        val summary = if (projects.isEmpty()) {
            "No channels yet. Create one with create_project."
        } else {
            "${projects.size} channel${plural(projects.size)}: ${projects.joinToString(", ") { p ->
                p.slug + (p.groupId?.let(byId::get)?.let { " (in ${it.slug})" } ?: "")
            }}."
        }
        ToolResult.ok(summary, buildJsonObject {
            // Each channel says which group (a project, in the app) it is in (migration 053).
            put("projects", JsonArray(projects.map { p ->
                JsonObject(FeedViews.project(p) + ("group" to (p.groupId?.let(byId::get)?.let(FeedViews::groupRef) ?: JsonNull)))
            }))
            put("count", projects.size)
            put("groups", JsonArray(groups.map { g ->
                buildJsonObject {
                    put("id", g.id)
                    put("slug", g.slug)
                    put("name", g.name)
                    put("status", g.status)
                    put("channels", JsonArray(projects.filter { it.groupId == g.id }.map { JsonPrimitive(it.slug) }))
                }
            }))
        })
    }

    register("set_project_theme") { call ->
        val theme = Projects.ThemeInput(
            background = call.given("background") { it.jsString },
            accent = call.given("accent") { it.jsString },
            logoMediaId = call.given("logo_media_id") { it.jsString },
            logoReplacesName = call.given("logo_replaces_name") { it.jsBoolean },
        )
        val project = app.feed.projects.update(call.requiredChannel(), Projects.Patch(theme = Given(theme)))
        ToolResult.ok("Styled project ${project.slug}.", buildJsonObject { put("project", FeedViews.project(project)) })
    }

    register("post_update") { call ->
        // Assignees are checked before anything is posted (migration 074), so a refusal leaves no card behind.
        call.texts("assignees")?.takeIf { it.isNotEmpty() }?.let { names ->
            app.feed.assignees.precheck(app.feed.projects.resolve(call.requiredChannel()).id, names, call.author)
        }
        val update = app.feed.updates.post(
            Updates.Post(
                project = call.requiredChannel(),
                agentId = call.agent.id,
                body = call.text("body")!!,
                title = call.text("title"),
                level = call.text("level"),
                priority = call.text("priority"),
                sessionId = call.text("session_id"),
                mediaIds = call.texts("media_ids"),
                embeds = call.embeds(),
                apps = call.apps(),
                refs = refsArg(call.args),
                blocks = call.list("blocks"),
                secrets = call.texts("secrets"),
            ),
        )
        val apps = if (call.list("apps").isNullOrEmpty()) emptyList() else FeedAttachments.appsOn(app.db, CardRef("update", update.id))
        // A work state and assignees in the same call (migration 074): a to-do for someone, in one go.
        val card = CardRef("update", update.id)
        val status = call.text("status")?.let { app.feed.cards.setStatus(card, it) }
        val assigned = call.texts("assignees")?.takeIf { it.isNotEmpty() }?.let {
            app.feed.assignees.change(card, it, Assignees.MODE_ADD, call.author, app.teams.address())
        }
        // Work handed to someone else is theirs to follow: an agent that makes it and passes it on stops
        // following it. Nobody assigned, or itself assigned, and it keeps following so the card is not orphaned.
        if (assigned != null && assigned.assignees.none { it.principal == call.author }) {
            val subs = dev.wildware.feed.server.domain.Subscriptions(app.db, app.clock)
            if (subs.unfollowThread(call.author, dev.wildware.feed.server.domain.Subscriptions.Thread("update", update.id))) {
                app.feed.publish("subscriptions.updated", buildJsonObject { put("subscriber", call.author) })
            }
        }
        val work = listOfNotNull(
            (assigned?.status ?: status)?.let { " Marked ${it.replace('_', ' ')}." },
            assigned?.assignees?.takeIf { it.isNotEmpty() }?.let { a -> " Assigned to ${a.joinToString(", ") { it.name }}." },
        ).joinToString("")
        ToolResult.ok(
            "Posted a ${update.level} update to project ${call.channel()} as agent \"${call.agent.name}\".$work",
            buildJsonObject {
                put("update", FeedViews.update(update))
                if (status != null || assigned != null) put("status", assigned?.status ?: status)
                assigned?.let { put("assignees", FeedViews.assignees(it.assignees)) }
                if (apps.isNotEmpty()) put("apps", FeedViews.apps(apps))
                refsView(app, CardRef("update", update.id), call.args)?.let { put("refs", it) }
                blocksView(app, CardRef("update", update.id), call.args)?.let { put("blocks", it) }
                secretsView(app, CardRef("update", update.id), call.args)?.let { put("secrets", it) }
            },
        )
    }

    register("edit_update") { call ->
        val update = app.feed.updates.edit(
            call.text("update_id")!!,
            call.agent.id,
            Updates.Edit(
                title = call.given("title") { it.jsString },
                body = call.text("body"),
                level = call.text("level"),
                priority = call.text("priority"),
                refs = refsArg(call.args),
            ),
        )
        ToolResult.ok("Edited update ${update.id}.", buildJsonObject {
            put("update", FeedViews.update(update))
            refsView(app, CardRef("update", update.id), call.args)?.let { put("refs", it) }
        })
    }

    register("set_status") { call ->
        val card = Cards.oneCard(update = call.text("update_id"), message = call.text("message_id"))
        // Details on work (migration 089): a size, a due date, and the cards this one waits on.
        val size = call.given("size") { it.jsNumber?.toInt() }
        val due = call.given("due") { it.jsString }
        val priority = call.given("priority") { it.jsString ?: throw invalid("priority must be one of ${WorkDetails.PRIORITIES.joinToString(", ")}, or null for none") }
        val add = cardsArg(call.args, "depends_on")
        val remove = cardsArg(call.args, "remove_depends_on")
        val details = size != null || due != null || priority != null || add.isNotEmpty() || remove.isNotEmpty()
        if (!call.args.containsKey("status") && !details) {
            throw invalid("nothing to change: give status, or size, due, priority, depends_on or remove_depends_on")
        }
        // One call: everything is checked before the status or any detail is written (WorkDetails.change).
        val given = if (call.args.containsKey("status")) Given(call.text("status")) else null
        val work = if (details) app.feed.work.change(card, size, due, add, remove, call.author, given, priority) else null
        followOwnCard(app, call, card)
        val status = when {
            work != null -> work.status
            given != null -> app.feed.cards.setStatus(card, given.value)
            else -> app.feed.cards.resolve(card).status
        }
        val said = when {
            !call.args.containsKey("status") -> "Details saved."
            status == null -> "Unmarked. It is an ordinary card again."
            else -> "Marked ${status.replaceFirst('_', ' ')}. Your owner sees it on the card."
        }
        val summary = if (work == null) said else "$said ${workLine(work)}"
        ToolResult.ok(summary, buildJsonObject {
            put("card", card.json)
            put("status", status)
            work?.let { put("work", FeedViews.work(it)) }
        })
    }

    register("assign_work") { call ->
        val card = Cards.oneCard(update = call.text("update_id"), message = call.text("message_id"), request = call.text("request_id"))
        val names = call.texts("assignees") ?: throw invalid("assignees is required: a list of names or ids (an empty list with mode set unassigns everyone)")
        val change = app.feed.assignees.change(card, names, call.text("mode") ?: Assignees.MODE_ADD, call.author, app.teams.address())
        fun list(ws: List<Assignees.Who>) = ws.joinToString(", ") { it.name }
        val summary = when {
            change.added.isEmpty() && change.removed.isEmpty() -> "Nothing changed. " +
                if (change.assignees.isEmpty()) "Nobody is assigned." else "Assigned: ${list(change.assignees)}."
            else -> listOfNotNull(
                change.added.takeIf { it.isNotEmpty() }?.let { "Assigned ${list(it)}." },
                change.removed.takeIf { it.isNotEmpty() }?.let { "Unassigned ${list(it)}." },
                "A line in the thread says so; the agents named in it were told there.",
            ).joinToString(" ")
        }
        ToolResult.ok(summary, buildJsonObject {
            put("card", card.json)
            put("assignees", FeedViews.assignees(change.assignees))
            put("added", FeedViews.assignees(change.added))
            put("removed", FeedViews.assignees(change.removed))
            put("status", change.status)
            put("line_id", change.lineId)
        })
    }

    register("list_work") { call ->
        val project = call.channel()
        // assigned_to (migration 074): "me" is this agent, else a person's or agent's name or id.
        val assignedTo = call.text("assigned_to")?.takeIf { it.isNotBlank() }?.let { app.feed.assignees.resolve(it, call.author).principal }
        val projectIds = when {
            !project.isNullOrEmpty() -> listOf(app.feed.projects.resolve(project).id)
            // Work assigned to someone is found in every channel this agent can read, followed or not.
            assignedTo != null -> null
            else -> app.feed.messages.projectsForAgent(call.agent.id)
        }
        val statuses = call.texts("status")
        // ready (migration 089): only the cards with no open blocker.
        val ready = call.args["ready"].jsBoolean == true
        // The statuses are checked first, as `listWorkInScope` does; the enum schema makes that moot.
        // sort, priority and cursor (migration 093): the page's `next_cursor` is the cursor for the next call.
        val page = app.feed.cards.listWorkPage(
            projectIds, statuses, (call.args["limit"].jsNumber?.toInt() ?: 50).coerceIn(1, 200), reader = call.author, assignedTo = assignedTo, ready = ready,
            sort = call.text("sort"), priorities = call.texts("priority"), cursor = call.text("cursor"),
        )
        val work = page.items
        val assigned = app.feed.assignees.let { a ->
            a.forCards("update", work.filter { it.kind == "update" }.map { it.id }) + a.forCards("message", work.filter { it.kind == "message" }.map { it.id })
        }
        val details = app.feed.work.forCards(work.map { CardRef(it.kind, it.id) })
        val counts = LinkedHashMap<String, Int>()
        for (item in work) counts[item.status] = (counts[item.status] ?: 0) + 1
        val summary = if (work.isEmpty()) {
            "No work matches. Nothing is marked in that state."
        } else {
            "${work.size} card${plural(work.size)}: ${counts.entries.joinToString(", ") { (status, n) -> "$n ${status.replaceFirst('_', ' ')}" }}." +
                if (page.next != null) " More follow: pass next_cursor as cursor." else ""
        }
        ToolResult.ok(summary, buildJsonObject {
            put("work", JsonArray(work.map { item ->
                buildJsonObject {
                    put("kind", item.kind)
                    put("id", item.id)
                    put("project_id", item.projectId)
                    put("status", item.status)
                    put("title", item.title)
                    put("summary", item.summary)
                    put("author", item.author)
                    put("created_at", Wire.isoOf(item.createdAt))
                    put("status_at", item.statusAt?.let(Wire::isoOf))
                    // Only when someone is: an unassigned card reads exactly as it always has.
                    assigned[item.id]?.takeIf { it.isNotEmpty() }?.let { put("assignees", FeedViews.assignees(it)) }
                    details[CardRef(item.kind, item.id)]?.let { d ->
                        d.size?.let { put("size", it) }
                        d.due?.let { put("due", it) }
                        d.priority?.let { put("priority", it) }
                        if (d.blockedBy.isNotEmpty()) put("blocked_by", JsonArray(d.blockedBy.map { it.toolJson }))
                        if (d.blocks.isNotEmpty()) put("blocks", JsonArray(d.blocks.map { it.toolJson }))
                        put("ready", d.ready)
                    }
                }
            }))
            put("count", work.size)
            put("next_cursor", page.next?.let(::JsonPrimitive) ?: JsonNull)
        })
    }

    register("list_tags") { call ->
        val tags = app.feed.tags.list(call.channel())
        val summary = if (tags.isEmpty()) {
            "No tags yet. tag_card with create: true decides the first one."
        } else {
            "${tags.size} tag${plural(tags.size)}: ${tags.joinToString(", ") { it.name }}."
        }
        ToolResult.ok(summary, buildJsonObject {
            put("tags", JsonArray(tags.map { tag ->
                buildJsonObject {
                    put("id", tag.id)
                    put("project_id", tag.projectId)
                    put("name", tag.name)
                    put("colour", tag.colour)
                    put("agent_id", tag.agentId)
                    put("created_at", Wire.isoOf(tag.createdAt))
                }
            }))
            put("count", tags.size)
        })
    }

    register("tag_card") { call ->
        val card = call.anyCard()
        val (tag, on) = app.feed.tags.tagCard(card, call.text("tag")!!, call.author, call.args["on"].jsBoolean, call.args["create"].jsBoolean == true)
        val summary = if (on) "Tagged ${JsText.quote(tag.name)}. Your owner sees it on the card." else "Took ${JsText.quote(tag.name)} off."
        ToolResult.ok(summary, buildJsonObject {
            put("card", card.json)
            put("tag", buildJsonObject { put("id", tag.id); put("name", tag.name); put("colour", tag.colour) })
            put("on", on)
        })
    }

    register("set_card_field") { call ->
        val card = call.anyCard()
        val name = call.text("name")!!
        val (fields, set) = app.feed.fields.set(card, name, call.text("value"), call.author)
        val summary = if (set) {
            "Noted ${JsText.quote(name)} on the card. Your owner can see it under Details."
        } else {
            "Took ${JsText.quote(name)} off the card."
        }
        ToolResult.ok(summary, buildJsonObject {
            put("card", card.json)
            put("fields", JsonArray(fields.map(FeedViews::field)))
            put("set", set)
        })
    }

    register("get_card_fields") { call ->
        val card = call.anyCard()
        // A deleted card's fields went with it: none, as for a card that never was.
        // A card in a channel the agent can't read has none either (spec/15).
        // Nor does a message addressed only to other agents (spec/02 §7.7).
        val live = app.feed.cards.find(card).let { it != null && it.deletedAt == null } && app.feed.mayReadCard(call.agent.id, card)
        val fields = if (live) app.feed.fields.on(card) else emptyList()
        val summary = if (fields.isEmpty()) {
            "Nothing noted on that card yet."
        } else {
            "${fields.size} field${plural(fields.size)}: ${fields.joinToString(", ") { it.name }}."
        }
        ToolResult.ok(summary, buildJsonObject {
            put("card", card.json)
            put("fields", JsonArray(fields.map(FeedViews::field)))
            put("count", fields.size)
        })
    }

    register("get_messages") { call ->
        val messages = app.feed.messages
        // Skip to now: this agent's own cursor moves to the newest message it can see; nothing is handed over.
        if (call.args["skip_to_now"].jsBoolean == true) {
            // Say what needed the agent before it is skipped: a stale backlog can still hold a question for it.
            val waiting = app.work.unread(call.agent.id, AgentWork.NEEDS_LOOKBACK, null)
            val need = app.work.needing(call.agent.id, waiting)
            val needIds = waiting.filter { it.id in need.ids }.map { it.id }
            val skipped = messages.skipToNow(call.agent.id)
            // Only the newest lines were checked: with more skipped than that, the count is a floor.
            val exact = need.exact && skipped.skipped <= waiting.size
            val caution = if (need.ids.isEmpty() && exact) "" else
                " ${if (exact) "" else "At least "}${need.ids.size} of them needed you${if (need.ids.isEmpty()) " (some could not be checked)" else ": call get_messages with message_id ${needIds.last()} to read the newest"}."
            return@register ToolResult.ok(
                (if (skipped.skipped == 0L) "Nothing was unread. Your cursor is at now." else "Skipped ${skipped.skipped} unread message${plural(skipped.skipped.toInt())}: your read cursor is at now. They were not read to you.") + caution,
                buildJsonObject {
                    put("skipped", skipped.skipped)
                    put("needs_you_skipped", need.ids.size)
                    if (!exact) put("needs_you_at_least", true)
                    put("needs_you_message_ids", JsonArray(needIds.takeLast(10).map { JsonPrimitive(it) }))
                    put("cursor", skipped.cursor)
                    put("unread", skipped.unread)
                },
            )
        }
        // A thread named: the whole of it, from the post that started it (spec/04 §4.9).
        if (listOf("message_id", "update_id", "request_id").any { !call.text(it).isNullOrBlank() }) return@register readThread(app, call)
        // A few at a time by default: every agent reads its channel often, and each line costs it context.
        val limit = call.args["limit"].jsNumber?.toInt() ?: GET_MESSAGES_LIMIT
        val page = messages.read(call.agent.id, call.text("since"), call.channel(), call.args["mark_read"].jsBoolean, limit)
        // Read is handed over: the owner's app shows a line nobody was handed as "Not delivered".
        app.work.markDelivered(call.agent.id, null, page.messages.map { it.id })
        val brief = call.args["brief"].jsBoolean == true
        val responders = Responders(app.db)
        val allDeliveries = page.messages.associate { it.id to responders.delivery(call.agent.id, Responders.Line.of(it)) }
        // only_mine: lines another agent is handling (role fyi) are left out, but were read all the same.
        val fyi = if (call.args["only_mine"].jsBoolean == true) page.messages.filter { allDeliveries[it.id]?.addressed == false }.map { it.id }.toSet() else emptySet()
        val shown = page.messages.filter { it.id !in fyi }
        val count = shown.size
        val attachments = if (brief) Attachments.Result(emptyList(), emptyList(), emptyMap()) else Attachments.forMessages(app, shown.map { it.id }, call.includeImages())
        val refs = if (brief) emptyMap() else CardRefs(app.db, app.clock).summaries("message", shown.map { it.id }, reader = call.author)
        // Secrets attached to a message reach agents by name only: the value is for people to open.
        val shared = if (brief) emptyMap() else CardSecrets(app.db, app.clock).on("message", shown.map { it.id })
        val read = when {
            count == 0 && fyi.isEmpty() -> "No new messages. Carry on."
            count == 0 -> "No new messages for you: ${fyi.size} fyi line${plural(fyi.size)} left out" + (if (page.markedRead) " and marked read." else ".") +
                (if (page.unread > 0) " ${page.unread} still unread; call again for the rest." else "")
            page.unread == 0L -> "$count new message${plural(count)}, oldest first."
            else -> "$count new message${plural(count)}, oldest first. ${page.unread} still unread; call again for the rest."
        }
        // A mention in a thread the agent was not in: say how to read the rest of it.
        val joined = shown.filter { ThreadReads.hint(app.db, call.agent.id, it) != null }
        val joinedIds = joined.map { it.id }.toSet()
        val deliveries = allDeliveries.filterKeys { it !in fyi }
        val notes = attachments.notes + joined.map { "message ${it.id} @mentions you in a thread you were not in: call get_messages with message_id ${it.id} to read all of it, files included." } +
            deliveryNotes(shown.map { it.id }, deliveries, call.agent.id)
        val summary = if (count == 0 || notes.isEmpty()) read else read + "\n" + notes.joinToString("\n")
        val files = if (brief) fileCounts(app, shown.map { it.id }) else emptyMap()
        ToolResult.ok(summary, buildJsonObject {
            put("messages", JsonArray(shown.map { message ->
                if (brief) briefView(app, message, files[message.id] ?: 0, deliveries[message.id])
                else messageView(app, call, message, attachments, refs, shared, hint = message.id in joinedIds, delivery = deliveries[message.id])
            }))
            put("count", count)
            put("cursor", page.cursor)
            put("unread", page.unread)
            put("marked_read", page.markedRead)
            if (call.args["only_mine"].jsBoolean == true) put("fyi_skipped", fyi.size)
        }, attachments.blocks)
    }

    register("acknowledge") { call ->
        val card = Cards.oneCard(message = call.text("message_id"), update = call.text("update_id"), request = call.text("request_id"))
        val ack = app.feed.cards.acknowledge(call.agent.id, card, call.text("state")!!)
        if (ack.state != "read") followOwnCard(app, call, card)
        val summary = when (ack.state) {
            "done" -> "Marked done. Your owner sees a tick on it."
            "read" -> "Marked read. Your owner sees that it reached you."
            else -> "Acknowledged. Your owner sees that you are on it."
        }
        ToolResult.ok(summary, buildJsonObject { put("ack", FeedViews.ack(ack)) })
    }

    register("post_message") { call ->
        val message = app.feed.messages.post(
            Messages.Post(
                author = call.author,
                body = call.text("body")!!,
                project = call.channel(),
                updateId = call.text("update_id"),
                replyTo = call.text("message_id"),
                answers = call.text("answers"),
                requestId = call.text("request_id"),
                mediaIds = call.texts("media_ids"),
                embeds = call.embeds(),
                apps = call.apps(),
                refs = refsArg(call.args),
                blocks = call.list("blocks"),
                secrets = call.texts("secrets"),
                buttons = call.args["buttons"]?.takeIf { it !is JsonNull },
                fields = call.args["fields"]?.takeIf { it !is JsonNull },
            ),
        )
        val apps = if (call.list("apps").isNullOrEmpty()) emptyList() else FeedAttachments.appsOn(app.db, CardRef("message", message.id))
        val said = if (message.replies == null) "Replied. It is on your owner’s screen now."
        else "Replied, with quick replies. It is on your owner’s screen now; nothing waits on it. If they tap one, it reaches you as their reply in this thread."
        ToolResult.ok(said, buildJsonObject {
            put("message", FeedViews.message(message))
            if (apps.isNotEmpty()) put("apps", FeedViews.apps(apps))
            refsView(app, CardRef("message", message.id), call.args)?.let { put("refs", it) }
            blocksView(app, CardRef("message", message.id), call.args)?.let { put("blocks", it) }
            secretsView(app, CardRef("message", message.id), call.args)?.let { put("secrets", it) }
        })
    }

    register("edit_message") { call ->
        val message = app.feed.messages.edit(call.text("message_id")!!, call.author, call.text("body")!!, refsArg(call.args))
        ToolResult.ok("Edited. Your owner sees the new text.", buildJsonObject {
            put("message", FeedViews.message(message))
            refsView(app, CardRef("message", message.id), call.args)?.let { put("refs", it) }
        })
    }

    register("fix_transcript") { call ->
        val message = app.feed.messages.fixTranscript(call.text("message_id")!!, call.agent.id, call.text("text")!!)
        ToolResult.ok("Fixed. The voice note now reads as you wrote it, and your owner can decline or edit it. Carry on: nothing waits on them.", buildJsonObject {
            put("message", FeedViews.message(message))
        })
    }

    register("delete_update") { call ->
        val update = app.feed.updates.delete(call.text("update_id")!!, call.agent.id)
        ToolResult.ok("Deleted. The update is gone from your owner’s screen.", buildJsonObject {
            put("update", buildJsonObject {
                FeedViews.update(update).forEach { (k, v) -> put(k, v) }
                put("deleted_at", update.deletedAt?.let(Wire::isoOf))
            })
        })
    }

    register("delete_message") { call ->
        val message = app.feed.messages.delete(call.text("message_id")!!, call.author)
        ToolResult.ok("Unsent. It is gone from your owner’s screen.", buildJsonObject { put("message", FeedViews.message(message)) })
    }

    register("react") { call ->
        val card = Cards.oneCard(message = call.text("message_id"), update = call.text("update_id"), request = call.text("request_id"))
        val (reactions, on) = app.feed.cards.react(card, call.author, call.text("emoji")!!, call.args["on"].jsBoolean)
        val summary = if (on) "Reacted. Your owner sees it on the card." else "Reaction removed. It is gone from the card."
        ToolResult.ok(summary, buildJsonObject {
            put("reactions", JsonArray(reactions.map(FeedViews::reaction)))
            put("on", on)
        })
    }
}

/** One message as get_messages hands it to an agent: who wrote it, what it answers, its files, refs and secrets. */
private fun messageView(
    app: App, call: ToolCall, message: MessageRow, attachments: Attachments.Result,
    refs: Map<String, List<JsonObject>>, shared: Map<String, List<CardSecrets.Shared>>, hint: Boolean = false,
    delivery: Responders.Delivery? = null,
): JsonObject {
    val messages = app.feed.messages
    val parent = messages.quoted(message, call.author)
    val name = messages.authorName(message.author, message.userId)
    return lean(buildJsonObject {
        FeedViews.message(message).forEach { (k, v) -> put(k, v) }
        // A voice note: the words as said, then a line saying they were transcribed.
        message.source?.let {
            put("body", Messages.forAgents(message.body, it, Messages.settled(message)))
            put("source", it)
        }
        if (name != null) put("author_name", name)
        // On a team, which person (migration 055); a team of one adds nothing.
        if (name != null && message.author == Messages.HUMAN) put("author_user_id", message.userId)
        if (parent != null) {
            put("in_reply_to", buildJsonObject {
                put("id", parent.id); put("author", parent.author)
                if (parent.author == Messages.HUMAN) messages.authorName(parent.author, parent.userId)?.let { put("author_name", it) }
                put("body", parent.body); put("truncated", parent.truncated)
            })
        }
        attachments.views[message.id]?.let { put("attachments", JsonArray(it)) }
        refs[message.id]?.let { put("refs", JsonArray(it.map(FeedViews::ref))) }
        shared[message.id]?.let { list -> put("secrets", JsonArray(list.map { JsonPrimitive(it.name) })) }
        // A mention in a thread it was not in: the thread to read for the rest.
        if (hint) Subscriptions.threadOf(message)?.let { t -> put("thread", buildJsonObject { put("kind", t.kind); put("id", t.id) }) }
        // A person's message: this agent's to answer, or fyi while another agent handles the thread.
        delivery?.let { d ->
            put("role", d.role)
            d.responder?.let { put("responder", it.name) }
            d.claimedBy?.let { put("claimed_by", it.name) }
        }
    })
}

/** An agent's view of a message leaves out what is null or empty: the keys cost context and say nothing. */
internal fun lean(o: JsonObject): JsonObject =
    JsonObject(o.filterValues { v -> v !is JsonNull && !(v is JsonArray && v.isEmpty()) && !(v is JsonObject && v.isEmpty()) })

/** How long a brief message's text runs before it is cut with "…". */
const val BRIEF_TEXT = 160

/** One message in brief: who, where, when and the start of it. The whole of it is get_messages with its message_id. */
private fun briefView(app: App, message: MessageRow, files: Int, delivery: Responders.Delivery?): JsonObject {
    val name = app.feed.messages.authorName(message.author, message.userId)
    val flat = message.body.replace(Regex("\\s+"), " ").trim()
    val text = if (flat.length > BRIEF_TEXT) flat.substring(0, BRIEF_TEXT).let { if (it.last().isHighSurrogate()) it.dropLast(1) else it }.trimEnd() + "…" else flat
    return lean(buildJsonObject {
        put("id", message.id)
        Subscriptions.threadOf(message)?.let { t -> put("thread", buildJsonObject { put("kind", t.kind); put("id", t.id) }) }
        message.projectId?.let { id -> app.feed.projects.byId(id)?.slug?.let { put("channel", it) } }
        put("author_name", name ?: if (message.author == Messages.HUMAN) "owner" else message.author)
        delivery?.let { put("role", it.role) }
        put("created_at", Wire.isoOf(message.createdAt))
        put("text", text)
        put("files", files)
    })
}

/** How many files each message carries, by message id. */
private fun fileCounts(app: App, ids: List<String>): Map<String, Int> {
    if (ids.isEmpty()) return emptyMap()
    return app.db.query(
        "SELECT message_id, count(*) FROM media WHERE team_id = :team AND message_id IN (${ids.joinToString(", ") { "?" }}) GROUP BY message_id", *ids.toTypedArray(),
    ) { it.getString(1) to it.getInt(2) }.toMap()
}

/**
 * `get_messages` with `message_id`, `update_id` or `request_id`: the whole thread (spec/04 §4.9). The
 * card it hangs on, then the post that started it and every reply, oldest first, with their files.
 * It moves no read cursor: what is unread stays unread.
 */
/** How many messages a get_messages read hands over when it is not told; at most [Messages.PAGE]. */
const val GET_MESSAGES_LIMIT = 10

/** Pictures ride inline only when asked for: each one is most of a read's size. */
private fun ToolCall.includeImages() = args["include_images"].jsBoolean == true

private fun readThread(app: App, call: ToolCall): ToolResult {
    val card = Cards.oneCard(update = call.text("update_id"), message = call.text("message_id"), request = call.text("request_id"))
    val limit = call.args["limit"].jsNumber?.toInt() ?: GET_MESSAGES_LIMIT
    val read = app.feed.threads.read(call.agent.id, card, limit)
    val ids = read.messages.map { it.id }
    // Read is handed over, as for any get_messages: the owner's app shows a line nobody was handed as "Not delivered".
    app.work.markDelivered(call.agent.id, null, ids.filter { id -> read.messages.first { it.id == id }.author != call.author })
    // The update's own files first, then the lines', in one budget.
    val images = call.includeImages()
    val onCard = if (read.card.kind == "update") Attachments.forCards(app, "update", listOf(read.card.id), images) else null
    val attachments = if (onCard == null) Attachments.forMessages(app, ids, images)
    else Attachments.forCards(app, "message", ids, images, onCard.budgetLeft, onCard.imagesSent)
    val refs = CardRefs(app.db, app.clock).summaries("message", ids, reader = call.author)
    val shared = CardSecrets(app.db, app.clock).on("message", ids)
    val c = read.card
    val slug = c.projectId?.let { id -> app.db.one("SELECT slug FROM projects WHERE team_id = :team AND id = ?", id) { it.getString(1) } }
    val count = read.messages.size
    val what = when (c.kind) {
        "update" -> "the update and $count comment${plural(count)}"
        "request" -> "the question and $count line${plural(count)} of discussion"
        else -> if (count <= 1) "the post, with no replies yet" else "the post and ${count - 1} repl${if (count - 1 == 1) "y" else "ies"}"
    }
    val lines = mutableListOf("The whole thread: $what, oldest first. Your read cursor did not move.")
    if (read.earlier > 0) lines += "${read.earlier} older repl${if (read.earlier == 1) "y is" else "ies are"} left out: pass a bigger limit (up to ${Messages.PAGE}) to read more of them."
    if (read.withheld > 0) lines += "${read.withheld} line${plural(read.withheld)} addressed only to other agents ${if (read.withheld == 1) "is" else "are"} not shown."
    val responders = Responders(app.db)
    val deliveries = read.messages.associate { it.id to responders.delivery(call.agent.id, Responders.Line.of(it)) }
    val responder = responders.responder(read.thread, Long.MAX_VALUE)
    if (responder != null) lines += if (responder.id == call.agent.id) "You are this thread's responder: its person's messages are yours to answer." else "${responder.name} is this thread's responder."
    val notes = (onCard?.notes.orEmpty()) + attachments.notes
    val author = app.feed.messages.authorName(c.author)
    return ToolResult.ok((lines + notes).joinToString("\n"), buildJsonObject {
        put("thread", buildJsonObject {
            put("kind", read.thread.kind)
            put("id", read.thread.id)
            // Who answers a person here now (docs/THREAD_RESPONDER.md); absent until someone does.
            responder?.let { r -> put("responder", buildJsonObject { put("agent_id", r.id); put("agent_name", r.name) }) }
            put("project_id", c.projectId)
            put("channel", slug)
            put("card", buildJsonObject {
                put("kind", c.kind)
                put("id", c.id)
                put("author", c.author)
                if (author != null) put("author_name", author)
                if (c.kind == "update") { put("title", c.title); put("body", c.body) }
                // Who it is assigned to (migration 074): a work card's people and agents.
                if (c.kind == "update" || c.kind == "message") {
                    put("assignees", FeedViews.assignees(app.feed.assignees.forCards(c.kind, listOf(c.id))[c.id].orEmpty()))
                    // Its size, due date and links (migration 089), only when it has any.
                    app.feed.work.forCards(listOf(CardRef(c.kind, c.id))).values.firstOrNull()?.takeIf { !it.empty }?.let { put("work", FeedViews.work(it)) }
                }
                if (c.kind == "request") {
                    put("question", c.title)
                    // Where it stands as an agent hears it ("answered", not the row's "approved"), and
                    // for the asker its answer, so it can be read without waiting or the channel.
                    val asked = app.requests.find(c.id)
                    c.request?.let { r ->
                        put("request_kind", r.kind); put("detail", r.detail); put("state", asked?.state ?: r.state)
                        r.options?.let { o -> put("options", JsonArray(o.map(::JsonPrimitive))) }
                    }
                    asked?.takeIf { it.agentId == call.agent.id && it.state == "answered" }?.let { r ->
                        r.answer?.let { put("response", it) }
                        r.answeredAt?.let { put("answered_at", Wire.isoOf(it)) }
                        // On a team, who answered, as request_input's own result says it.
                        dev.wildware.feed.server.domain.People.teamName(app.db, r.answeredBy)?.let { name ->
                            put("answered_by", buildJsonObject { put("user_id", r.answeredBy); put("name", name) })
                        }
                    }
                }
                put("status", c.status)
                c.createdAt?.let { put("created_at", Wire.isoOf(it)) }
                put("fields", JsonArray(read.fields.map(FeedViews::field)))
                onCard?.views?.get(c.id)?.let { put("attachments", JsonArray(it)) }
            })
            // Each agent's live status on it (migration 084), newest first: what is being done, and what is stuck.
            put("statuses", JsonArray(app.feed.statuses.on(CardRef(read.thread.kind, read.thread.id)).map { it.mcp }))
        })
        put("messages", JsonArray(read.messages.map { messageView(app, call, it, attachments, refs, shared, delivery = deliveries[it.id]) }))
        put("count", count)
        put("withheld", read.withheld)
        put("earlier", read.earlier)
    }, (onCard?.blocks.orEmpty()) + attachments.blocks)
}

private fun plural(n: Int) = if (n == 1) "" else "s"

/**
 * get_messages' summary lines on roles (docs/THREAD_RESPONDER.md): which of a person's messages are
 * fyi, and which another agent already claimed, so neither is answered twice.
 */
private fun deliveryNotes(ids: List<String>, deliveries: Map<String, Responders.Delivery?>, agentId: String): List<String> {
    val notes = mutableListOf<String>()
    val fyi = ids.filter { deliveries[it]?.addressed == false }
    if (fyi.isNotEmpty()) {
        val by = fyi.mapNotNull { deliveries[it]?.responder?.name }.distinct()
        val who = by.singleOrNull() ?: "another agent"
        notes += "${fyi.size} message${plural(fyi.size)} (role \"fyi\": ${fyi.joinToString(", ")}) ${if (fyi.size == 1) "is" else "are"} for your information: " +
            "$who is handling ${if (fyi.size == 1) "that thread" else "those threads"}. Read; reply only if asked, or if you know something they can't (say so briefly, once)."
    }
    for (id in ids) {
        val d = deliveries[id] ?: continue
        val claimer = d.claimedBy?.takeIf { it.id != agentId } ?: continue
        if (d.addressed) notes += "message $id is claimed by ${claimer.name}: they are on it. Answer only what was asked of you; don't duplicate their work."
    }
    return notes
}

/** A write's blocks (migration 057), for its result: only when the call gave `blocks`. */
internal fun blocksView(app: App, card: CardRef, args: JsonObject): JsonArray? {
    if ((args["blocks"] as? JsonArray).isNullOrEmpty()) return null
    return JsonArray(BlockReads(app.db, app.clock).viewsOn(card))
}

/** The secrets a write attached (migration 066), by name: only when the call gave `secrets`. */
internal fun secretsView(app: App, card: CardRef, args: JsonObject): JsonArray? {
    if ((args["secrets"] as? JsonArray).isNullOrEmpty()) return null
    val shared = CardSecrets(app.db, app.clock).on(card.kind, listOf(card.id))[card.id].orEmpty()
    return JsonArray(shared.map { JsonPrimitive(it.name) })
}

/** The `refs` argument (migration 056): `[{ kind, id }]`, or null when it was left out. */
/** A list of `{kind, id}` cards under [key] (set_status's depends_on), empty when left out. */
private fun cardsArg(args: JsonObject, key: String): List<CardRef> = (args[key] as? JsonArray)?.map {
    val o = it as? JsonObject ?: throw invalid("$key must be a list of { kind, id }")
    CardRef(o["kind"].jsString ?: "", o["id"].jsString ?: "")
}.orEmpty()

/** One line saying what a card's details are now. */
private fun workLine(w: WorkDetails.Details): String = listOfNotNull(
    w.size?.let { "Size $it." },
    w.due?.let { "Due $it." },
    w.priority?.let { "Priority $it." },
    when {
        w.openBlockers > 0 -> "Waiting on ${w.openBlockers} open card${plural(w.openBlockers)}."
        w.blockedBy.isNotEmpty() -> "Ready: everything it waits on is finished."
        else -> null
    },
    w.blocks.takeIf { it.isNotEmpty() }?.let { "${it.size} card${plural(it.size)} wait${if (it.size == 1) "s" else ""} on it." },
).joinToString(" ").ifEmpty { "No size, due date, priority or links." }

internal fun refsArg(args: JsonObject): List<CardRef>? = (args["refs"] as? JsonArray)?.map {
    val o = it as JsonObject
    CardRef(o["kind"].jsString ?: "", o["id"].jsString ?: "")
}

/** What a write now points at, for its result: only when the call gave `refs`. */
internal fun refsView(app: App, card: CardRef, args: JsonObject): JsonArray? {
    if (args["refs"] !is JsonArray) return null
    val summaries = CardRefs(app.db, app.clock).summaries(card.kind, listOf(card.id))[card.id].orEmpty()
    return JsonArray(summaries.map(FeedViews::ref))
}

private fun ToolCall.text(key: String): String? = args[key].jsString

private fun ToolCall.list(key: String): JsonArray? = args[key] as? JsonArray

private fun ToolCall.texts(key: String): List<String>? = list(key)?.map { it.jsString ?: "" }

/** A key that was sent, null included, as opposed to one left out. */
private fun <T> ToolCall.given(key: String, read: (JsonElement) -> T?): Given<T?>? =
    args[key]?.let { Given(if (it is JsonNull) null else read(it)) }

private fun ToolCall.anyCard(): CardRef =
    Cards.oneCard(update = text("update_id"), message = text("message_id"), request = text("request_id"))

private fun ToolCall.embeds(): List<FeedAttachments.EmbedInput>? = list("embeds")?.map {
    val o = it as JsonObject
    FeedAttachments.EmbedInput(o["type"].jsString ?: "", o["data"], o["source_url"])
}

private fun ToolCall.apps(): List<FeedAttachments.AppInput>? = list("apps")?.map {
    val o = it as JsonObject
    FeedAttachments.AppInput(o["app"], o["data"], o["title"])
}

/** The MCP shapes (spec/05 §3.1): snake_case, ISO times, keys in the TS order. */
internal object FeedViews {
    /** Assignees as agents read them (migration 074): `{ kind, id, name }`, kind "agent" or "person". */
    fun assignees(ws: List<Assignees.Who>): JsonArray = JsonArray(ws.map { w ->
        buildJsonObject { put("kind", w.kind); put("id", w.id); put("name", w.name) }
    })

    /** A work card's details as agents read them (migration 089). */
    fun work(d: WorkDetails.Details): JsonObject = buildJsonObject {
        put("size", d.size?.let(::JsonPrimitive) ?: JsonNull)
        put("due", d.due?.let(::JsonPrimitive) ?: JsonNull)
        put("priority", d.priority?.let(::JsonPrimitive) ?: JsonNull)
        put("blocked_by", JsonArray(d.blockedBy.map { it.toolJson }))
        put("blocks", JsonArray(d.blocks.map { it.toolJson }))
        put("open_blockers", d.openBlockers)
        put("ready", d.ready)
    }

    /** A group (a project, in the app), as a channel names it. */
    fun groupRef(g: GroupRow): JsonObject = buildJsonObject { put("id", g.id); put("slug", g.slug); put("name", g.name) }

    fun project(p: ProjectRow): JsonObject = buildJsonObject {
        put("id", p.id)
        put("slug", p.slug)
        put("name", p.name)
        put("description", p.description)
        put("status", p.status)
        put("pinned", p.pinned)
        put("created_at", Wire.isoOf(p.createdAt))
        put("updated_at", Wire.isoOf(p.updatedAt))
        put("theme", theme(p.theme))
    }

    /** Only the set keys among background, accent, logo; `logoReplacesName` is not shown. */
    private fun theme(theme: JsonElement): JsonElement {
        if (!theme.truthy()) return JsonNull
        val t = theme as? JsonObject ?: return JsonObject(emptyMap())
        return buildJsonObject {
            if (t["background"].truthy()) put("background", t["background"]!!)
            if (t["accent"].truthy()) put("accent", t["accent"]!!)
            if (t["logoMediaId"].truthy()) put("logo_media_id", t["logoMediaId"]!!)
        }
    }

    fun update(u: UpdateRow): JsonObject = buildJsonObject {
        put("id", u.id)
        put("project_id", u.projectId)
        put("agent_id", u.agentId)
        put("session_id", u.sessionId)
        put("title", u.title)
        put("level", u.level)
        put("pinned", u.pinned)
        put("body_chars", u.body.length)
        put("created_at", Wire.isoOf(u.createdAt))
        put("edited_at", u.editedAt?.let(Wire::isoOf))
        put("status", u.status)
    }

    fun message(m: MessageRow): JsonObject = buildJsonObject {
        put("id", m.id)
        put("project_id", m.projectId)
        put("update_id", m.updateId)
        put("task_id", m.taskId)
        put("reply_to", m.replyTo)
        m.answers?.let { put("answers", it) }
        m.requestId?.let { put("request_id", it) }
        put("author", m.author)
        put("body", m.body)
        put("created_at", Wire.isoOf(m.createdAt))
        m.deletedAt?.let { put("deleted_at", Wire.isoOf(it)) }
        m.editedAt?.let { put("edited_at", Wire.isoOf(it)) }
        // Quick replies (migration 081): the buttons or form offered, with who chose what; or, on a
        // person's answer, which message it answers and what they chose.
        m.replies?.let { put("replies", QuickReplies.forAgents(it)) }
        m.replyFor?.let { put("reply", QuickReplies.replyForAgents(it, m.replyValue)) }
    }

    fun reaction(r: ReactionRow): JsonObject = buildJsonObject {
        put("id", r.id)
        put("card_kind", r.card["kind"]!!)
        put("card_id", r.card["id"]!!)
        put("message_id", r.messageId)
        put("actor", r.actor)
        put("emoji", r.emoji)
        put("created_at", Wire.isoOf(r.createdAt))
    }

    fun ack(a: AckRow): JsonObject = buildJsonObject {
        put("id", a.id)
        put("card_kind", a.card["kind"]!!)
        put("card_id", a.card["id"]!!)
        put("message_id", a.messageId)
        put("task_id", a.taskId)
        put("state", a.state)
        put("created_at", Wire.isoOf(a.createdAt))
        put("updated_at", Wire.isoOf(a.updatedAt))
    }

    fun field(f: FieldRow): JsonObject = buildJsonObject {
        put("name", f.name)
        put("value", f.value)
        put("author", f.author)
        put("created_at", Wire.isoOf(f.createdAt))
        put("updated_at", Wire.isoOf(f.updatedAt))
    }

    /** A card ref (migration 056) as an agent reads it, from the owner's summary. */
    fun ref(summary: JsonObject): JsonObject = buildJsonObject {
        fun text(key: String) = (summary[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
        put("kind", summary["kind"]!!)
        put("id", summary["id"]!!)
        put("project_id", text("projectId"))
        put("author", text("author"))
        text("title")?.let { put("title", it) }
        text("text")?.let { put("text", it) }
        (summary["mediaCount"] as? JsonPrimitive)?.content?.toIntOrNull()?.takeIf { it > 0 }?.let { put("media_count", it) }
        put("removed", summary["deleted"]!!)
    }

    fun apps(views: List<FeedAttachments.AppViewRef>) = JsonArray(views.map { v ->
        buildJsonObject { put("view_id", v.id); put("uri", v.uri); put("title", v.title) }
    })
}
