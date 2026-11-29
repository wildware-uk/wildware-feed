package dev.wildware.feed.server.domain

import dev.wildware.feed.server.auth.SecretBox
import dev.wildware.feed.server.auth.Tokens
import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.db.Ulid
import dev.wildware.feed.server.db.bool
import dev.wildware.feed.server.db.longOrNull
import dev.wildware.feed.server.events.Bus
import dev.wildware.feed.server.http.Wire
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.sql.ResultSet

/**
 * Secrets the owner and agents share (migration 054, docs/SECRETS.md). A value is sealed at rest by
 * [box] and leaves only three ways: as the body of a single-use URL an agent was granted, to the
 * owner's reveal, or not at all. It is never in a tool result, an event, a log line or an error.
 *
 * [box] is null when SECRETS_KEY is not set: then nothing can be stored or handed over, and every
 * call that would says so with `secrets_disabled`.
 *
 * Never call into this while holding the database lock: it publishes.
 */
class Secrets(
    private val db: Database,
    private val bus: Bus,
    private val box: SecretBox?,
    private val tokenSecret: String,
    /** This work's team's address, where its secret links point. */
    private val baseUrl: () -> String,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class Secret(
        val id: String,
        val name: String,
        val note: String?,
        val allAgents: Boolean,
        val agentIds: List<String>,
        val bytes: Int,
        val createdBy: String,
        val createdAt: Long,
        val updatedAt: Long,
        val pausedAt: Long?,
        val lastUsedAt: Long?,
        /** Readers another agent added with `share_secret` (migration 083): reader id to the sharing agent's id. */
        val sharedBy: Map<String, String> = emptyMap(),
    )

    /** Who did something, for the audit: the owner on a device, an agent, or the server itself. */
    data class Actor(val kind: String, val id: String?, val name: String?) {
        companion object {
            fun owner(device: Devices.Device?) = Actor("owner", device?.id, device?.name)
            fun agent(agent: Agents.Agent) = Actor("agent", agent.id, agent.name)
            val SERVER = Actor("server", null, null)
        }
    }

    data class Grant(val name: String, val url: String, val expiresAt: Long)

    data class AuditEntry(
        val id: String,
        val secretId: String?,
        val secretName: String,
        val action: String,
        val actor: Actor,
        val detail: String?,
        val at: Long,
    )

    /** A URL that does not work, whatever the reason; the reason itself goes to the audit. */
    class Rejected : RuntimeException(
        "this secret URL is not valid: it has expired, was already used, or the secret is no longer yours to read. " +
            "Call secret_url (or create_secret_upload) again for a fresh one.",
    )

    val enabled: Boolean get() = box != null

    // ---- the owner ----------------------------------------------------------------------------

    fun list(): List<Secret> {
        val scopes = scopes()
        return db.query("SELECT * FROM secrets WHERE team_id = :team ORDER BY name") { row(it, scopes) }
    }

    fun find(id: String): Secret? = db.one("SELECT * FROM secrets WHERE team_id = :team AND id = ?", id) { row(it, scopes(id)) }

    private fun byName(name: String): Secret? = db.one("SELECT * FROM secrets WHERE team_id = :team AND name = ?", name) { row(it, null) }
        ?.let { secret -> scoped(secret, scopes(secret.id)) }

    fun create(name: String, value: ByteArray, note: String?, allAgents: Boolean, agentIds: List<String>, actor: Actor): Secret {
        val sealer = sealer()
        val clean = checkName(name)
        checkValue(value)
        val cleanNote = optionalText(note, "note", NOTE_MAX)
        val agents = checkAgents(agentIds)
        if (byName(clean) != null) throw conflict("a secret named $clean already exists")
        val now = clock()
        val id = Ulid.next(now)
        val sealed = sealer.seal(id, value)
        db.transaction {
            db.update(
                "INSERT INTO secrets (team_id, id, name, note, all_agents, key_id, wrapped_key, sealed, bytes, created_by, created_at, updated_at) " +
                    "VALUES (:team, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, clean, cleanNote, allAgents, sealed.keyId, sealed.wrappedKey, sealed.sealed, value.size, by(actor), now, now,
            )
            for (agent in agents) db.update("INSERT INTO secret_agents (team_id, secret_id, agent_id) VALUES (:team, ?, ?)", id, agent)
            audit(id, clean, "created", actor, scopeText(allAgents, agents))
        }
        changed(id, "created")
        return find(id)!!
    }

    /** A change from the owner. A null field is left as it is; [noteGiven] with a null [note] clears it. */
    fun change(
        id: String,
        actor: Actor,
        value: ByteArray? = null,
        noteGiven: Boolean = false,
        note: String? = null,
        allAgents: Boolean? = null,
        agentIds: List<String>? = null,
        paused: Boolean? = null,
    ): Secret {
        val secret = find(id) ?: throw notFound("no such secret: $id")
        if (value == null && !noteGiven && allAgents == null && agentIds == null && paused == null) {
            throw invalid("a change must set the value, the note, who may use it, or whether it is paused")
        }
        val sealed = value?.let { checkValue(it); sealer().seal(id, it) }
        val cleanNote = if (noteGiven) optionalText(note, "note", NOTE_MAX) else null
        val agents = agentIds?.let(::checkAgents)
        val now = clock()
        db.transaction {
            if (sealed != null) {
                db.update(
                    "UPDATE secrets SET key_id = ?, wrapped_key = ?, sealed = ?, bytes = ?, updated_at = ? WHERE team_id = :team AND id = ?",
                    sealed.keyId, sealed.wrappedKey, sealed.sealed, value!!.size, now, id,
                )
                audit(id, secret.name, "value_changed", actor, null)
            }
            if (noteGiven) db.update("UPDATE secrets SET note = ?, updated_at = ? WHERE team_id = :team AND id = ?", cleanNote, now, id)
            if (allAgents != null || agents != null) {
                val all = allAgents ?: secret.allAgents
                db.update("UPDATE secrets SET all_agents = ?, updated_at = ? WHERE team_id = :team AND id = ?", all, now, id)
                val named = agents ?: secret.agentIds
                if (agents != null) {
                    db.update("DELETE FROM secret_agents WHERE team_id = :team AND secret_id = ?", id)
                    // A reader an agent added and the owner kept is still that agent's share.
                    for (agent in agents) {
                        db.update("INSERT INTO secret_agents (team_id, secret_id, agent_id, shared_by) VALUES (:team, ?, ?, ?)", id, agent, secret.sharedBy[agent])
                    }
                }
                audit(id, secret.name, "scope_changed", actor, scopeText(all, named))
            }
            if (paused != null && paused != (secret.pausedAt != null)) {
                db.update("UPDATE secrets SET paused_at = ? WHERE team_id = :team AND id = ?", if (paused) now else null, id)
                audit(id, secret.name, if (paused) "paused" else "resumed", actor, null)
            }
            // Once the owner has changed it, it is the owner's: the agent that uploaded it can no
            // longer overwrite what every other reader fetches.
            if (actor.kind == "owner") db.update("UPDATE secrets SET created_by = 'owner' WHERE team_id = :team AND id = ?", id)
            // Any change of value, scope or pause makes the URLs already handed out worthless.
            if (sealed != null || allAgents != null || agents != null || paused == true) {
                db.update("DELETE FROM secret_grants WHERE team_id = :team AND secret_id = ? AND used_at IS NULL", id)
            }
        }
        changed(id, "changed")
        return find(id)!!
    }

    fun delete(id: String, actor: Actor) {
        val secret = find(id) ?: throw notFound("no such secret: $id")
        db.transaction {
            db.update("DELETE FROM secrets WHERE team_id = :team AND id = ?", id)
            audit(id, secret.name, "deleted", actor, null)
        }
        changed(id, "deleted")
    }

    /** The value for the owner's own eyes ([purpose] "reveal") or clipboard ("copy"). */
    fun reveal(id: String, purpose: String, actor: Actor): ByteArray {
        if (purpose != "reveal" && purpose != "copy") throw invalid("purpose must be reveal or copy")
        val opener = sealer()
        val secret = find(id) ?: throw notFound("no such secret: $id")
        val value = opener.open(id, sealedOf(id))
        audit(id, secret.name, if (purpose == "copy") "copied" else "revealed", actor, null)
        changed(id, "audited")
        return value
    }

    /**
     * A secret an agent attached to [card] (migration 066), for a person's eyes ([purpose] "reveal")
     * or clipboard ("copy"). [who] is the person, for the audit. A share that can no longer be opened
     * (the card or the secret is gone, the secret is paused, or the agent that shared it may no longer
     * read it) answers `secret_unavailable`, 410.
     */
    fun revealShared(card: CardRef, name: String, purpose: String, actor: Actor, who: String?): ByteArray {
        if (purpose != "reveal" && purpose != "copy") throw invalid("purpose must be reveal or copy")
        if (card.kind != "update" && card.kind != "message") throw invalid("secrets are shared on an update or a message")
        val opener = sealer()
        val shares = CardSecrets(db, clock)
        val shared = shares.find(card, name) ?: throw notFound("no secret named $name on that ${card.kind}")
        val secret = find(shared.secretId)
        if (secret == null || !shared.available || !shares.cardLive(card)) throw unavailable(name)
        val value = opener.open(secret.id, sealedOf(secret.id))
        val where = "in ${card.kind} ${card.id}" + (who?.let { ", by $it" } ?: "")
        audit(secret.id, secret.name, if (purpose == "copy") "copied" else "revealed", actor, where)
        changed(secret.id, "audited")
        return value
    }

    /** Newest first; [secretId] narrows it to one secret, deleted ones included. */
    fun audit(secretId: String? = null, limit: Int = 200): List<AuditEntry> = db.query(
        "SELECT * FROM secret_audit WHERE team_id = :team AND (? IS NULL OR secret_id = ?) ORDER BY seq DESC LIMIT ?",
        secretId, secretId, limit.coerceIn(1, 1000),
    ) {
        AuditEntry(
            it.getString("id"), it.getString("secret_id"), it.getString("secret_name"), it.getString("action"),
            Actor(it.getString("actor"), it.getString("actor_id"), it.getString("actor_name")), it.getString("detail"), it.getLong("at"),
        )
    }

    /**
     * One input on a `request_secret` card (`fields`): the name its value is stored under, what the
     * owner reads above the box ([label]) and under it ([hint]), whether the box takes several lines,
     * and whether it may be left empty. None of it is ever a value.
     */
    data class Field(
        val name: String,
        val label: String? = null,
        val hint: String? = null,
        val multiline: Boolean = false,
        val optional: Boolean = false,
    ) {
        fun json(): JsonObject = buildJsonObject {
            put("name", name)
            label?.let { put("label", it) }
            hint?.let { put("hint", it) }
            if (multiline) put("multiline", true)
            if (optional) put("optional", true)
        }
    }

    /**
     * The owner answers a `request_secret` that asks for one secret: the value is stored under the
     * name the agent asked for (replacing it if there is one), the asking agent may now read it, and
     * the request is settled with the name only. The request row never sees the value.
     */
    fun provide(requests: Requests, requestId: String, value: ByteArray, note: String?, actor: Actor, by: String = People.FOUNDER): Secret {
        val request = secretRequest(requests, requestId)
        val fields = fieldsOf(request)
        if (fields.size != 1) {
            throw invalid("request $requestId asks for ${fields.size} secrets: send them together, as values by name")
        }
        return provideAll(requests, requestId, mapOf(fields.single().name to value), note, actor, by).single()
    }

    /**
     * The owner answers a `request_secret` with every value its card asked for, by name: each is
     * stored as its own secret (new, or replacing one the asking agent may already read), shared
     * with the asking agent, and audited. All of it is checked first and all of it is written in one
     * transaction, so a bad value saves none of them. An optional field left out or empty is
     * skipped. The request is settled with the names saved, never a value.
     */
    fun provideAll(
        requests: Requests,
        requestId: String,
        values: Map<String, ByteArray>,
        note: String?,
        actor: Actor,
        by: String = People.FOUNDER,
    ): List<Secret> {
        val sealer = sealer()
        val request = secretRequest(requests, requestId)
        val fields = fieldsOf(request)
        val asked = fields.mapTo(HashSet()) { it.name }
        values.keys.firstOrNull { it !in asked }?.let { throw invalid("request $requestId does not ask for $it") }
        val given = fields.mapNotNull { field ->
            val value = values[field.name]?.takeIf { it.isNotEmpty() }
            when {
                value != null -> field.name to value
                field.optional -> null
                else -> throw invalid("${field.name} is needed: fill it in, or dismiss the request")
            }
        }
        if (given.isEmpty()) throw invalid("fill in at least one secret, or dismiss the request")
        val skipped = fields.map { it.name }.filter { name -> given.none { it.first == name } }
        for ((_, value) in given) checkValue(value)
        val cleanNote = optionalText(note, "note", NOTE_MAX)
        val existing = given.associate { (name, _) -> name to byName(name) }
        // Answering never shares an existing secret with a new reader: the asker must already be one.
        for ((name, secret) in existing) {
            if (secret != null && !mayRead(secret, request.agentId)) {
                throw conflict("a secret named $name already exists and is not shared with the agent asking: share it, or answer with another name")
            }
            // Shared since the agent asked: the new value would reach every agent sharing it.
            if (secret != null && sharedBeyond(secret, request.agentId)) {
                throw conflict("a secret named $name is shared with other agents too, so this answer would change it for all of them: change it in Secrets instead")
            }
        }
        // Claim the request first (this also times it out if it is past due), so a value is only
        // stored for a request that was still waiting.
        val claimed = if (request.config?.get("secretFields") != null) {
            requests.claimSecrets(requestId, given.map { it.first }, skipped, by)
        } else {
            requests.claimSecret(requestId, given.single().first, by)
        }
        val now = clock()
        val written = try {
            val sealed = given.map { (name, value) ->
                val id = existing[name]?.id ?: Ulid.next(now)
                Triple(name, id, sealer.seal(id, value) to value.size)
            }
            db.transaction {
                for ((name, id, seal) in sealed) {
                    val (held, size) = seal
                    val was = existing[name]
                    if (was == null) {
                        db.update(
                            "INSERT INTO secrets (team_id, id, name, note, all_agents, key_id, wrapped_key, sealed, bytes, created_by, created_at, updated_at) " +
                                "VALUES (:team, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                            id, name, cleanNote, false, held.keyId, held.wrappedKey, held.sealed, size, by(actor), now, now,
                        )
                        db.update("INSERT INTO secret_agents (team_id, secret_id, agent_id) VALUES (:team, ?, ?)", id, request.agentId)
                        audit(id, name, "created", actor, scopeText(false, listOf(request.agentId)))
                    } else {
                        db.update(
                            "UPDATE secrets SET key_id = ?, wrapped_key = ?, sealed = ?, bytes = ?, updated_at = ?, note = coalesce(?, note) WHERE team_id = :team AND id = ?",
                            held.keyId, held.wrappedKey, held.sealed, size, now, cleanNote, id,
                        )
                        audit(id, name, "value_changed", actor, null)
                        // Once the owner has changed it, it is the owner's, and the URLs already out are worthless.
                        if (actor.kind == "owner") db.update("UPDATE secrets SET created_by = 'owner' WHERE team_id = :team AND id = ?", id)
                        db.update("DELETE FROM secret_grants WHERE team_id = :team AND secret_id = ? AND used_at IS NULL", id)
                    }
                    audit(id, name, "provided", actor, "for request $requestId")
                }
            }
            sealed.map { (name, id, _) -> Triple(name, id, existing[name] == null) }
        } catch (e: Throwable) {
            // Nothing stored, so the agent must not hear "saved": the request waits again.
            requests.releaseSecret(claimed)
            throw e
        }
        for ((_, id, created) in written) changed(id, if (created) "created" else "changed")
        requests.announceSecret(claimed)
        return written.map { (_, id, _) -> find(id)!! }
    }

    /** The inputs [request] asks for: its `fields`, or the one secret it names. */
    fun fieldsOf(request: OwnerRequest): List<Field> {
        val config = request.config
        val listed = config?.get("secretFields") as? JsonArray
        if (listed != null) {
            return listed.map { element ->
                val o = element as JsonObject
                Field(
                    name = (o["name"] as JsonPrimitive).content,
                    label = (o["label"] as? JsonPrimitive)?.content,
                    hint = (o["hint"] as? JsonPrimitive)?.content,
                    multiline = (o["multiline"] as? JsonPrimitive)?.content == "true",
                    optional = (o["optional"] as? JsonPrimitive)?.content == "true",
                )
            }
        }
        val name = (config?.get("secretName") as? JsonPrimitive)?.content ?: throw invalid("request ${request.id} names no secret")
        return listOf(Field(name))
    }

    private fun secretRequest(requests: Requests, requestId: String): OwnerRequest {
        val request = requests.find(requestId) ?: throw notFound("no such request: $requestId")
        if (request.kind != "secret") throw invalid("request $requestId is not asking for a secret")
        return request
    }

    /**
     * `request_secret` with `fields`: 1 to [FIELDS_MAX] inputs, each a name [checkRequestable]
     * allows, no name twice, and short words around each box.
     */
    fun checkRequestableFields(agentId: String, fields: List<Field>): List<Field> {
        if (fields.isEmpty()) throw invalid("fields needs at least one secret")
        if (fields.size > FIELDS_MAX) throw invalid("at most $FIELDS_MAX secrets in one request")
        val clean = fields.mapIndexed { i, field ->
            field.copy(
                name = checkRequestable(agentId, field.name),
                label = optionalText(field.label, "fields[$i].label", LABEL_MAX),
                hint = optionalText(field.hint, "fields[$i].hint", HINT_MAX),
            )
        }
        clean.groupBy { it.name }.entries.firstOrNull { it.value.size > 1 }?.let { throw invalid("${it.key} is asked for twice") }
        return clean
    }

    /** `request_secret` asks only for a new name, or for one the agent may already read. */
    fun checkRequestable(agentId: String, name: String): String {
        sealer()
        val clean = checkName(name)
        val existing = byName(clean)
        if (existing != null && !mayRead(existing, agentId)) {
            throw conflict("$clean is taken by a secret that is not shared with you. To use it, call request_secret_access with this name and your owner approves it in the thread; or ask for a new one under another name")
        }
        // Answering would replace the value every other agent sharing it uses, and the owner would
        // think it was for you alone.
        if (existing != null && sharedBeyond(existing, agentId)) {
            throw conflict("$clean is shared with other agents too: ask for it under a new name, or ask your owner to change it")
        }
        return clean
    }

    // ---- access requests ------------------------------------------------------------------------

    /** What `request_secret_access` finds for a name: a secret to ask for, or one the agent may already read. */
    sealed class AccessCheck {
        class Ask(val secret: Secret) : AccessCheck()
        class AlreadyShared(val name: String) : AccessCheck()
    }

    /**
     * `request_secret_access`: [agentId] asks to read [name], a secret that already exists. A name
     * nobody saved is `not_found`, and one it may already read needs no card.
     */
    fun checkAccess(agentId: String, name: String): AccessCheck {
        sealer()
        val clean = checkName(name)
        val secret = byName(clean)
            ?: throw notFound("no secret named $clean. Nobody has saved one by that name: ask your owner for it with request_secret.")
        return if (mayRead(secret, agentId)) AccessCheck.AlreadyShared(clean) else AccessCheck.Ask(secret)
    }

    /**
     * What the card shows about [secret], and what a yes acts on: its name, note and who saved it.
     * Never its value. [agentName] names an agent that saved it.
     */
    fun accessCard(secret: Secret, agentName: (String) -> String?): JsonObject = buildJsonObject {
        put("name", secret.name)
        put("note", secret.note)
        put("createdBy", secret.createdBy)
        put("createdByName", secret.createdBy.takeIf { it.startsWith("agent:") }?.let { agentName(it.removePrefix("agent:")) })
    }

    /**
     * A person answers a `request_secret_access` card. No ([allow] false) closes it and shares
     * nothing, as a no to any question does. Yes shares the secret with the asking agent, exactly as
     * sharing it in Settings would ([change]), and only an owner or an admin may say it, as only they
     * may share a secret there. The yes is audited with who gave it.
     */
    fun answerAccess(
        requests: Requests,
        requestId: String,
        allow: Boolean,
        person: People.Person,
        actor: Actor,
        shown: Requests.Shown? = null,
    ): OwnerRequest {
        val request = requests.find(requestId) ?: throw notFound("no such request: $requestId")
        val name = request.secretAccessName ?: throw invalid("request $requestId is not asking for access to a secret")
        if (!allow) return requests.answer(requestId, JsonPrimitive(false), person.id, shown)
        if (person.role.rank < People.Role.ADMIN.rank) throw forbidden("Only an owner or an admin can share a secret with an agent.")
        // The same person allowing it again is an app trying again after the reply was lost.
        if (request.state == "answered" && request.answeredBy == person.id && request.answer?.get("value")?.jsBoolean == true) return request
        val secret = byName(name) ?: throw DomainError("secret_unavailable", "$name was deleted since the agent asked: deny or dismiss the request", 410)
        val claimed = requests.claimAccess(requestId, person.id, shown)
        val agentNames = db.query("SELECT id, name FROM agents WHERE team_id = :team AND id = ?", request.agentId) { it.getString(1) to it.getString(2) }.toMap()
        try {
            if (!mayRead(secret, request.agentId)) change(secret.id, actor, agentIds = secret.agentIds + request.agentId)
            val who = listOfNotNull(agentNames[request.agentId] ?: request.agentId, "for request $requestId", person.name.takeIf { it.isNotBlank() }?.let { "by $it" })
            audit(secret.id, secret.name, "access_allowed", actor, who.joinToString(", "))
        } catch (e: Throwable) {
            // Nothing shared, so the agent must not hear "allowed": the request waits again.
            requests.releaseSecret(claimed)
            throw e
        }
        changed(secret.id, "audited")
        return requests.announceSecret(claimed)
    }

    // ---- agents -------------------------------------------------------------------------------

    /** The secrets [agentId] may read, without values. */
    fun visibleTo(agentId: String): List<Secret> = list().filter { mayRead(it, agentId) }

    /** `secret_url`: a single-use URL that answers with the value of [name], for [agent] only. */
    fun issueRead(agent: Agents.Agent, name: String): Grant {
        sealer()
        val clean = checkName(name)
        val secret = byName(clean)?.takeIf { mayRead(it, agent.id) }
            ?: throw notFound(
                "no secret named $clean that you may read. Call list_secrets to see yours. If someone else saved it, " +
                    "ask to use it with request_secret_access; if nobody has, ask your owner for it with request_secret.",
            )
        if (secret.pausedAt != null) throw conflict("your owner has paused $clean: it cannot be handed out until they resume it")
        val grant = grant(agent, "read", secret.id, clean, null)
        audit(secret.id, clean, "url_issued", Actor.agent(agent), null).also { changed(secret.id, "audited") }
        return grant
    }

    /** `create_secret_upload`: a single-use URL that stores what is sent to it as [name]. */
    fun issueWrite(agent: Agents.Agent, name: String, note: String?): Grant {
        sealer()
        val clean = checkName(name)
        val cleanNote = optionalText(note, "note", NOTE_MAX)
        val existing = byName(clean)
        if (existing != null && !mayReplace(existing, agent.id)) {
            throw conflict("$clean is taken and is not yours to replace: pick another name")
        }
        if (existing == null) {
            val mine = db.one("SELECT count(*) FROM secrets WHERE team_id = :team AND created_by = ?", "agent:${agent.id}") { it.getInt(1) } ?: 0
            if (mine >= AGENT_SECRETS_MAX) throw conflict("you have uploaded $mine secrets, the most an agent may: ask your owner to delete some")
        }
        val grant = grant(agent, "write", existing?.id, clean, cleanNote)
        audit(existing?.id, clean, "upload_url_issued", Actor.agent(agent), null)
        existing?.let { changed(it.id, "audited") }
        return grant
    }

    /**
     * What `share_secret` did: [state] is `shared`, `already_shared` (it could read it already, so
     * nothing changed), `unshared`, or `not_shared` (it could not read it, so nothing changed).
     */
    data class ShareOutcome(val name: String, val agentId: String, val agentName: String, val state: String)

    /**
     * `share_secret`: [agent] lets [target] (another agent on this team, by name or id) read [name],
     * or with [share] false takes back a share it made. Only the agent that made a secret
     * (`create_secret_upload`, so `created_by` is still `agent:<its id>`) may share it, while it may
     * read it and it is not paused. Undoing removes only a reader this agent added; a reader a person
     * added is theirs to remove. Audited as `shared` / `unshared`, by the agent, naming the reader.
     */
    fun share(agent: Agents.Agent, name: String, target: String, share: Boolean): ShareOutcome {
        sealer()
        val clean = checkName(name)
        val secret = byName(clean)
        val sharedByMe = secret?.sharedBy?.containsValue(agent.id) == true
        // Not repeated back: a name this agent cannot see might be someone else's, or a value passed by mistake.
        if (secret == null || !(mayRead(secret, agent.id) || (!share && sharedByMe))) {
            throw notFound("no secret by that name that you may share: list_secrets shows yours (share_secret takes a name, never a value)")
        }
        val reader = agentNamed(target)
        if (reader.id == agent.id) throw invalid("that is you: share it with another agent")
        val actor = Actor.agent(agent)
        if (!share) {
            if (reader.id !in secret.agentIds) return ShareOutcome(clean, reader.id, reader.name, "not_shared")
            if (secret.sharedBy[reader.id] != agent.id) {
                throw DomainError("not_your_share", "you did not share $clean with ${reader.name}, so you cannot take it back: your owner can, in Settings", 403)
            }
            db.transaction {
                db.update("DELETE FROM secret_agents WHERE team_id = :team AND secret_id = ? AND agent_id = ? AND shared_by = ?", secret.id, reader.id, agent.id)
                db.update("DELETE FROM secret_grants WHERE team_id = :team AND secret_id = ? AND agent_id = ? AND used_at IS NULL", secret.id, reader.id)
                db.update("UPDATE secrets SET updated_at = ? WHERE team_id = :team AND id = ?", clock(), secret.id)
                audit(secret.id, clean, "unshared", actor, "from ${reader.name}")
            }
            changed(secret.id, "changed")
            return ShareOutcome(clean, reader.id, reader.name, "unshared")
        }
        // Paused first: pausing is a change by the owner, so it also makes the secret theirs.
        if (secret.pausedAt != null) throw conflict("your owner has paused $clean: it cannot be shared until they resume it")
        if (secret.createdBy != "agent:${agent.id}") {
            throw DomainError(
                "not_your_secret",
                "you did not make $clean, so you cannot share it. Only the agent that saved it with create_secret_upload can, " +
                    "until your owner changes it; ${reader.name} can ask for it with request_secret_access",
                403,
            )
        }
        if (mayRead(secret, reader.id)) return ShareOutcome(clean, reader.id, reader.name, "already_shared")
        if (secret.agentIds.size >= 200) throw conflict("$clean is shared with 200 agents, the most it can be")
        db.transaction {
            // Shared at the same moment by another call: that one did it, and says so.
            val added = db.update(
                "INSERT INTO secret_agents (team_id, secret_id, agent_id, shared_by) VALUES (:team, ?, ?, ?) ON CONFLICT DO NOTHING", secret.id, reader.id, agent.id,
            )
            if (added == 0) return@transaction false
            db.update("UPDATE secrets SET updated_at = ? WHERE team_id = :team AND id = ?", clock(), secret.id)
            audit(secret.id, clean, "shared", actor, "with ${reader.name}")
            true
        }.let { added -> if (!added) return ShareOutcome(clean, reader.id, reader.name, "already_shared") }
        changed(secret.id, "changed")
        return ShareOutcome(clean, reader.id, reader.name, "shared")
    }

    /**
     * A live agent on this team named [text] as an @mention would name it (case does not matter, a
     * leading @ is fine), or by its id. Another team's agents are not here to find.
     */
    private fun agentNamed(text: String): Agents.Agent {
        val raw = text.jsTrim()
        if (raw.isEmpty()) throw invalid("agent is the name of the agent to share with")
        val live = db.query("SELECT id, name, created_at, revoked_at, last_seen_at FROM agents WHERE team_id = :team AND revoked_at IS NULL ORDER BY seq") {
            Agents.Agent(it.getString(1), it.getString(2), it.getLong(3), it.longOrNull("revoked_at"), it.longOrNull("last_seen_at"))
        }
        live.firstOrNull { it.id == raw }?.let { return it }
        val bare = raw.removePrefix("@").lowercase()
        val named = live.filter { it.name.lowercase() == bare }
        return when (named.size) {
            1 -> named.single()
            0 -> throw notFound("no agent called ${JsText.quote(raw)} on this team: list_members shows who is")
            else -> throw invalid("${JsText.quote(raw)} is more than one agent: name one by id (${named.joinToString(", ") { it.id }})")
        }
    }

    /** The value behind a read URL, once. Any refusal is [Rejected]; the audit says which. */
    fun redeemRead(token: String, from: String? = null): ByteArray {
        val opener = box ?: throw Rejected()
        val grant = spend(token, "read", from) ?: throw Rejected()
        val agent = liveAgent(grant.agentId)
        val secret = grant.secretId?.let(::find)
        val refusal = when {
            agent == null -> "the agent's token was revoked"
            secret == null -> "the secret was deleted"
            secret.pausedAt != null -> "the secret is paused"
            !mayRead(secret, agent.id) -> "the agent may no longer read it"
            else -> null
        }
        val actor = agent?.let(Actor::agent) ?: Actor("agent", grant.agentId, null)
        if (refusal != null) {
            if (secret != null) audit(secret.id, secret.name, "refused", actor, listOfNotNull(refusal, from).joinToString(", ")).also { changed(secret.id, "audited") }
            throw Rejected()
        }
        val value = opener.open(secret!!.id, sealedOf(secret.id))
        db.transaction {
            db.update("UPDATE secrets SET last_used_at = ? WHERE team_id = :team AND id = ?", clock(), secret.id)
            audit(secret.id, secret.name, "downloaded", actor, from)
        }
        changed(secret.id, "audited")
        return value
    }

    /** Store [value] through a write URL, once. A bad body leaves the URL unspent, so it can be retried. */
    fun redeemWrite(token: String, value: ByteArray, from: String? = null): Secret {
        val sealer = box ?: throw Rejected()
        checkValue(value)
        val grant = spend(token, "write", from) ?: throw Rejected()
        val agent = liveAgent(grant.agentId) ?: throw Rejected()
        val actor = Actor.agent(agent)
        val existing = byName(grant.name)
        val id = when {
            existing == null -> {
                if (grant.secretId != null) throw Rejected() // it was deleted since the URL was issued
                val mine = db.one("SELECT count(*) FROM secrets WHERE team_id = :team AND created_by = ?", "agent:${agent.id}") { it.getInt(1) } ?: 0
                if (mine >= AGENT_SECRETS_MAX) throw Rejected()
                create(grant.name, value, grant.note, allAgents = false, agentIds = listOf(agent.id), actor = actor).id
            }
            !mayReplace(existing, agent.id) || existing.id != grant.secretId -> throw Rejected()
            else -> {
                val sealed = sealer.seal(existing.id, value)
                val now = clock()
                db.transaction {
                    db.update(
                        "UPDATE secrets SET key_id = ?, wrapped_key = ?, sealed = ?, bytes = ?, updated_at = ?, note = coalesce(?, note) WHERE team_id = :team AND id = ?",
                        sealed.keyId, sealed.wrappedKey, sealed.sealed, value.size, now, grant.note, existing.id,
                    )
                    db.update("DELETE FROM secret_grants WHERE team_id = :team AND secret_id = ? AND used_at IS NULL", existing.id)
                }
                existing.id
            }
        }
        val name = grant.name
        audit(id, name, "uploaded", actor, from)
        changed(id, "changed")
        return find(id)!!
    }

    // ---- upkeep -------------------------------------------------------------------------------

    /** Re-seal every data key still under an old SECRETS_KEY; how many were. Rows it cannot open are left and counted in [unopened]. */
    fun reseal(): Pair<Int, Int> {
        val sealer = box ?: return 0 to 0
        val stale = db.query("SELECT id, key_id, wrapped_key, sealed FROM secrets WHERE team_id = :team AND key_id <> ?", sealer.currentKeyId) {
            it.getString(1) to SecretBox.Sealed(it.getString(2), it.getString(3), it.getString(4))
        }
        var done = 0
        var unopened = 0
        for ((id, row) in stale) {
            val fresh = try {
                sealer.reseal(id, row)
            } catch (_: SecretBox.CannotOpen) {
                unopened++
                null
            } ?: continue
            if (db.update("UPDATE secrets SET key_id = ?, wrapped_key = ? WHERE team_id = :team AND id = ? AND key_id = ?", fresh.keyId, fresh.wrappedKey, id, row.keyId) == 1) done++
        }
        return done to unopened
    }

    /** Spent and expired URLs go. */
    fun sweep() {
        val now = clock()
        db.update(
            "DELETE FROM secret_grants WHERE team_id = :team AND ((used_at IS NULL AND expires_at <= ?) OR (used_at IS NOT NULL AND used_at <= ?))",
            now - SPENT_KEPT_MS, now - SPENT_KEPT_MS,
        )
    }

    // ---- wire ---------------------------------------------------------------------------------

    /** What the owner's app reads: never the value. */
    fun ownerJson(secret: Secret, agentName: (String) -> String?): JsonObject = buildJsonObject {
        put("id", secret.id)
        put("name", secret.name)
        put("note", secret.note)
        put("allAgents", secret.allAgents)
        put("agents", JsonArray(secret.agentIds.map { id ->
            buildJsonObject {
                put("id", id)
                put("name", agentName(id))
                // An agent added this reader with share_secret; absent when a person did.
                secret.sharedBy[id]?.let { by -> put("sharedBy", by); put("sharedByName", agentName(by)) }
            }
        }))
        put("bytes", secret.bytes)
        put("createdBy", secret.createdBy)
        put("createdAt", Wire.isoOf(secret.createdAt))
        put("updatedAt", Wire.isoOf(secret.updatedAt))
        put("pausedAt", secret.pausedAt?.let(Wire::isoOf))
        put("lastUsedAt", secret.lastUsedAt?.let(Wire::isoOf))
    }

    fun auditJson(entry: AuditEntry): JsonObject = buildJsonObject {
        put("id", entry.id)
        put("secretId", entry.secretId)
        put("secretName", entry.secretName)
        put("action", entry.action)
        put("actor", buildJsonObject { put("kind", entry.actor.kind); put("id", entry.actor.id); put("name", entry.actor.name) })
        put("detail", entry.detail)
        put("at", Wire.isoOf(entry.at))
    }

    // ---- inside -------------------------------------------------------------------------------

    private class Spent(val secretId: String?, val agentId: String, val name: String, val note: String?)

    private fun unavailable(name: String) = DomainError("secret_unavailable", "$name is no longer available", 410)

    private fun sealer(): SecretBox = box ?: throw DomainError(
        "secrets_disabled",
        "secrets are not set up on this dashboard: its owner has to set SECRETS_KEY on the server first",
        503,
    )

    private fun grant(agent: Agents.Agent, kind: String, secretId: String?, name: String, note: String?): Grant {
        val now = clock()
        val live = db.one(
            "SELECT count(*) FROM secret_grants WHERE team_id = :team AND agent_id = ? AND used_at IS NULL AND expires_at > ?", agent.id, now,
        ) { it.getInt(1) } ?: 0
        if (live >= LIVE_GRANTS_MAX) throw conflict("you have $live unused secret URLs: use or let those expire first")
        val token = Tokens.random()
        val expiresAt = now + GRANT_TTL_MS
        db.update(
            "INSERT INTO secret_grants (team_id, id, token_hash, kind, secret_id, name, note, agent_id, created_at, expires_at) VALUES (:team, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            Ulid.next(now), hashOf(token), kind, secretId, name, note, agent.id, now, expiresAt,
        )
        return Grant(name, "${baseUrl()}/api/agent/secret/$token", expiresAt)
    }

    /** Whether [token] is a write URL that is still unused and unexpired: checked before a body is read. */
    fun writeLinkLive(token: String): Boolean {
        if (!Tokens.wellFormed(token)) return false
        return db.one(
            "SELECT 1 FROM secret_grants WHERE team_id = :team AND token_hash = ? AND kind = 'write' AND used_at IS NULL AND expires_at > ?", hashOf(token), clock(),
        ) { 1 } != null
    }

    /** Spend a URL token of [kind]: the grant, or null for a token that is unknown, spent or expired. */
    private fun spend(token: String, kind: String, from: String?): Spent? {
        if (!Tokens.wellFormed(token)) return null
        val hash = hashOf(token)
        val now = clock()
        val spent = db.one(
            "UPDATE secret_grants SET used_at = ? WHERE team_id = :team AND token_hash = ? AND kind = ? AND used_at IS NULL AND expires_at > ? " +
                "RETURNING secret_id, agent_id, name, note",
            now, hash, kind, now,
        ) { Spent(it.getString(1), it.getString(2), it.getString(3), it.getString(4)) }
        if (spent != null) return spent
        // A second use of a real URL may mean somebody else has it: worth the owner knowing.
        db.one("SELECT secret_id, name, agent_id, used_at FROM secret_grants WHERE team_id = :team AND token_hash = ? AND kind = ?", hash, kind) {
            Triple(it.getString(1), it.getString(2), it.getString(3)) to it.longOrNull("used_at")
        }?.let { (grant, usedAt) ->
            val (secretId, name, agentId) = grant
            val why = if (usedAt != null) "a URL that was already used was tried again" else "an expired URL was tried"
            audit(secretId, name, "refused", Actor("agent", agentId, liveAgent(agentId)?.name), listOfNotNull(why, from).joinToString(", "))
            secretId?.let { changed(it, "audited") }
        }
        return null
    }

    private fun hashOf(token: String) = Tokens.hex(Tokens.hmac(tokenSecret, "secret-grant:$token"))

    private fun liveAgent(id: String): Agents.Agent? = db.one("SELECT id, name, created_at, revoked_at, last_seen_at FROM agents WHERE team_id = :team AND id = ?", id) {
        Agents.Agent(it.getString(1), it.getString(2), it.getLong(3), it.longOrNull("revoked_at"), it.longOrNull("last_seen_at"))
    }?.takeIf { it.revokedAt == null }

    private fun mayRead(secret: Secret, agentId: String) = secret.allAgents || agentId in secret.agentIds

    /** Whether agents other than [agentId] may read [secret]: then a value given to [agentId] would reach them too. */
    private fun sharedBeyond(secret: Secret, agentId: String) = secret.allAgents || secret.agentIds.any { it != agentId }

    /** An agent replaces only a secret it uploaded, that the owner has not taken over, that it may still read, and that is not paused. */
    private fun mayReplace(secret: Secret, agentId: String) =
        secret.createdBy == "agent:$agentId" && mayRead(secret, agentId) && secret.pausedAt == null

    private fun sealedOf(id: String): SecretBox.Sealed =
        db.one("SELECT key_id, wrapped_key, sealed FROM secrets WHERE team_id = :team AND id = ?", id) {
            SecretBox.Sealed(it.getString(1), it.getString(2), it.getString(3))
        } ?: throw notFound("no such secret: $id")

    /** Each secret's readers: the agent, and the agent that shared it with them (null: a person did). */
    private fun scopes(only: String? = null): Map<String, List<Pair<String, String?>>> = db.query(
        "SELECT secret_id, agent_id, shared_by FROM secret_agents WHERE team_id = :team AND (? IS NULL OR secret_id = ?) ORDER BY agent_id", only, only,
    ) { it.getString(1) to (it.getString(2) to it.getString(3)) }.groupBy({ it.first }, { it.second })

    private fun scoped(secret: Secret, scopes: Map<String, List<Pair<String, String?>>>): Secret {
        val readers = scopes[secret.id].orEmpty()
        return secret.copy(
            agentIds = readers.map { it.first },
            sharedBy = readers.mapNotNull { (agent, by) -> by?.let { agent to it } }.toMap(),
        )
    }

    private fun row(rs: ResultSet, scopes: Map<String, List<Pair<String, String?>>>?): Secret {
        val id = rs.getString("id")
        val secret = Secret(
            id = id,
            name = rs.getString("name"),
            note = rs.getString("note"),
            allAgents = rs.bool("all_agents"),
            agentIds = emptyList(),
            bytes = rs.getInt("bytes"),
            createdBy = rs.getString("created_by"),
            createdAt = rs.getLong("created_at"),
            updatedAt = rs.getLong("updated_at"),
            pausedAt = rs.longOrNull("paused_at"),
            lastUsedAt = rs.longOrNull("last_used_at"),
        )
        return if (scopes == null) secret else scoped(secret, scopes)
    }

    private fun checkName(name: String): String {
        val trimmed = name.jsTrim()
        if (!NAME.matches(trimmed)) {
            throw invalid("a secret's name is 1-100 letters, digits, _ . or -, starting with a letter or _ (like OPENAI_API_KEY)")
        }
        return trimmed
    }

    private fun checkValue(value: ByteArray) {
        if (value.isEmpty()) throw invalid("a secret's value cannot be empty")
        if (value.size > VALUE_MAX_BYTES) throw DomainError("too_large", "a secret is at most $VALUE_MAX_BYTES bytes", 413)
    }

    private fun checkAgents(ids: List<String>): List<String> {
        val unique = ids.distinct()
        if (unique.size > 200) throw invalid("at most 200 agents")
        for (id in unique) {
            db.one("SELECT 1 FROM agents WHERE team_id = :team AND id = ?", id) { 1 } ?: throw notFound("no such agent: $id")
        }
        return unique
    }

    private fun by(actor: Actor) = if (actor.kind == "agent") "agent:${actor.id}" else actor.kind

    private fun scopeText(all: Boolean, agents: List<String>) = if (all) "all agents" else "${agents.size} agent(s)"

    private fun auditArgs(secretId: String?, name: String, action: String, actor: Actor, detail: String?): Array<Any?> =
        arrayOf(Ulid.next(clock()), secretId, name, action, actor.kind, actor.id, actor.name, detail, clock())

    private fun audit(secretId: String?, name: String, action: String, actor: Actor, detail: String?) {
        db.update("INSERT INTO secret_audit $AUDIT_COLUMNS VALUES (:team, ?, ?, ?, ?, ?, ?, ?, ?, ?)", *auditArgs(secretId, name, action, actor, detail))
    }

    /** Tell the owner's app; only the id and what happened, never a name or a value. */
    private fun changed(id: String, what: String) {
        bus.publish("secret.changed", buildJsonObject { put("secretId", id); put("change", what) })
    }

    companion object {
        const val GRANT_TTL_MS = 5 * 60_000L
        const val VALUE_MAX_BYTES = 64 * 1024
        const val NOTE_MAX = 500
        const val LIVE_GRANTS_MAX = 20
        const val AGENT_SECRETS_MAX = 50
        /** The most secrets one `request_secret` card asks for. */
        const val FIELDS_MAX = 10
        const val LABEL_MAX = 100
        const val HINT_MAX = 500
        const val SWEEP_INTERVAL_MS = 60_000L
        private const val SPENT_KEPT_MS = 24 * 60 * 60_000L
        private val NAME = Regex("^[A-Za-z_][A-Za-z0-9_.-]{0,99}$")
        private const val AUDIT_COLUMNS = "(team_id, id, secret_id, secret_name, action, actor, actor_id, actor_name, detail, at)"
    }
}
