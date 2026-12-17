package dev.wildware.feed.server.domain

import dev.wildware.feed.server.db.Ulid
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Updates (spec/02 §3, spec/05 §7.4-7.5; TS `src/domain/updates.ts`). */
class Updates(private val feed: Feed) {
    private val db get() = feed.db

    class Post(
        val project: String,
        val agentId: String,
        val body: String,
        val title: String? = null,
        val level: String? = null,
        val priority: String? = null,
        val sessionId: String? = null,
        val mediaIds: List<String>? = null,
        val embeds: List<FeedAttachments.EmbedInput>? = null,
        val apps: List<FeedAttachments.AppInput>? = null,
        /** Other cards this one points at (migration 056). */
        val refs: List<CardRef>? = null,
        /** Blocks drawn on the card (migration 057), as the agent wrote them. */
        val blocks: List<kotlinx.serialization.json.JsonElement>? = null,
        /** Names of secrets attached to the card (migration 066); people open them in place. Never values. */
        val secrets: List<String>? = null,
    )

    class Edit(
        val title: Given<String?>? = null,
        val body: String? = null,
        val level: String? = null,
        val priority: String? = null,
        /** The cards it points at from now on; an empty list takes them all off. */
        val refs: List<CardRef>? = null,
    )

    /** A card in a channel this work's viewer can't read answers as missing (spec/15). */
    fun find(id: String): UpdateRow? =
        db.one("SELECT ${Rows.UPDATE} FROM updates WHERE team_id = :team AND id = ?", id) { UpdateRow(Rows.update(it)) }?.takeIf { feed.access.visible(it.projectId) }

    fun post(input: Post): UpdateRow = feed.op {
        val project = feed.projects.resolve(input.project)
        feed.access.requirePost(project.id) { notFound("no such project: ${input.project}") }
        val agentId = db.one("SELECT id FROM agents WHERE team_id = :team AND id = ?", input.agentId) { it.getString(1) }
            ?: throw notFound("no such agent: ${input.agentId}")
        val body = requiredText(input.body, "body", BODY_MAX)
        val title = optionalText(input.title, "title", TITLE_MAX)
        val sessionId = input.sessionId
        if (sessionId != null) {
            val owner = db.one("SELECT agent_id FROM sessions WHERE team_id = :team AND id = ?", sessionId) { it.getString(1) }
                ?: throw notFound("no such session: $sessionId")
            if (owner != agentId) throw invalid("session belongs to another agent")
        }
        val priority = input.priority ?: "medium"
        // The same card posted again a moment ago: the agent's MCP client resending when the server was slow
        // to answer. The first one comes back, and nothing new happens. Checked before the media, which it holds.
        if (input.embeds.isNullOrEmpty() && input.apps.isNullOrEmpty() && input.refs.isNullOrEmpty() && input.blocks.isNullOrEmpty() &&
            input.secrets.isNullOrEmpty()
        ) {
            repeatOf(agentId, project.id, title, body, input.level ?: "info", priority, input.mediaIds.orEmpty())?.let { return@op it }
        }
        val mediaIds = if (input.mediaIds.isNullOrEmpty()) emptyList() else FeedAttachments.assertAttachableToUpdate(db, input.mediaIds, agentId)
        val embeds = if (input.embeds.isNullOrEmpty()) emptyList() else FeedAttachments.checkedEmbeds(db, input.embeds)
        val apps = if (input.apps.isNullOrEmpty()) emptyList() else FeedAttachments.checkedApps(db, input.apps)
        if (priority !in PRIORITIES) throw invalid("priority must be one of: ${PRIORITIES.joinToString(", ")}")
        val refs = CardRefs(db, feed.clock).check("agent:$agentId", input.refs)
        val blocks = feed.blocks.check(input.blocks, agentId)
        val secrets = CardSecrets(db, feed.clock).check(agentId, input.secrets)

        val id = Ulid.next()
        val now = feed.now()
        db.update(
            "INSERT INTO updates (team_id, id, project_id, agent_id, session_id, title, body, level, priority, task_id, pinned, created_at, activity_at) " +
                "VALUES (:team, ?, ?, ?, ?, ?, ?, ?, ?, NULL, 0, ?, ?)",
            id, project.id, agentId, sessionId, title, body, input.level ?: "info", priority, now, now,
        )
        val update = find(id)!!
        val author = "agent:$agentId"
        if (mediaIds.isNotEmpty()) FeedAttachments.attachMedia(db, mediaIds, "update_id", id, "agent_id", agentId)
        if (embeds.isNotEmpty()) FeedAttachments.attachEmbeds(db, embeds, "update_id", id, agentId, author, feed.now())
        if (apps.isNotEmpty()) FeedAttachments.attachApps(db, apps, CardRef("update", id), agentId, author, feed.now())
        if (refs.isNotEmpty()) CardRefs(db, feed.clock).set(CardRef("update", id), refs)
        if (blocks.isNotEmpty()) feed.blocks.attach(CardRef("update", id), blocks)
        if (secrets.isNotEmpty()) CardSecrets(db, feed.clock).attach(CardRef("update", id), agentId, secrets)
        if (mediaIds.isNotEmpty()) feed.playbackNotes.checkAll(mediaIds)
        Subscriptions(db, feed.clock).run {
            // From now on: a new card never turns the channel's old history into unread.
            followProject(Subscriptions.agent(agentId), project.id)
            followThread(Subscriptions.agent(agentId), Subscriptions.Thread("update", id), project.id)
        }
        feed.publish("update.created", buildJsonObject {
            put("updateId", update.id); put("projectId", update.projectId); put("agentId", update.agentId)
        })
        update
    }

