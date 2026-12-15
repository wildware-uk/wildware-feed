package dev.wildware.feed.server.domain

import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.db.Ulid
import dev.wildware.feed.server.events.Bus
import dev.wildware.feed.server.http.Wire
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * One owner request, as `toRequest` (TS `src/domain/requests.ts:892`) shapes it. [json] is the wire
 * form, in its key order (spec/03 §1.7); the properties read it back.
 */
class OwnerRequest(val json: JsonObject) {
    private fun s(key: String) = (json[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
    private fun l(key: String) = s(key)?.toLong()

    val id get() = s("id")!!
    val agentId get() = s("agentId")!!
    val projectId get() = s("projectId")
    val updateId get() = s("updateId")
    val messageId get() = s("messageId")
    val kind get() = s("kind")!!
    val question get() = s("question")!!
    val detail get() = s("detail")
    val options: List<String>? get() = (json["options"] as? JsonArray)?.map { (it as JsonPrimitive).content }
    val config: JsonObject? get() = json["config"] as? JsonObject
    val state get() = s("state")!!
    val expiresAt get() = l("expiresAt")!!
    val answeredAt get() = l("answeredAt")
    val answer: JsonObject? get() = json["answer"] as? JsonObject
    val editedAt get() = l("editedAt")
    /** Reads leave out "medium", so a request with none is medium. */
    val priority get() = s("priority") ?: "medium"

    /** The secret a `request_secret_access` card asks to use, or null for any other question. */
    val secretAccessName: String? get() = ((config?.get("secretAccess") as? JsonObject)?.get("name") as? JsonPrimitive)?.content

    /** Who answered (migration 055): reads leave out the founder, so an answered one without it is theirs. */
    val answeredBy: String? get() = s("answeredBy") ?: People.FOUNDER.takeIf { state == "answered" }
}

/** What a wait hands back, whichever tool called it (TS `RequestResult`). */
data class RequestResult(val state: String, val request: OwnerRequest, val response: JsonObject? = null, val answeredAt: Long = 0)

/** What `request_input` asks for, after the MCP schema has checked the types. */
data class NewRequest(
    val kind: String,
    val question: String,
    val detail: String? = null,
    val options: List<String>? = null,
    val placeholder: String? = null,
    val multiline: Boolean? = null,
    val label: String? = null,
    val default: String? = null,
    val min: Double? = null,
    val max: Double? = null,
    val project: String? = null,
    val update: String? = null,
    val message: String? = null,
    val timeoutS: Double? = null,
    /** How much it needs the owner now (migration 049); `critical` pages their phones. */
    val priority: String? = null,
    val mediaIds: List<String>? = null,
    /** In the order JavaScript would walk the object (integer-like keys first). */
    val optionMedia: List<Pair<String, String>>? = null,
    val embeds: List<NewEmbed>? = null,
    /** For kind "secret" (`request_secret`): the name the value will be stored under. */
    val secretName: String? = null,
    /**
     * For kind "secret" asked with `fields`: every secret the one card asks for, checked by
     * [Secrets.checkRequestableFields]. [secretName] is then the first one's name, for older apps.
     */
    val secretFields: List<Secrets.Field>? = null,
    /** Other cards the question points at (migration 056), shown inside it. */
    val refs: List<CardRef>? = null,
    /** Blocks drawn on the question (migration 057), as the agent wrote them. */
    val blocks: List<JsonElement>? = null,
    /** The feedback this question asks the owner to send (migration 067); set by the server, never by an agent. */
    val feedbackId: String? = null,
    /**
     * For a `request_secret_access` confirm: the secret asked for, as [Secrets.accessCard] shapes it.
     * Set by the server, never by an agent. A yes then shares that secret ([Secrets.answerAccess]).
     */
    val secretAccess: JsonObject? = null,
    /**
     * For kind "form": several fields on one card, as the agent wrote them (checked by
     * [FormFields.check]). The options are then its action buttons, "Submit" when it names none.
     */
    val fields: JsonArray? = null,
)

data class NewEmbed(val type: String, val data: JsonElement?, val sourceUrl: String?)

/** An `edit_request`. A `*Given` flag false means the field was left out; a null value clears it. */
data class RequestEdit(
    val question: String? = null,
    val detailGiven: Boolean = false,
    val detail: String? = null,
    val options: List<String>? = null,
    val defaultGiven: Boolean = false,
    val default: String? = null,
    /** The cards it points at from now on; an empty list takes them all off. Null leaves them. */
    val refs: List<CardRef>? = null,
)

/**
 * Owner requests (spec/03-owner-api-requests-devices.md §1-2, spec/05-mcp.md §4, §7.28-7.31): an
 * agent asks and carries on; the answer reaches it as an answer event. The row is the state.
 *
 * Never call into this while holding the database lock: it publishes, and bus listeners (the
 * notification recorder) take the database lock under the bus lock.
 */
class Requests(
    private val db: Database,
    private val bus: Bus,
    private val reads: Reads,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    // ---- asking and reading back -----------------------------------------------------------------

    /**
     * Ask, and return at once: the request is pending, and the answer reaches the agent later as an
     * answer event. Nothing waits here, so an agent that asked keeps answering its threads.
     */
    fun requestInput(agentId: String, input: NewRequest): RequestResult = resultFor(create(agentId, input).first)

    /** Where one of the agent's own requests stands right now, timing it out if it is due. Never waits. */
    fun status(requestId: String, agentId: String): RequestResult = resultFor(expireIfDue(own(requestId, agentId)))

    /** Write the row and announce it; returns the request and the seq of `request.created`. */
    fun create(agentId: String, input: NewRequest): Pair<OwnerRequest, Long> {
        val kind = assertKind(input.kind)
        val question = requiredText(input.question, "question", QUESTION_MAX_LENGTH)
        val detail = optionalText(input.detail, "detail", DETAIL_MAX_LENGTH)
        // A form with fields needs no buttons named: it gets one Submit.
        val options = assertOptions(kind, if (kind == "form" && input.fields != null && input.options.isNullOrEmpty()) listOf(FORM_SUBMIT) else input.options)
        val baseConfig = assertConfig(kind, options, input)
        val anchor = anchor(input)
        // Asking needs Post on the channel (spec/15); one the agent can't read is missing.
        ChannelAccess(db, clock).requirePost(anchor.projectId) {
            notFound(input.message?.let { "no such message: $it" } ?: input.update?.let { "no such update: $it" } ?: "no such project: ${input.project}")
        }
        val timeoutS = assertTimeout(input.timeoutS)
        val priority = input.priority ?: "medium"
        if (priority !in Updates.PRIORITIES) throw invalid("priority must be one of: ${Updates.PRIORITIES.joinToString(", ")}")

        val author = "agent:$agentId"
        val mediaIds = if (!input.mediaIds.isNullOrEmpty()) assertAttachable(input.mediaIds, author).toMutableList() else mutableListOf()
        val embeds = if (!input.embeds.isNullOrEmpty()) checkedEmbeds(input.embeds) else emptyList()
        val optionMedia = checkedOptionMedia(kind, options, input.optionMedia, author)
        if (optionMedia != null) {
            val pictures = optionMedia.map { it.second }
            if (pictures.any { it in mediaIds }) throw invalid("a picture on an option cannot also be in media_ids")
            mediaIds.addAll(pictures)
            if (mediaIds.size > MEDIA_PER_UPDATE_MAX) {
                throw invalid("a request may carry at most $MEDIA_PER_UPDATE_MAX media items, pictures included")
            }
        }
        val config: Map<String, JsonElement>? = if (optionMedia != null) {
            LinkedHashMap(baseConfig ?: emptyMap()).apply {
                put("optionMedia", JsonObject(optionMedia.associate { (option, id) -> option to JsonPrimitive(id) }))
            }
        } else baseConfig
        val refs = CardRefs(db, clock).check(author, input.refs)
        val blockStore = Feed(db, bus, clock).blocks
        val blocks = blockStore.check(input.blocks, agentId)

        val now = clock()
        val id = Ulid.next(now)
        val row = db.one(
            "INSERT INTO approvals (team_id, id, agent_id, project_id, update_id, message_id, kind, question, detail, options, config, state, expires_at, priority) " +
                "VALUES (:team, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'pending', ?, ?) RETURNING ${Rows.APPROVAL}",
            id, agentId, anchor.projectId, anchor.updateId, anchor.messageId, kind, question, detail,
            options?.let { Wire.encode(JsonArray(it.map(::JsonPrimitive))) }, config?.let { jsonText(JsonObject(it)) },
            now + (timeoutS * 1000).toLong(), priority,
        ) { Rows.request(it) }!!

        if (mediaIds.isNotEmpty()) {
            val marks = mediaIds.joinToString(", ") { "?" }
            db.update(
                "UPDATE media SET request_id = ? WHERE team_id = :team AND id IN ($marks) AND update_id IS NULL AND message_id IS NULL " +
                    "AND request_id IS NULL AND task_id IS NULL AND (? IS NULL OR author = ?)",
                id, *mediaIds.toTypedArray(), author, author,
            )
        }
        for (embed in embeds) {
            db.update(
                "INSERT INTO embeds (team_id, id, type_id, update_id, message_id, request_id, task_id, agent_id, author, data, source_url, created_at) " +
                    "VALUES (:team, ?, ?, NULL, NULL, ?, NULL, ?, ?, ?, ?, ?)",
                Ulid.next(clock()), embed.typeId, id, agentId, author, embed.data, embed.sourceUrl, clock(),
            )
        }

        val request = OwnerRequest(row)
        if (refs.isNotEmpty()) CardRefs(db, clock).set(CardRef("request", request.id), refs)
        if (blocks.isNotEmpty()) blockStore.attach(CardRef("request", request.id), blocks)
        Subscriptions(db, clock).followThread(Subscriptions.agent(agentId), Subscriptions.Thread("request", request.id), request.projectId)
        val event = bus.publish("request.created", buildJsonObject {
            put("requestId", request.id)
            put("agentId", request.agentId)
            put("projectId", request.projectId)
            put("kind", request.kind)
        })
        return request to event.seq
    }

    // ---- settling ---------------------------------------------------------------------------------

    /** Names people for "Sam already answered this" (migration 055); set by the app. */
    var people: People? = null

    /**
     * Told of every request once it is settled (answered, dismissed, withdrawn or timed out), on the
     * settling thread and team, after `request.answered` is out. Feedback hangs off it (migration 067).
     */
    var onSettled: ((OwnerRequest, String) -> Unit)? = null

    /** A person answers (`POST /api/requests/:id/answer`); [by] is their membership. The first answer wins. */
    /** Which version of a question the person answering was shown: its editedAt, null when never edited. */
    data class Shown(val editedAt: Long?)

    /**
     * Answers [requestId] with [value]. With [shown], the answer counts only for the question as it
     * was shown: if it was edited since, the answer is refused, and an edit that lands while this
     * answer is written makes it lose too.
     */
    fun answer(requestId: String, value: JsonElement, by: String = People.FOUNDER, shown: Shown? = null): OwnerRequest {
        val request = expireIfDue(toAnswer(requestId))
        // The same person giving the same answer again is an app trying again after the reply was lost:
        // it already worked, so it says so rather than "already answered".
        if (request.state == "answered" && request.answeredBy == by && request.kind != "secret" &&
            runCatching { validateAnswer(request, value) }.getOrNull() == request.answer
        ) {
            return request
        }
        if (request.state != "pending") throw settledAlready(request)
        if (request.kind == "secret") {
            throw invalid("a secret request is answered with POST /api/requests/${request.id}/secret, so its value never sits on the request")
        }
        if (shown != null && shown.editedAt != request.editedAt) throw changedSinceShown()
        val answer = validateAnswer(request, value)
        // A yes to a secret access request shares the secret, so only [Secrets.answerAccess] gives it.
        if (request.secretAccessName != null && answer["value"]?.jsBoolean == true) {
            throw invalid("request ${request.id} asks for a secret: allowing it shares that secret, so it goes through Secrets.answerAccess")
        }
        val answerValue = answer["value"]!!
        val state = if (request.kind == "confirm" && answerValue.jsBoolean == false) "rejected" else "approved"
        val row = decide(request.id, state, scalarOf(answerValue), jsonText(answer), clock(), by, shown)
            ?: mustFind(request.id).let { now -> if (now.state == "pending") throw changedSinceShown() else throw settledAlready(now) }
        return settle(row, "answered")
    }

    /**
     * Settle a `request_secret` once [Secrets.provide] has stored the value: the answer is the
     * secret's name, never its value.
     */
    fun settleSecret(requestId: String, name: String, by: String = People.FOUNDER): OwnerRequest = announceSecret(claimSecret(requestId, name, by))

    /**
     * The first half of [settleSecret]: the request is taken (so nobody else can answer, withdraw
     * or time it out), but nobody is told yet. Then [announceSecret] once the value is stored, or
     * [releaseSecret] if storing it failed.
     */
    fun claimSecret(requestId: String, name: String, by: String = People.FOUNDER): JsonObject =
        claimSecrets(requestId, JsonPrimitive(name), name, by)

    /**
     * [claimSecret] for a request that asked with `fields`: the answer is [saved], the names stored
     * (never a value), with [skipped], the optional ones the owner left empty.
     */
    fun claimSecrets(requestId: String, saved: List<String>, skipped: List<String>, by: String = People.FOUNDER): JsonObject =
        claimSecrets(requestId, JsonArray(saved.map(::JsonPrimitive)), saved.joinToString(", "), by, skipped)

    private fun claimSecrets(requestId: String, value: JsonElement, said: String, by: String, skipped: List<String>? = null): JsonObject {
        val request = expireIfDue(toAnswer(requestId))
        if (request.kind != "secret") throw invalid("request $requestId is not asking for a secret")
        if (request.state != "pending") throw settledAlready(request)
        val answer = buildJsonObject {
            put("kind", "secret")
            put("value", value)
            if (skipped != null) put("skipped", JsonArray(skipped.map(::JsonPrimitive)))
        }
        return decide(request.id, "approved", said, jsonText(answer), clock(), by) ?: throw settledAlready(mustFind(request.id))
    }

    fun announceSecret(claimed: JsonObject): OwnerRequest = settle(claimed, "answered")

    /**
     * The first half of allowing a `request_secret_access` card: it is answered yes by [by] (so
     * nobody else can answer, withdraw or time it out), but nobody is told yet. Then
     * [announceSecret] once the secret is shared, or [releaseSecret] if sharing it failed.
     */
    fun claimAccess(requestId: String, by: String, shown: Shown? = null): JsonObject {
        val request = expireIfDue(toAnswer(requestId))
        if (request.secretAccessName == null) throw invalid("request $requestId is not asking for access to a secret")
        if (request.state != "pending") throw settledAlready(request)
        if (shown != null && shown.editedAt != request.editedAt) throw changedSinceShown()
        val answer = validateAnswer(request, JsonPrimitive(true))
        return decide(request.id, "approved", "true", jsonText(answer), clock(), by, shown)
            ?: mustFind(request.id).let { now -> if (now.state == "pending") throw changedSinceShown() else throw settledAlready(now) }
    }

    /** Undo [claimSecret]: the request waits again, as if it had never been answered. */
    fun releaseSecret(claimed: JsonObject) {
        val id = OwnerRequest(claimed).id
        db.update("UPDATE approvals SET state = 'pending', decided_value = NULL, answer = NULL, decided_at = NULL, decided_by = NULL WHERE team_id = :team AND id = ? AND state = 'approved'", id)
    }

    /** A person dismisses (`DELETE /api/requests/:id`). Not idempotent: the second is a 409. */
    fun cancel(requestId: String, by: String = People.FOUNDER): OwnerRequest {
        val request = expireIfDue(toAnswer(requestId))
        if (request.state != "pending") throw settledAlready(request)
        val row = decide(requestId, "cancelled", null, null, clock(), by) ?: throw settledAlready(mustFind(requestId))
        return settle(row, "cancelled")
    }

    /** The asking agent takes its question back. */
    fun withdraw(requestId: String, agentId: String): OwnerRequest {
        val request = expireIfDue(own(requestId, agentId))
        if (request.state != "pending") throw settledAlready(request)
        val row = decide(requestId, "withdrawn", null, null, clock()) ?: throw settledAlready(mustFind(requestId))
        return settle(row, "withdrawn")
    }

    /** The asking agent rewrites its pending question (TS `editRequest`, `requests.ts:498`). */
    fun edit(requestId: String, agentId: String, input: RequestEdit): OwnerRequest {
        val request = expireIfDue(own(requestId, agentId))
        ChannelAccess(db, clock).requirePost(request.projectId) { notFound("no such request: $requestId") }
        if (request.state != "pending") throw settledAlready(request)
        // Its words are the server's, so the card always says which secret a yes shares.
        if (request.secretAccessName != null) throw invalid("a secret access request can't be edited: withdraw it and ask again")

        val question = input.question?.let { requiredText(it, "question", QUESTION_MAX_LENGTH) }
        val detail = if (input.detailGiven) optionalText(input.detail, "detail", DETAIL_MAX_LENGTH) else null
        val optionsGiven = input.options != null
        // A feedback question's buttons are the server's (migration 067): the first sends it.
        if (optionsGiven && request.config?.containsKey("feedbackId") == true) throw invalid("a feedback question's buttons can't be changed")
        val newOptions = if (optionsGiven) assertOptions(request.kind, input.options) else null
        val options = if (optionsGiven) newOptions ?: request.options else request.options

        // config: unset (Absent), cleared (null) or a new object.
        var configGiven = false
        var config: LinkedHashMap<String, JsonElement>? = null
        val current = request.config

        if (input.defaultGiven && request.kind == "secret") throw invalid("a secret request takes no default")
        if (input.defaultGiven && FormFields.of(request.config) != null) throw invalid("a form with fields has a default on each field: withdraw it and ask again to change them")
        if (input.defaultGiven) {
            val fallback = optionalText(input.default, "default", TEXT_ANSWER_MAX_LENGTH)
            if (fallback != null) {
                if (request.kind == "multi_choice") throw invalid("a multi_choice takes no default")
                if (request.kind == "confirm" && fallback != "true" && fallback != "false") {
                    throw invalid("the default for a confirm is \"true\" or \"false\"")
                }
                if (options != null && request.kind != "form" && fallback !in options) throw invalid("the default must be one of the options")
            }
            val merged = LinkedHashMap<String, JsonElement>(current ?: emptyMap())
            if (fallback == null) merged.remove("default") else merged["default"] = JsonPrimitive(fallback)
            configGiven = true
            config = merged.takeIf { it.isNotEmpty() }
        } else if (optionsGiven && current?.containsKey("default") == true) {
            val fallback = (current["default"] as? JsonPrimitive)?.content
            if (options != null && request.kind != "form" && fallback !in options) throw invalid("the default must be one of the options")
        }

        val pictured = current?.get("optionMedia") as? JsonObject
        if (newOptions != null && pictured != null) {
            val kept = pictured.filterKeys { it in newOptions }
            if (kept.size != pictured.size) {
                val base = LinkedHashMap<String, JsonElement>(if (!configGiven) current else config ?: emptyMap())
                if (kept.isNotEmpty()) base["optionMedia"] = JsonObject(kept) else base.remove("optionMedia")
                configGiven = true
                config = base.takeIf { it.isNotEmpty() }
            }
        }

        val card = CardRef("request", request.id)
        val cardRefs = CardRefs(db, clock)
        val refs = input.refs?.let { cardRefs.check("agent:$agentId", it, self = card, kept = cardRefs.on(card)) }

        if (question == null && !input.detailGiven && !optionsGiven && !configGiven && refs == null) {
            throw invalid("an edit must change the question, the detail, the options or the default")
        }

        val sets = mutableListOf("edited_at = ?")
        val args = mutableListOf<Any?>(clock())
        if (question != null) { sets += "question = ?"; args += question }
        if (input.detailGiven) { sets += "detail = ?"; args += detail }
        if (optionsGiven) { sets += "options = ?"; args += newOptions?.let { Wire.encode(JsonArray(it.map(::JsonPrimitive))) } }
        if (configGiven) { sets += "config = ?"; args += config?.let { jsonText(JsonObject(it)) } }
        args += request.id
        val row = db.one(
            "UPDATE approvals SET ${sets.joinToString(", ")} WHERE team_id = :team AND id = ? AND state = 'pending' RETURNING ${Rows.APPROVAL}",
            *args.toTypedArray(),
        ) { Rows.request(it) } ?: throw settledAlready(mustFind(request.id))
        if (refs != null) cardRefs.set(card, refs)

        val edited = OwnerRequest(row)
        bus.publish("request.updated", buildJsonObject {
            put("requestId", edited.id)
            put("agentId", edited.agentId)
            put("projectId", edited.projectId)
        })
        return edited
    }

    /** One of an agent's own requests settled at [at] (ms), as wait_for_messages reports it. */
    data class Settled(val id: String, val state: String, val at: Long) {
        /** Where a wait that reported this one goes on from. */
        val cursor get() = SettledCursor(at, id)
    }

    /**
     * A place in an agent's settled requests, ordered by when they settled then by id: `<ms>:<id>` on
     * the wire. Two settled in the same millisecond still each get reported once.
     */
    data class SettledCursor(val at: Long, val id: String = "") {
        override fun toString() = "$at:$id"

        companion object {
            private val SHAPE = Regex("""^(\d{1,19})(?::([0-9A-Za-z]{0,40}))?$""")
            fun parse(text: String): SettledCursor? = SHAPE.matchEntire(text.trim())?.let { m ->
                m.groupValues[1].toLongOrNull()?.let { SettledCursor(it, m.groupValues[2]) }
            }
        }
    }

    /**
     * [agentId]'s own requests settled after [after], oldest first, at most [limit]: the answers a
     * wait_for_messages loop hasn't reported yet. A reopened request is pending again, so it drops out.
     */
    fun settledSince(agentId: String, after: SettledCursor, limit: Int = 50): List<Settled> = db.query(
        "SELECT id, state, decided_at FROM approvals WHERE team_id = :team AND agent_id = ? AND state <> 'pending' " +
            "AND (decided_at > ? OR (decided_at = ? AND id > ?)) ORDER BY decided_at, id LIMIT ?",
        agentId, after.at, after.at, after.id, limit,
    ) {
        val state = it.getString("state")
        Settled(it.getString("id"), if (state == "approved" || state == "rejected") "answered" else state, it.getLong("decided_at"))
    }

    /** Flip every pending request past its deadline, one `request.answered` each (the sweeper). */
    fun expireDue(): List<OwnerRequest> {
        val now = clock()
        return db.query(
            "UPDATE approvals SET state = 'timeout', decided_at = ? WHERE team_id = :team AND state = 'pending' AND expires_at <= ? RETURNING ${Rows.APPROVAL}",
            now, now,
        ) { Rows.request(it) }.map { settle(it, "timeout") }
    }

    /** A question in a channel this work's viewer can't read answers as missing (spec/15). */
    fun find(requestId: String): OwnerRequest? =
        db.one("SELECT ${Rows.APPROVAL} FROM approvals WHERE team_id = :team AND id = ?", requestId) { OwnerRequest(Rows.request(it)) }
            ?.takeIf { ChannelAccess(db, clock).visible(it.projectId) }

    private fun resultFor(request: OwnerRequest): RequestResult {
        val answer = request.answer
        return when {
            request.state == "answered" && answer != null -> RequestResult("answered", request, answer, request.answeredAt ?: 0)
            request.state in setOf("timeout", "cancelled", "withdrawn") -> RequestResult(request.state, request)
            else -> RequestResult("pending", request)
        }
    }

    private fun settle(row: JsonObject, state: String): OwnerRequest {
        val request = OwnerRequest(row)
        bus.publish("request.answered", buildJsonObject {
            put("requestId", request.id)
            put("agentId", request.agentId)
            put("state", state)
            put("settledAt", Wire.isoOf(request.answeredAt ?: clock()))
        })
        onSettled?.let { hook ->
            try {
                hook(request, state)
            } catch (e: Exception) {
                System.err.println("request settle hook failed for ${request.id}: $e")
            }
        }
        return request
    }

    /** Time out a due request where it is read; whoever settled it first wins. */
    private fun expireIfDue(request: OwnerRequest): OwnerRequest {
        if (request.state != "pending" || clock() < request.expiresAt) return request
        val row = decide(request.id, "timeout", null, null, clock()) ?: return mustFind(request.id)
        return settle(row, "timeout")
    }

    private fun decide(id: String, state: String, value: String?, answer: String?, at: Long, by: String? = null, shown: Shown? = null): JsonObject? {
        // With [shown], only while the question is still the one that was shown.
        val (version, versionArgs) = when {
            shown == null -> "" to emptyList()
            shown.editedAt == null -> " AND edited_at IS NULL" to emptyList()
            else -> " AND edited_at = ?" to listOf(shown.editedAt)
        }
        return db.one(
            "UPDATE approvals SET state = ?, decided_value = ?, answer = ?, decided_at = ?, decided_by = ? WHERE team_id = :team AND id = ? AND state = 'pending'$version RETURNING ${Rows.APPROVAL}",
            state, value, answer, at, by, id, *versionArgs.toTypedArray(),
        ) { Rows.request(it) }
    }

    private fun changedSinceShown() = conflict("This question changed after you saw it. Read it again, then answer.")

    private fun mustFind(requestId: String): OwnerRequest = find(requestId) ?: throw notFound("no such request: $requestId")

    /** [mustFind], for answering or changing it: that needs Post on its channel (spec/15). */
    private fun toAnswer(requestId: String): OwnerRequest = mustFind(requestId).also {
        ChannelAccess(db, clock).requirePost(it.projectId) { notFound("no such request: $requestId") }
    }

    private fun own(requestId: String, agentId: String): OwnerRequest {
        val request = mustFind(requestId)
        if (request.agentId != agentId) throw invalid("request belongs to another agent")
        return request
    }

    private fun settledAlready(request: OwnerRequest): DomainError {
        val said = when (request.state) {
            "answered" -> "has already been answered"
            "timeout" -> "timed out"
            "cancelled" -> "was dismissed"
            "withdrawn" -> "was withdrawn"
            else -> "is still pending"
        }
        // On a team, the second person to answer hears who was first.
        val first = people?.takeIf { request.state == "answered" && it.isTeam() }?.nameOf(request.answeredBy)
        if (first != null) return conflict("$first already answered this (request ${request.id})")
        return conflict("request ${request.id} $said")
    }

    // ---- validation -------------------------------------------------------------------------------

    private fun assertKind(kind: String): String {
        if (kind !in KINDS && kind != "secret") throw invalid("kind must be one of ${KINDS.joinToString(", ")}")
        return kind
    }

    private fun assertOptions(kind: String, options: List<String>?): List<String>? {
        if (kind !in LISTED) {
            if (!options.isNullOrEmpty()) throw invalid("a $kind request takes no options")
            return null
        }
        val list = (options ?: emptyList()).mapIndexed { i, option -> requiredText(option, "options[$i]", OPTION_MAX_LENGTH) }
        if (list.isEmpty()) throw invalid("a $kind request needs at least one option")
        if (list.size > OPTIONS_MAX) throw invalid("at most $OPTIONS_MAX options")
        if (list.toSet().size != list.size) throw invalid("options must be distinct")
        return list
    }

    private fun assertConfig(kind: String, options: List<String>?, input: NewRequest): Map<String, JsonElement>? {
        val config = LinkedHashMap<String, JsonElement>()
        optionalText(input.placeholder, "placeholder", OPTION_MAX_LENGTH)?.let {
            if (kind !in TEXTUAL) throw invalid("placeholder is for a text or form request")
            config["placeholder"] = JsonPrimitive(it)
        }
        if (input.multiline == true) {
            if (kind !in TEXTUAL) throw invalid("multiline is for a text or form request")
            config["multiline"] = JsonPrimitive(true)
        }
        optionalText(input.label, "label", OPTION_MAX_LENGTH)?.let {
            if (kind != "form") throw invalid("label names a form request’s field")
            config["label"] = JsonPrimitive(it)
        }
        optionalText(input.default, "default", TEXT_ANSWER_MAX_LENGTH)?.let { fallback ->
            if (kind == "multi_choice") throw invalid("a multi_choice takes no default")
            if (kind == "confirm" && fallback != "true" && fallback != "false") throw invalid("the default for a confirm is \"true\" or \"false\"")
            if (options != null && kind != "form" && fallback !in options) throw invalid("the default must be one of the options")
            if (kind == "secret") throw invalid("a secret request takes no default")
            config["default"] = JsonPrimitive(fallback)
        }
        input.fields?.let { raw ->
            if (kind != "form") throw invalid("fields are for a form request")
            val single = listOfNotNull(
                "placeholder".takeIf { input.placeholder != null }, "multiline".takeIf { input.multiline != null },
                "label".takeIf { input.label != null }, "default".takeIf { input.default != null },
                "min".takeIf { input.min != null }, "max".takeIf { input.max != null },
            )
            if (single.isNotEmpty()) throw invalid("a form with fields sets ${single.joinToString(", ")} on each field, not on the request")
            config["fields"] = FormFields.check(raw)
            // An app older than fields shows one box under this label: it says to update, and the
            // server refuses what that box sends, so it can't answer the form wrongly.
            config["label"] = JsonPrimitive(FormFields.OLD_APP_LABEL)
            config["placeholder"] = JsonPrimitive(FormFields.OLD_APP_PLACEHOLDER)
        }
        input.feedbackId?.let { config["feedbackId"] = JsonPrimitive(it) }
        input.secretAccess?.let {
            if (kind != "confirm") throw invalid("secretAccess is for a confirm request")
            config["secretAccess"] = it
        }
        if (kind == "secret") {
            config["secretName"] = JsonPrimitive(input.secretName ?: throw invalid("a secret request names the secret it asks for"))
            input.secretFields?.let { fields -> config["secretFields"] = JsonArray(fields.map { it.json() }) }
        } else if (input.secretName != null || input.secretFields != null) {
            throw invalid("secretName is for a secret request")
        }
        if (input.min != null || input.max != null) {
            if (kind !in TEXTUAL && kind != "multi_choice") throw invalid("min and max are for a text, form or multi_choice request")
            val ceiling = if (kind in TEXTUAL) TEXT_ANSWER_MAX_LENGTH else options?.size ?: 0
            val min = bound(input.min, "min", ceiling)
            val max = bound(input.max, "max", ceiling)
            if (min != null && max != null && min > max) throw invalid("min must not exceed max")
            if (min != null) config["min"] = Js.numberLiteral(min)
            if (max != null) config["max"] = Js.numberLiteral(max)
        }
        return config.takeIf { it.isNotEmpty() }
    }

    private fun bound(value: Double?, field: String, ceiling: Int): Double? {
        if (value == null) return null
        if (!Js.isInteger(value) || value < 0) throw invalid("$field must be a whole number")
        if (value > ceiling) throw invalid("$field must be at most $ceiling")
        return value
    }

    private fun assertTimeout(timeoutS: Double?): Double {
        if (timeoutS == null) return DEFAULT_TIMEOUT_S.toDouble()
        if (!Js.isInteger(timeoutS) || timeoutS < MIN_TIMEOUT_S || timeoutS > MAX_TIMEOUT_S) {
            throw invalid("timeout_s must be a whole number of seconds between $MIN_TIMEOUT_S and $MAX_TIMEOUT_S")
        }
        return timeoutS
    }

    private data class Anchor(val projectId: String?, val updateId: String?, val messageId: String?)

    private fun anchor(input: NewRequest): Anchor {
        val named = input.project?.takeIf { it.jsTrim().isNotEmpty() }?.let { reads.resolveProject(it) }
        val messageRef = input.message?.jsTrim()
        if (!messageRef.isNullOrEmpty()) {
            val message = db.one("SELECT id, project_id, update_id, deleted_at FROM messages WHERE team_id = :team AND id = ?", messageRef) {
                listOf(it.getString(1), it.getString(2), it.getString(3), it.getObject(4))
            }
            if (message == null || message[3] != null) throw notFound("no such message: $messageRef")
            val projectId = message[1] as String?
            if (named != null && projectId != null && named.id != projectId) {
                // One in a channel the asker can't read is missing, not "elsewhere" (spec/15).
                ChannelAccess(db, clock).requireRead(projectId) { notFound("no such message: $messageRef") }
                throw invalid("the message named belongs to a different project")
            }
            return Anchor(projectId ?: named?.id, message[2] as String?, message[0] as String)
        }
        val updateRef = input.update?.jsTrim()
        if (updateRef.isNullOrEmpty()) return Anchor(named?.id, null, null)
        val update = db.one("SELECT id, project_id FROM updates WHERE team_id = :team AND id = ?", updateRef) { it.getString(1) to it.getString(2) }
            ?: throw notFound("no such update: $updateRef")
        if (named != null && named.id != update.second) {
            ChannelAccess(db, clock).requireRead(update.second) { notFound("no such update: $updateRef") }
            throw invalid("the update named belongs to a different project")
        }
        return Anchor(update.second, update.first, null)
    }

    private class MediaRow(val author: String, val attachedTo: String?, val sha256: String, val kind: String)

    private fun media(id: String): MediaRow? = db.one(
        "SELECT author, update_id, message_id, request_id, sha256, kind FROM media WHERE team_id = :team AND id = ?", id,
    ) {
        val on = when {
            it.getString("update_id") != null -> "an update"
            it.getString("message_id") != null -> "another message"
            it.getString("request_id") != null -> "an approval"
            else -> null
        }
        MediaRow(it.getString("author"), on, it.getString("sha256"), it.getString("kind"))
    }

    /** `assertAttachableToMessage` (TS `src/domain/media.ts:374`): ids are checked, then each upload. */
    private fun assertAttachable(mediaIds: List<String>, author: String): List<String> {
        val unique = mediaIds.distinct()
        if (unique.isEmpty()) throw invalid("media_ids must name at least one upload")
        if (unique.size > MEDIA_PER_UPDATE_MAX) throw invalid("an update may carry at most $MEDIA_PER_UPDATE_MAX media items")
        for (id in unique) if (!Reads.ID.matches(id)) throw invalid("not a media id: ${jsonStringifyJs(JsonPrimitive(id))}")
        for (id in unique) {
            val media = media(id) ?: throw notFound("no such media: $id")
            if (media.author != author) throw invalid("media $id was uploaded by somebody else")
            if (media.attachedTo != null) throw invalid("media $id is already on ${media.attachedTo}")
            if (media.sha256 == "") throw invalid("media $id has no bytes yet: upload the file first")
        }
        return unique
    }

    private fun checkedOptionMedia(kind: String, options: List<String>?, given: List<Pair<String, String>>?, author: String): List<Pair<String, String>>? {
        if (given.isNullOrEmpty()) return null
        if (kind !in PICTURED) throw invalid("pictures on options are for a buttons, choice or multi_choice request")
        for ((option, _) in given) if (options == null || option !in options) throw invalid("$option is not one of the options")
        val ids = given.map { it.second }
        if (ids.toSet().size != ids.size) throw invalid("each picture may be used once")
        assertAttachable(ids, author)
        for (id in ids) if (media(id)?.kind != "image") throw invalid("media $id must be an image to go on an option")
        return given
    }

    private class CheckedEmbed(val typeId: String, val data: String, val sourceUrl: String?)

    /** `checkedEmbeds` (TS `src/domain/embeds.ts:641`). */
    private fun checkedEmbeds(embeds: List<NewEmbed>): List<CheckedEmbed> {
        if (embeds.size > EMBEDS_PER_POST_MAX) throw invalid("a post may carry at most $EMBEDS_PER_POST_MAX embeds")
        return embeds.mapIndexed { at, embed ->
            val slug = embed.type.jsTrim().lowercase()
            val typeId = db.one("SELECT id FROM embed_types WHERE team_id = :team AND slug = ?", slug) { it.getString(1) }
                ?: throw invalid("embeds[$at]: no embed type \"$slug\". Call list_embed_types to see what is registered, or register_embed_type to add it.")
            CheckedEmbed(typeId, Wire.encode(Embeds.parseData(embed.data, "embeds[$at].data")), sourceUrl(embed.sourceUrl, "embeds[$at].source_url"))
        }
    }

    /**
     * `parseSourceUrl`: an absolute http(s) URL, written back as WHATWG `URL#toString` would — the
     * common normalisations (lower-case scheme and host, `/` for an empty path, default port dropped).
     */
    private fun sourceUrl(raw: String?, field: String): String? {
        if (raw.isNullOrEmpty()) return null
        val match = Regex("^([A-Za-z][A-Za-z0-9+.-]*):(?://|\\\\\\\\)([^/?#\\\\]*)(.*)$", RegexOption.DOT_MATCHES_ALL).find(raw.jsTrim())
            ?: throw invalid("$field must be an absolute http or https URL")
        val scheme = match.groupValues[1].lowercase()
        if (scheme != "http" && scheme != "https") throw invalid("$field must be an absolute http or https URL")
        var authority = match.groupValues[2]
        val userinfo = authority.substringBeforeLast('@', "").let { if (it.isEmpty()) "" else "$it@" }
        authority = authority.substringAfterLast('@')
        var host = authority
        var port = ""
        val colon = authority.lastIndexOf(':')
        if (colon >= 0 && !authority.endsWith("]")) {
            host = authority.substring(0, colon)
            port = authority.substring(colon + 1)
            if (port.isNotEmpty() && (!port.all(Char::isDigit) || port.toLong() > 65535)) throw invalid("$field must be an absolute http or https URL")
            if (port.isNotEmpty()) port = port.toLong().toString()
            if ((scheme == "http" && port == "80") || (scheme == "https" && port == "443")) port = ""
        }
        if (host.isEmpty() || host.any { it in " <>^|%\"`{}" }) throw invalid("$field must be an absolute http or https URL")
        var rest = match.groupValues[3].replace('\\', '/')
        if (rest.isEmpty() || rest[0] == '?' || rest[0] == '#') rest = "/$rest"
        return "$scheme://$userinfo${host.lowercase()}${if (port.isEmpty()) "" else ":$port"}$rest"
    }

    /** `validateAnswer` (TS `requests.ts:703`): the answer checked against the request that asked. */
    fun validateAnswer(request: OwnerRequest, value: JsonElement): JsonObject {
        val kind = request.kind
        val config = request.config ?: JsonObject(emptyMap())
        val options = request.options ?: emptyList()
        fun configInt(key: String) = config[key]?.jsNumber
        fun n(d: Double) = Js.numberToString(d)
        fun answer(v: JsonElement) = buildJsonObject { put("kind", kind); put("value", v) }

        when (kind) {
            "secret" -> throw invalid("a secret request is answered with its own route, never with a value on the request")
            "confirm" -> {
                val b = value.jsBoolean ?: throw invalid("a confirm is answered true or false")
                return answer(JsonPrimitive(b))
            }
            "text" -> {
                val s = value.jsString ?: throw invalid("a text request is answered with a string")
                val text = s.jsTrim()
                val min = configInt("min") ?: 1.0
                val max = configInt("max") ?: TEXT_ANSWER_MAX_LENGTH.toDouble()
                if (text.length < min) throw invalid("the answer must be at least ${n(min)} characters")
                if (text.length > max) throw invalid("the answer must be at most ${n(max)} characters")
                return answer(JsonPrimitive(text))
            }
            "multi_choice" -> {
                if (value !is JsonArray) throw invalid("a multi_choice is answered with a list of options")
                for (item in value) {
                    val s = item.jsString
                    if (s == null || s !in options) throw invalid("${jsonStringifyJs(item)} is not one of the options offered")
                }
                val picked = value.map { it.jsString!! }
                if (picked.toSet().size != picked.size) throw invalid("an option was chosen twice")
                val min = configInt("min") ?: 0.0
                val max = configInt("max") ?: options.size.toDouble()
                if (picked.size < min) throw invalid("choose at least ${n(min)}")
                if (picked.size > max) throw invalid("choose at most ${n(max)}")
                return answer(JsonArray(picked.map(::JsonPrimitive)))
            }
            "form" -> {
                FormFields.of(config)?.let { fields -> return answer(FormFields.answer(fields, options, value)) }
                if (value !is JsonObject) throw invalid("a form is answered with { action, text }")
                val action = value["action"]
                val actionText = action.jsString
                if (actionText == null || actionText !in options) throw invalid("${jsonStringifyJs(action)} is not one of the actions offered")
                val raw = value["text"].jsString ?: throw invalid("a form’s text is a string")
                val text = raw.jsTrim()
                val min = configInt("min") ?: 0.0
                val max = configInt("max") ?: TEXT_ANSWER_MAX_LENGTH.toDouble()
                if (text.length < min) throw invalid("the text must be at least ${n(min)} characters")
                if (text.length > max) throw invalid("the text must be at most ${n(max)} characters")
                return answer(buildJsonObject { put("action", actionText); put("text", text) })
            }
        }
        val s = value.jsString
        if (s == null || s !in options) throw invalid("${jsonStringifyJs(value)} is not one of the options offered")
        return answer(JsonPrimitive(s))
    }

    /** The scalar `decided_value` keeps (TS `scalarOf`). */
    private fun scalarOf(value: JsonElement): String? = when {
        value.jsBoolean != null -> value.jsBoolean.toString()
        value is JsonArray -> null
        value is JsonObject -> value["action"].jsString
        else -> value.jsString
    }

    companion object {
        val KINDS = listOf("text", "confirm", "buttons", "choice", "multi_choice", "form")
        /** The one action a form with fields gets when the agent names none. */
        const val FORM_SUBMIT = "Submit"
        private val LISTED = setOf("buttons", "choice", "multi_choice", "form")
        private val TEXTUAL = setOf("text", "form")
        private val PICTURED = setOf("buttons", "choice", "multi_choice")
        const val QUESTION_MAX_LENGTH = 500
        const val DETAIL_MAX_LENGTH = 4_000
        const val OPTION_MAX_LENGTH = 200
        const val OPTIONS_MAX = 25
        const val TEXT_ANSWER_MAX_LENGTH = 10_000
        const val DEFAULT_TIMEOUT_S = 3_600
        const val MIN_TIMEOUT_S = 5
        const val MAX_TIMEOUT_S = 86_400
        const val SWEEP_INTERVAL_MS = 30_000L
        const val MEDIA_PER_UPDATE_MAX = 24
        const val EMBEDS_PER_POST_MAX = 8
    }
}

/** `optionalText`: trimmed, blank is null, at most [max] UTF-16 units. */
/** `JSON.stringify(value)`, with `undefined` for a missing value. */
internal fun jsonStringifyJs(value: JsonElement?): String = if (value == null) "undefined" else Wire.encode(Js.normalize(value))

/** `JSON.stringify` of an object built in JavaScript, for a JSON text column. */
private fun jsonText(value: JsonObject): String = Wire.encode(Js.normalize(value))
