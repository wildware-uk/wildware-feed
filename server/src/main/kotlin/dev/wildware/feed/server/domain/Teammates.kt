package dev.wildware.feed.server.domain

import dev.wildware.feed.server.auth.Tokens
import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.db.Ulid
import dev.wildware.feed.server.db.Viewer
import dev.wildware.feed.server.db.longOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/**
 * Teammates (migration 091, spec/05-mcp.md "Teammates"): short-lived helper agents a lead agent registers,
 * so one connected agent per machine can bring in sub-agents that talk to the dashboard under their
 * own names. A teammate is an `agents` row with a parent:
 *
 * - it sees what its lead sees, never more, and only the channels it was given when it was given
 *   some ([ChannelAccess.view]); it never manages;
 * - it follows only its own threads: cards it claims or is assigned, threads it posts in or is
 *   @mentioned in, never a whole channel ([Subscriptions.followProject] does nothing for it);
 * - it can't use the tools in [DENIED] (no teammates of its own, no pairing, no new channels);
 * - its token dies when it is released, when it sits idle past its limit, or when its lead's does.
 *
 * Its token is never shown to the lead: registering gives a one-time claim code, good for
 * [CLAIM_MS], which the helper (or the plugin's CLI, on its behalf) swaps for the token once.
 * Teammates don't count against the plan's agent limit; a lead may have [MAX_PER_LEAD] at once.
 */
class Teammates(private val db: Database, private val agents: Agents, private val tokenSecret: String, private val clock: () -> Long = System::currentTimeMillis) {
    /** A live teammate, as its lead sees it. [channels]: the channel ids it is limited to, or null for all its lead's. */
    data class Teammate(val agent: Agents.Agent, val leadId: String, val idleLimitMs: Long, val channels: List<String>?, val claimPending: Boolean)

    /** What [register] made: the teammate, whether it is new, and the claim code that hands over its token. */
    data class Registered(val teammate: Teammate, val created: Boolean, val claimCode: String, val claimExpiresAt: Long)

    /** Told of each teammate whose token died without a person removing it ([sweep], [expireIfDue]); set by the app. */
    @Volatile var onExpired: (String) -> Unit = {}

    /**
     * Register [name] as a teammate of [lead], or hand out a new claim code for a live one [lead]
     * already has under that name (the old token stops working once the new one is claimed).
     * [channels]: channel ids it is limited to, each one the lead can post in; null for all the lead's.
     */
    fun register(lead: Agents.Agent, name: String, about: String?, channels: List<String>?, idleMinutes: Int?): Registered {
        if (lead.parentId != null) throw forbidden("a teammate can't register teammates of its own: ask your lead")
        val clean = Agents.checkName(name, NAME_MAX)
        val description = Profiles.description(about)
        val idle = (idleMinutes ?: DEFAULT_IDLE_MINUTES).also {
            if (it !in MIN_IDLE_MINUTES..MAX_IDLE_MINUTES) throw invalid("idle_minutes must be $MIN_IDLE_MINUTES to $MAX_IDLE_MINUTES")
        } * 60_000L
        val limited = channels?.distinct()?.also { if (it.isEmpty()) throw invalid("channels, when given, must name at least one channel") }
        val now = clock()
        val code = Tokens.random()
        val claimExpires = now + CLAIM_MS
        val channelsJson = limited?.let { ids -> JsonArray(ids.map(::JsonPrimitive)).toString() }
        val role = "Teammate of ${lead.name}".take(Profiles.ROLE_MAX)

        val sameName = db.one(
            "SELECT id, parent_agent_id FROM agents WHERE team_id = :team AND revoked_at IS NULL AND lower(name) = lower(?)", clean,
        ) { it.getString(1) to it.getString(2) }
        if (sameName != null) {
            if (sameName.second != lead.id) throw DomainError("name_taken", "an agent is already called \"$clean\"; choose another name", 409)
            val existing = agents.find(sameName.first)!!
            // Its time already ran out: it is revoked now, and a fresh teammate takes the name (below).
            // Otherwise the same teammate gets a fresh claim code, and its old token stops at once.
            if (!expireIfDue(existing)) {
                db.update(
                    "UPDATE agents SET token_hash = ?, claim_hash = ?, claim_expires_at = ?, idle_limit_ms = ?, teammate_channels = ?, profile_description = ? " +
                        "WHERE team_id = :team AND id = ? AND revoked_at IS NULL",
                    hash(Tokens.random()), hash(code), claimExpires, idle, channelsJson, description, sameName.first,
                )
                return Registered(find(sameName.first)!!, false, code, claimExpires)
            }
        }
        MemberGroups.refuseTaken(db, clean)
        if (live(lead.id).size >= MAX_PER_LEAD) {
            throw DomainError("teammate_limit", "you have $MAX_PER_LEAD teammates already: release one (release_teammate) before you add another", 409)
        }
        val createdBy = db.one("SELECT created_by FROM agents WHERE team_id = :team AND id = ?", lead.id) { it.getString(1) }
        val id = Ulid.next(now)
        // A hash of a token nobody holds: nothing signs in as the teammate until its code is claimed.
        try {
            db.update(
                "INSERT INTO agents (team_id, id, name, token_hash, created_at, created_by, parent_agent_id, idle_limit_ms, teammate_channels, " +
                    "claim_hash, claim_expires_at, profile_role, profile_description) VALUES (:team, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, clean, hash(Tokens.random()), now, createdBy, lead.id, idle, channelsJson, hash(code), claimExpires, role, description,
            )
        } catch (e: java.sql.SQLException) {
            // Two registers of one name at once: the unique index (migration 091) lets only one in.
            if (db.one("SELECT 1 FROM agents WHERE team_id = :team AND revoked_at IS NULL AND parent_agent_id IS NOT NULL AND lower(name) = lower(?)", clean) { true } == true) {
                throw DomainError("name_taken", "a teammate called \"$clean\" was registered a moment ago; register again for a fresh claim code", 409)
            }
            throw e
        }
        val teammate = find(id)!!
        agents.onCreated(teammate.agent)
        return Registered(teammate, true, code, claimExpires)
    }

