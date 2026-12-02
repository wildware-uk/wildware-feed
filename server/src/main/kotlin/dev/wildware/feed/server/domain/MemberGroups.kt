package dev.wildware.feed.server.domain

import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.db.Ulid

/**
 * User groups (migration 086): one @name for several people and agents of a team. Mentioning it is
 * naming each of them ([Mentions]). Owners and admins change them (http/Access); everyone reads them.
 */
class MemberGroups(private val db: Database, private val clock: () -> Long = System::currentTimeMillis) {
    /** [kind] is [PERSON] (a membership id) or [AGENT] (an agent id). */
    data class Ref(val kind: String, val id: String)

    /** A member as shown: [handle] is what to write after the @ to name them alone. */
    data class Member(val kind: String, val id: String, val name: String, val handle: String)

    data class Group(val id: String, val name: String, val members: List<Member>)

    /** Every group by name, with the members still in the team. */
    fun list(): List<Group> {
        val agents = db.query(
            "SELECT g.group_id, a.id, a.name FROM member_group_members AS g " +
                "JOIN agents AS a ON a.team_id = g.team_id AND a.id = g.member_id " +
                "WHERE g.team_id = :team AND g.kind = 'agent' AND a.revoked_at IS NULL ORDER BY g.seq",
        ) { it.getString(1) to Member(AGENT, it.getString(2), it.getString(3), it.getString(3)) }
        val people = db.query(
            "SELECT g.group_id, m.id, u.name, m.handle FROM member_group_members AS g " +
                "JOIN memberships AS m ON m.team_id = g.team_id AND m.id = g.member_id " +
                "JOIN users AS u ON u.id = m.user_id " +
                "WHERE g.team_id = :team AND g.kind = 'person' AND m.removed_at IS NULL ORDER BY g.seq",
        ) { it.getString(1) to Member(PERSON, it.getString(2), it.getString(3), it.getString(4)) }
        val members = (people + agents).groupBy({ it.first }, { it.second })
        return db.query("SELECT id, name FROM member_groups WHERE team_id = :team ORDER BY name_key") { it.getString(1) to it.getString(2) }
            .map { (id, name) -> Group(id, name, members[id].orEmpty()) }
    }

    fun find(id: String): Group? = list().firstOrNull { it.id == id }

    fun create(name: String, members: List<Ref>, createdBy: String?): Group = db.transaction { _ ->
        val clean = checkName(name, self = null)
        if ((db.one("SELECT count(*) FROM member_groups WHERE team_id = :team") { it.getLong(1) } ?: 0) >= MAX_GROUPS) {
            throw conflict("a team has at most $MAX_GROUPS groups")
        }
        val now = clock()
        val id = Ulid.next(now)
        db.update(
            "INSERT INTO member_groups (team_id, id, name, name_key, created_by, created_at, updated_at) VALUES (:team, ?, ?, ?, ?, ?, ?)",
            id, clean, clean.lowercase(), createdBy, now, now,
        )
        setMembers(id, members)
        find(id)!!
    }

    /** Rename it, replace its members, or both; a null leaves that part as it is. */
    fun change(id: String, name: String?, members: List<Ref>?): Group = db.transaction { _ ->
        exists(id)
        if (name != null) {
            val clean = checkName(name, self = id)
            db.update("UPDATE member_groups SET name = ?, name_key = ? WHERE team_id = :team AND id = ?", clean, clean.lowercase(), id)
        }
        if (members != null) setMembers(id, members)
        db.update("UPDATE member_groups SET updated_at = ? WHERE team_id = :team AND id = ?", clock(), id)
        find(id)!!
    }

    /** What old messages recorded as mentioned stays as it was. */
    fun delete(id: String) {
        db.transaction { _ ->
            exists(id)
            db.update("DELETE FROM member_group_members WHERE team_id = :team AND group_id = ?", id)
            db.update("DELETE FROM member_groups WHERE team_id = :team AND id = ?", id)
        }
    }