    /** This agent's card in [projectId] from the last [Messages.REPEAT_WINDOW_MS] with the same words and media, or null. */
    private fun repeatOf(agentId: String, projectId: String, title: String?, body: String, level: String, priority: String, mediaIds: List<String>): UpdateRow? {
        val first = db.one(
            "SELECT ${Rows.UPDATE} FROM updates WHERE team_id = :team AND agent_id = ? AND project_id = ? AND body = ? AND coalesce(title, '') = ? " +
                "AND level = ? AND priority = ? AND created_at >= ? AND deleted_at IS NULL ORDER BY seq DESC LIMIT 1",
            agentId, projectId, body, title.orEmpty(), level, priority, feed.now() - Messages.REPEAT_WINDOW_MS,
        ) { UpdateRow(Rows.update(it)) } ?: return null
        val held = db.query("SELECT id FROM media WHERE team_id = :team AND update_id = ?", first.id) { it.getString(1) }
        return first.takeIf { held.sorted() == mediaIds.distinct().sorted() }
    }

    /** Only the author may edit; `edited_at` is stamped whatever changed. */
    fun edit(updateId: String, agentId: String, edit: Edit): UpdateRow = feed.op {
        val update = find(updateId)
        if (update == null || update.deletedAt != null) throw notFound("no such update: $updateId")
        if (update.agentId != agentId) throw invalid("that update was posted by another agent")
        feed.access.requirePost(update.projectId) { notFound("no such update: $updateId") }
        val sets = LinkedHashMap<String, Any?>()
        sets["edited_at"] = feed.now()
        edit.title?.let { sets["title"] = optionalText(it.value, "title", TITLE_MAX) }
        edit.body?.let { sets["body"] = requiredText(it, "body", BODY_MAX) }
        edit.level?.let {
            if (it !in LEVELS) throw invalid("level must be one of: ${LEVELS.joinToString(", ")}")
            sets["level"] = it
        }
        edit.priority?.let {
            if (it !in PRIORITIES) throw invalid("priority must be one of: ${PRIORITIES.joinToString(", ")}")
            sets["priority"] = it
        }
        val card = CardRef("update", update.id)
        val cardRefs = CardRefs(db, feed.clock)
        val refs = edit.refs?.let { cardRefs.check("agent:$agentId", it, self = card, kept = cardRefs.on(card)) }
        if (sets.size == 1 && refs == null) throw invalid("an edit must change the title, the body, the level or the priority")
        db.update(
            "UPDATE updates SET ${sets.keys.joinToString(", ") { "$it = ?" }} WHERE team_id = :team AND id = ? AND deleted_at IS NULL",
            *sets.values.toTypedArray(), update.id,
        )
        if (refs != null) cardRefs.set(card, refs)
        val saved = find(update.id)!!
        feed.publish("update.updated", buildJsonObject {
            put("updateId", saved.id); put("projectId", saved.projectId); put("pinned", saved.pinned)
        })
        saved
    }

    /**
     * Delete, for real, and quiet when it already is (docs/DELETES.md): its words, everything on it
     * and its comments are wiped ([Wipe]); only tombstone rows stay. An agent ([agentId])
     * may delete only its own; the owner ([agentId] null) any. Already deleted is a quiet success
     * only for someone who could have deleted it.
     */
    fun delete(updateId: String, agentId: String? = null): UpdateRow = feed.op {
        val update = find(updateId) ?: throw notFound("no such update: $updateId")
        feed.access.requirePost(update.projectId) { notFound("no such update: $updateId") }
        if (agentId != null && update.agentId != agentId) throw invalid("that update was posted by another agent")
        if (update.deletedAt != null) return@op update
        val at = feed.now()
        db.update("UPDATE updates SET deleted_at = ? WHERE team_id = :team AND id = ? AND deleted_at IS NULL", at, update.id)
        val leaving = feed.work.leaving(CardRef("update", update.id))
        Wipe.update(db, update.id)
        // Its comments go with it, as a feed post's replies do. A question asked on it is its own card.
        val comments = db.query(
            "SELECT id FROM messages WHERE team_id = :team AND update_id = ? AND request_id IS NULL AND deleted_at IS NULL ORDER BY seq ASC", update.id,
        ) { it.getString(1) }
        for (id in comments) {
            db.update("UPDATE messages SET deleted_at = ? WHERE team_id = :team AND id = ? AND deleted_at IS NULL", at, id)
            Wipe.message(db, id)
        }
        feed.publish("update.deleted", buildJsonObject { put("updateId", update.id); put("projectId", update.projectId) })
        // The work it was linked to lost a link (migration 089); a card it last held up is ready.
        feed.work.left(leaving)
        find(update.id)!!
    }

    fun setPinned(updateId: String, pinned: Boolean): UpdateRow = feed.op {
        feed.cards.pin(CardRef("update", updateId), pinned)
        find(updateId)!!
    }

    companion object {
        const val BODY_MAX = 100_000
        const val TITLE_MAX = 200
        val LEVELS = listOf("info", "success", "warn", "error")
        /** `critical` pages the owner's phones through Do Not Disturb, on a phone that turned critical alerts on. */
        val PRIORITIES = listOf("low", "medium", "high", "critical")
    }
}