    /**
     * Swap a claim code for the teammate's token, once. The old token, if it had one, stops working.
     * Every refusal reads the same, so a guess learns nothing.
     */
    fun claim(code: String): Pair<Teammate, String> {
        val refused = DomainError("invalid_claim", "this claim code is unknown, used or expired: ask your lead to register you again", 404)
        if (!Tokens.wellFormed(code)) throw refused
        val codeHash = hash(code)
        val now = clock()
        val id = db.one(
            "SELECT id, claim_hash FROM agents WHERE team_id = :team AND claim_hash = ? AND revoked_at IS NULL AND parent_agent_id IS NOT NULL AND claim_expires_at > ?",
            codeHash, now,
        ) { it.getString(1) to it.getString(2) }?.takeIf { Tokens.same(it.second, codeHash) }?.first ?: throw refused
        val token = Tokens.random()
        // Only one claim wins: the row changes only while it still holds this code.
        val won = db.update(
            "UPDATE agents SET token_hash = ?, claim_hash = NULL, claim_expires_at = NULL, last_seen_at = ? WHERE team_id = :team AND id = ? AND claim_hash = ?",
            hash(token), now, id, codeHash,
        ) == 1
        if (!won) throw refused
        return find(id)!! to token
    }

    /** End [teammate]'s token. [by] is its lead or the teammate itself; anyone else is told it doesn't exist. */
    fun release(by: Agents.Agent, name: String?): Teammate {
        val target = when {
            name.isNullOrBlank() -> if (by.parentId != null) find(by.id) else null
            else -> db.one(
                "SELECT id FROM agents WHERE team_id = :team AND revoked_at IS NULL AND parent_agent_id IS NOT NULL AND lower(name) = lower(?)", name.jsTrim(),
            ) { it.getString(1) }?.let(::find)
        }?.takeIf { it.leadId == by.id || it.agent.id == by.id }
            ?: throw notFound(if (name.isNullOrBlank()) "name is required: which teammate to release" else "you have no teammate called \"${name.jsTrim()}\"")
        agents.revoke(target.agent.id)
        return target
    }

    /** [leadId]'s live teammates, oldest first. */
    fun live(leadId: String): List<Teammate> =
        db.query("SELECT id FROM agents WHERE team_id = :team AND parent_agent_id = ? AND revoked_at IS NULL ORDER BY seq", leadId) { it.getString(1) }
            .mapNotNull(::find)