    private fun exists(id: String) {
        db.one("SELECT 1 FROM member_groups WHERE team_id = :team AND id = ?", id) { true } ?: throw notFound("no such group: $id")
    }

    private fun setMembers(groupId: String, members: List<Ref>) {
        db.update("DELETE FROM member_group_members WHERE team_id = :team AND group_id = ?", groupId)
        for (m in members.distinct()) {
            val live = when (m.kind) {
                PERSON -> db.one("SELECT 1 FROM memberships WHERE team_id = :team AND id = ? AND removed_at IS NULL", m.id) { true }
                AGENT -> db.one("SELECT 1 FROM agents WHERE team_id = :team AND id = ? AND revoked_at IS NULL", m.id) { true }
                else -> throw invalid("a member's kind is person or agent")
            }
            if (live != true) throw notFound("no such ${m.kind}: ${m.id}")
            db.update("INSERT INTO member_group_members (team_id, group_id, kind, member_id) VALUES (:team, ?, ?, ?)", groupId, m.kind, m.id)
        }
    }

    /** An agent's name rules, and not what an agent, a person or another group already answers to. */
    private fun checkName(raw: String, self: String?): String {
        val clean = Agents.checkName(raw.jsTrim().removePrefix("@"), NAME_MAX)
        // Plain ASCII only, so no look-alike letters can pass for someone else's @name.
        if (clean.any { it !in ' '..'~' }) throw invalid("a group's name uses plain letters, digits and punctuation only")
        val key = clean.lowercase()
        if (key in People.RESERVED_HANDLES) throw invalid("\"$clean\" is kept for the dashboard itself: choose another name")
        fun clash(what: String): Nothing = throw DomainError("name_taken", "$what is already called \"$clean\"; choose another name", 409)
        val agents = db.query("SELECT name FROM agents WHERE team_id = :team AND revoked_at IS NULL") { it.getString(1) }
        if (agents.any { it.lowercase() == key }) clash("an agent")
        val handles = db.query("SELECT handle FROM memberships WHERE team_id = :team AND removed_at IS NULL") { it.getString(1) }
        if (handles.any { it.lowercase() == key }) clash("a person")
        if (db.one("SELECT 1 FROM member_groups WHERE team_id = :team AND name_key = ? AND id <> ?", key, self ?: "") { true } == true) clash("a group")
        return clean
    }

    companion object {
        const val PERSON = "person"
        const val AGENT = "agent"
        const val EVENT = "member_groups.updated"
        private const val NAME_MAX = 100
        private const val MAX_GROUPS = 100

        /** The groups' names, lowercased. */
        fun names(db: Database): Set<String> =
            db.query("SELECT name_key FROM member_groups WHERE team_id = :team") { it.getString(1) }.toSet()

        /** Refuses an agent name a group already has. */
        fun refuseTaken(db: Database, name: String) {
            if (name.lowercase().removePrefix("@") in names(db)) {
                throw DomainError("name_taken", "a group is already called \"$name\"; choose another name", 409)
            }
        }

        /** The ids of the [kind] members of the groups [mentioned] (lowercased names) names. */
        fun membersOf(db: Database, mentioned: Set<String>, kind: String): Set<String> =
            if (mentioned.isEmpty()) emptySet()
            else db.query(
                "SELECT g.name_key, m.member_id FROM member_group_members AS m JOIN member_groups AS g ON g.team_id = m.team_id AND g.id = m.group_id " +
                    "WHERE m.team_id = :team AND m.kind = ?",
                kind,
            ) { it.getString(1) to it.getString(2) }.filter { it.first in mentioned }.map { it.second }.toSet()

        /** Someone removed from [team] leaves its groups. */
        fun forget(db: Database, team: String, kind: String, id: String) {
            db.update("DELETE FROM member_group_members WHERE team_id = ? AND kind = ? AND member_id = ?", team, kind, id)
        }
    }
}