    fun find(id: String): Teammate? = db.one(
        "SELECT parent_agent_id, idle_limit_ms, teammate_channels, claim_hash FROM agents WHERE team_id = :team AND id = ? AND parent_agent_id IS NOT NULL", id,
    ) { rs -> Quad(rs.getString(1), rs.longOrNull("idle_limit_ms") ?: (DEFAULT_IDLE_MINUTES * 60_000L), channelsOf(rs.getString(3)), rs.getString(4) != null) }
        ?.let { q -> agents.find(id)?.let { Teammate(it, q.lead, q.idle, q.channels, q.claim) } }

    private data class Quad(val lead: String, val idle: Long, val channels: List<String>?, val claim: Boolean)

    /**
     * Why [agent]'s token is dead though not yet revoked, or null when it is live: its lead was
     * revoked, or it sat idle past its limit. Checked on every sign-in, so expiry is never late.
     */
    fun expiredReason(agent: Agents.Agent): String? {
        val leadId = agent.parentId ?: return null
        val leadLive = db.one("SELECT 1 FROM agents WHERE team_id = :team AND id = ? AND revoked_at IS NULL", leadId) { true } == true
        if (!leadLive) return "its lead was removed"
        val idle = agent.idleLimitMs ?: (DEFAULT_IDLE_MINUTES * 60_000L)
        val now = clock()
        // A claim code still waiting to be swapped keeps it alive: its idle time starts at the claim.
        val claimPending = db.one("SELECT claim_expires_at FROM agents WHERE team_id = :team AND id = ?", agent.id) { it.longOrNull("claim_expires_at") }
        if (claimPending != null && claimPending > now) return null
        if (now - (agent.lastSeenAt ?: agent.createdAt) > idle) return "it was idle for longer than ${idle / 60_000} minutes"
        return null
    }

    /** Revoke [agent] when its time is up; true when it was. */
    fun expireIfDue(agent: Agents.Agent): Boolean {
        expiredReason(agent) ?: return false
        if (agents.revoke(agent.id)) onExpired(agent.id)
        return true
    }

    /** This team's sweep: revoke every teammate whose time is up, so it leaves the member lists. The ids revoked. */
    fun sweep(): List<String> =
        db.query("SELECT id FROM agents WHERE team_id = :team AND parent_agent_id IS NOT NULL AND revoked_at IS NULL") { it.getString(1) }
            .mapNotNull(agents::find)
            .filter { expiredReason(it) != null && agents.revoke(it.id) }
            .map { it.id }
            .onEach(onExpired)

    private fun hash(token: String) = Tokens.hash(token, tokenSecret)

    companion object {
        const val NAME_MAX = 100
        const val MAX_PER_LEAD = 10
        const val DEFAULT_IDLE_MINUTES = 120
        const val MIN_IDLE_MINUTES = 5
        const val MAX_IDLE_MINUTES = 1440
        const val CLAIM_MS = 10 * 60_000L
        const val SWEEP_INTERVAL_MS = 60_000L

        /**
         * What a teammate may not do: bring in more agents, make or restyle channels, touch secrets
         * in any way (list, fetch, hand over, ask for one or for access), or list its lead's
         * teammates. `subscribe` it may use for a thread only ([Subscriptions]); `release_teammate`
         * only on itself.
         */
        val DENIED = setOf(
            "register_teammate", "list_teammates", "start_pairing", "await_pairing", "create_project", "set_project_theme",
            "share_secret", "request_secret_access", "secret_url", "list_secrets", "create_secret_upload", "request_secret",
        )

        fun refused(tool: String) = DomainError(
            "not_for_teammates", "a teammate can't use $tool: ask your lead (the agent that registered you) to do it", 403,
        )

        /** The lead of agent [agentId] and the channels it is limited to, or null when it is no teammate. */
        fun parentOf(db: Database, agentId: String): Pair<String, List<String>?>? = db.one(
            "SELECT parent_agent_id, teammate_channels FROM agents WHERE team_id = :team AND id = ? AND parent_agent_id IS NOT NULL", agentId,
        ) { it.getString(1) to channelsOf(it.getString(2)) }

        /** Whether [principal] (`agent:<id>`) is a teammate. */
        fun isTeammate(db: Database, principal: String): Boolean =
            principal.startsWith(Viewer.AGENT) && parentOf(db, principal.removePrefix(Viewer.AGENT)) != null

        private fun channelsOf(json: String?): List<String>? =
            json?.let { runCatching { Json.parseToJsonElement(it).jsonArray.map { e -> e.jsonPrimitive.content } }.getOrNull() }
    }
}
