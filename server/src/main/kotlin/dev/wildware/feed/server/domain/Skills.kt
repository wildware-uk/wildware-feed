package dev.wildware.feed.server.domain

import dev.wildware.feed.server.db.Tenant
import dev.wildware.feed.server.db.Ulid
import dev.wildware.feed.server.db.Viewer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.sql.ResultSet
import java.sql.SQLException
import java.util.UUID

/**
 * The team's shared skills (migration 094, spec/18): one library per team, no channel scope. What a
 * skill may hold is [SkillRules]; who may switch one off, restore or delete it is [canManage].
 */
class Skills(private val feed: Feed) {
    private val db get() = feed.db

    data class SkillRow(
        val id: String, val name: String, val description: String, val version: Long, val enabled: Boolean, val digest: String, val fileCount: Int,
        val createdBy: String, val createdAt: Long, val updatedBy: String, val updatedAt: Long,
    )

    data class VersionRow(
        val version: Long, val description: String, val fileCount: Int, val note: String?, val savedBy: String, val savedAt: Long, val restoredFrom: Long?,
    )

    /** One find-and-replace in [path]: [old] must be found exactly once. */
    data class Edit(val path: String, val old: String, val new: String)

    /** What a save changes, applied in the order the fields are in. */
    data class Change(
        /** The whole folder; the other file changes then apply on top of it. */
        val folder: List<SkillFile>? = null,
        /** Files to add or replace. */
        val files: List<SkillFile> = emptyList(),
        val deleteFiles: List<String> = emptyList(),
        /** SKILL.md's text after its frontmatter. */
        val instructions: String? = null,
        val edits: List<Edit> = emptyList(),
        val description: String? = null,
        val note: String? = null,
    )

    /** A save based on a version the skill has moved past, or a new skill whose name is taken. */
    class Conflict(val current: SkillRow, val baseVersion: Long?) : DomainError(
        "conflict",
        if (baseVersion == null) {
            "a skill called ${current.name} is already there, at version ${current.version}: read it and edit that one, or pick another name"
        } else {
            "this skill changed since version $baseVersion: it is at version ${current.version} now. " +
                "Read it again, merge your change into the new text, and save with base_version ${current.version}"
        },
        409,
    )

    // ---- reading -------------------------------------------------------------------------------

    /** The team's skills by name, switched-off ones included; with [query], those whose name or description has every word. */
    /**
     * What tells one team's library from any other's on a plugin's machine. A hosted team's id is
     * unique already; the home team is "home" on every install, so it gets a random id, made once
     * and kept in the database. Not a secret.
     */
    fun libraryId(): String {
        if (Tenant.id != Tenant.HOME) return Tenant.id
        fun stored() = db.one("SELECT value FROM server_settings WHERE team_id = :team AND key = ?", LIBRARY_ID) { it.getString(1) }
        return stored() ?: run {
            db.update(
                "INSERT INTO server_settings (team_id, key, value, updated_at) VALUES (:team, ?, ?, ?) ON CONFLICT (team_id, key) DO NOTHING",
                LIBRARY_ID, Tenant.HOME + "-" + UUID.randomUUID().toString().replace("-", ""), feed.now(),
            )
            stored()!!
        }
    }

    fun list(query: String? = null): List<SkillRow> {
        val words = query.orEmpty().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val all = db.query("SELECT $COLUMNS FROM skills WHERE team_id = :team AND deleted_at IS NULL ORDER BY name") { row(it) }
        return all.filter { skill -> words.all { it in skill.name || it in skill.description.lowercase() } }
    }

    fun find(name: String): SkillRow? = db.one("SELECT $COLUMNS FROM skills WHERE team_id = :team AND name = ? AND deleted_at IS NULL", name) { row(it) }

    fun get(name: String): SkillRow = find(name.jsTrim()) ?: throw notFound("no such skill: ${name.jsTrim().take(SkillRules.MAX_NAME)}")

    /** [skill]'s files at [version] (now, unless named), sorted by path. */
    fun files(skill: SkillRow, version: Long = skill.version): List<SkillFile> = db.one(
        "SELECT files FROM skill_versions WHERE team_id = :team AND skill_id = ? AND version = ?", skill.id, version,
    ) { decode(it.getString(1)) } ?: throw notFound("no version $version of ${skill.name}")

    /** The kept versions of [skill], newest first. */
    fun versions(skill: SkillRow): List<VersionRow> = db.query(
        "SELECT $VERSION_COLUMNS FROM skill_versions WHERE team_id = :team AND skill_id = ? ORDER BY version DESC", skill.id,
    ) { versionRow(it) }

    fun version(skill: SkillRow, version: Long): VersionRow = db.one(
        "SELECT $VERSION_COLUMNS FROM skill_versions WHERE team_id = :team AND skill_id = ? AND version = ?", skill.id, version,
    ) { versionRow(it) } ?: throw notFound("no version $version of ${skill.name}")

    /** The owner, an admin, or whoever made it: they may switch it off, restore an old version or delete it. */
    fun canManage(skill: SkillRow, person: People.Person): Boolean =
        person.role.rank >= People.Role.ADMIN.rank || skill.createdBy == Viewer.MEMBER + person.id

    // ---- writing -------------------------------------------------------------------------------

    /** A new skill at version 1, its frontmatter written from [name] and [description]. */
    fun create(name: String, description: String, instructions: String, files: List<SkillFile>, note: String?, actor: String): SkillRow {
        SkillRules.checkName(name)
        val line = description.jsTrim()
        SkillRules.checkDescription(line)
        if (files.any { it.path.equals(SkillRules.SKILL_MD, ignoreCase = true) }) {
            throw invalid("leave ${SkillRules.SKILL_MD} out of files: it is written from name, description and instructions")
        }
        return createFolder(name, listOf(SkillFile(SkillRules.SKILL_MD, Frontmatter.write(name, line, instructions))) + files, note, actor)
    }

    /** A new skill from a whole folder, its SKILL.md as written. */
    fun createFolder(name: String, files: List<SkillFile>, note: String?, actor: String): SkillRow = feed.op {
        val description = SkillRules.check(name, files)
        val said = checkNote(note)
        find(name)?.let { throw Conflict(it, null) }
        val count = db.one("SELECT count(*) FROM skills WHERE team_id = :team AND deleted_at IS NULL") { it.getInt(1) } ?: 0
        if (count >= MAX_SKILLS) throw invalid("a team holds at most $MAX_SKILLS skills: delete one you no longer need first")
        val now = feed.now()
        // A name used before carries on its version numbers: a save based on the old skill must not fit the new one.
        val last = deletedVersion(name)
        val skill = SkillRow(Ulid.next(now), name, description, last + 1, true, SkillRules.digest(files), files.size, actor, now, actor, now)
        try {
            db.transaction {
                db.update(
                    "INSERT INTO skills (team_id, id, name, description, version, enabled, digest, file_count, created_by, created_at, updated_by, updated_at) " +
                        "VALUES (:team, ?, ?, ?, ?, 1, ?, ?, ?, ?, ?, ?)",
                    skill.id, name, description, skill.version, skill.digest, skill.fileCount, actor, now, actor, now,
                )
                keepVersion(skill, files, said, null)
                // Another server on this database may have made and deleted the name since [last] was read.
                if (deletedVersion(name) >= skill.version) throw taken(name)
            }
        } catch (e: SQLException) {
            if (!isNameTaken(e)) throw e
            // Someone made it a moment ago.
            find(name)?.let { throw Conflict(it, null) }
            throw taken(name)
        }
        announce(skill, "created")
        skill
    }

    /** The highest version a deleted skill called [name] reached, or 0. */
    private fun deletedVersion(name: String): Long =
        db.one("SELECT max(version) FROM skills WHERE team_id = :team AND name = ? AND deleted_at IS NOT NULL", name) { it.getLong(1) } ?: 0

    private fun taken(name: String) = DomainError("conflict", "someone else just made or deleted a skill called $name: try again", 409)

    /** Whether [e] is the unique index on live names (Postgres names the index, SQLite the columns). */
    private fun isNameTaken(e: SQLException): Boolean {
        val message = e.message.orEmpty()
        return "UNIQUE constraint failed: skills.team_id, skills.name" in message || (e.sqlState == "23505" && "\"skills_name\"" in message)
    }

    /** Save a change to [name] based on [baseVersion]; [Conflict] when it has moved past that. */
    fun edit(name: String, baseVersion: Long, change: Change, actor: String): SkillRow = feed.op {
        val skill = get(name)
        if (baseVersion != skill.version) throw Conflict(skill, baseVersion)
        save(skill, apply(files(skill), change), checkNote(change.note), actor, null)
    }

    /** Save version [version]'s files again, as a new version. */
    fun restore(checked: SkillRow, version: Long, baseVersion: Long, actor: String): SkillRow = feed.op {
        val skill = live(checked)
        if (baseVersion != skill.version) throw Conflict(skill, baseVersion)
        save(skill, files(skill, version), null, actor, version)
    }

    /**
     * [checked] as it is now, by id: [canManage] was asked about that row, and by now its name may
     * belong to a new skill that someone else made.
     */
    private fun live(checked: SkillRow): SkillRow =
        db.one("SELECT $COLUMNS FROM skills WHERE team_id = :team AND id = ? AND deleted_at IS NULL", checked.id) { row(it) }
            ?: throw gone(checked)

    private fun gone(skill: SkillRow) = notFound("no such skill: ${skill.name}")

    private fun save(skill: SkillRow, files: List<SkillFile>, note: String?, actor: String, restoredFrom: Long?): SkillRow {
        val description = SkillRules.check(skill.name, files)
        val digest = SkillRules.digest(files)
        if (digest == skill.digest && restoredFrom == null) return skill
        val now = feed.now()
        val saved = skill.copy(description = description, version = skill.version + 1, digest = digest, fileCount = files.size, updatedBy = actor, updatedAt = now)
        db.transaction {
            val changed = db.update(
                "UPDATE skills SET description = ?, version = ?, digest = ?, file_count = ?, updated_by = ?, updated_at = ? " +
                    "WHERE team_id = :team AND id = ? AND version = ? AND deleted_at IS NULL",
                description, saved.version, digest, saved.fileCount, actor, now, skill.id, skill.version,
            )
            // Another save got in between this read and write.
            if (changed == 0) throw Conflict(get(skill.name), skill.version)
            keepVersion(saved, files, note, restoredFrom)
        }
        announce(saved, if (restoredFrom != null) "restored" else "edited")
        return saved
    }

    /** Switch a skill on or off: agents are only given the ones that are on. No new version. */
    fun setEnabled(checked: SkillRow, enabled: Boolean): SkillRow = feed.op {
        val skill = live(checked)
        if (skill.enabled == enabled) return@op skill
        val changed = db.update("UPDATE skills SET enabled = ? WHERE team_id = :team AND id = ? AND deleted_at IS NULL", if (enabled) 1 else 0, skill.id)
        if (changed == 0) throw gone(skill)
        val now = skill.copy(enabled = enabled)
        announce(now, if (enabled) "enabled" else "disabled")
        now
    }

    /** Delete a skill: its text and versions go, a tombstone row stays, and the name is free again. */
    fun delete(checked: SkillRow): SkillRow = feed.op {
        val skill = live(checked)
        db.transaction {
            val changed = db.update(
                "UPDATE skills SET deleted_at = ?, description = '', digest = '' WHERE team_id = :team AND id = ? AND deleted_at IS NULL",
                feed.now(), skill.id,
            )
            if (changed == 0) throw gone(skill)
            db.update("DELETE FROM skill_versions WHERE team_id = :team AND skill_id = ?", skill.id)
        }
        announce(skill, "deleted")
        skill
    }

    private fun apply(current: List<SkillFile>, change: Change): List<SkillFile> {
        val files = LinkedHashMap<String, SkillFile>()
        for (file in change.folder ?: current) files[file.path] = file
        if (change.folder != null && files.size != change.folder.size) throw invalid("a path is in files twice")
        if (change.files.map { it.path }.toSet().size != change.files.size) throw invalid("a path is in files twice")
        for (file in change.files) files[file.path] = file
        for (path in change.deleteFiles) {
            if (path == SkillRules.SKILL_MD) throw invalid("${SkillRules.SKILL_MD} can't be deleted: every skill needs it")
            files.remove(path) ?: throw invalid("no file ${JsText.quote(path)} to delete")
        }
        fun skillMd() = files[SkillRules.SKILL_MD] ?: throw invalid("${SkillRules.SKILL_MD} is required")
        fun setSkillMd(content: String) { files[SkillRules.SKILL_MD] = skillMd().copy(content = content) }
        change.instructions?.let { setSkillMd(Frontmatter.parse(skillMd().content).withBody(it)) }
        change.edits.forEachIndexed { i, edit ->
            val file = files[edit.path] ?: throw invalid("edits[$i]: no file ${JsText.quote(edit.path)}")
            val at = file.content.indexOf(edit.old)
            if (edit.old.isEmpty() || at < 0) throw invalid("edits[$i]: old_str was not found in ${edit.path}")
            if (file.content.indexOf(edit.old, at + 1) >= 0) throw invalid("edits[$i]: old_str is in ${edit.path} more than once; copy more around it")
            files[edit.path] = file.copy(content = file.content.replaceRange(at, at + edit.old.length, edit.new))
        }
        change.description?.let {
            val line = it.jsTrim()
            SkillRules.checkDescription(line)
            val front = Frontmatter.parse(skillMd().content)
            if (front.description != line) setSkillMd(front.withDescription(line))
        }
        return files.values.sortedBy { it.path }
    }

    private fun checkNote(note: String?): String? = note?.jsTrim()?.takeIf { it.isNotEmpty() }
        ?.also { if (it.length > MAX_NOTE) throw invalid("note must be at most $MAX_NOTE characters") }

    private fun keepVersion(skill: SkillRow, files: List<SkillFile>, note: String?, restoredFrom: Long?) {
        db.update(
            "INSERT INTO skill_versions (team_id, id, skill_id, version, description, files, file_count, note, digest, saved_by, saved_at, restored_from) " +
                "VALUES (:team, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            Ulid.next(skill.updatedAt), skill.id, skill.version, skill.description, encode(files), files.size, note, skill.digest,
            skill.updatedBy, skill.updatedAt, restoredFrom,
        )
        db.update("DELETE FROM skill_versions WHERE team_id = :team AND skill_id = ? AND version <= ?", skill.id, skill.version - KEEP_VERSIONS)
    }

    /** `skill.updated`: the apps reload, and the plugins fetch. It is no message and counts as nothing. */
    private fun announce(skill: SkillRow, change: String) {
        feed.publish("skill.updated", buildJsonObject {
            put("name", skill.name)
            put("version", skill.version)
            put("change", change)
        })
    }

    private fun row(rs: ResultSet) = SkillRow(
        rs.getString("id"), rs.getString("name"), rs.getString("description"), rs.getLong("version"), rs.getInt("enabled") != 0,
        rs.getString("digest"), rs.getInt("file_count"),
        rs.getString("created_by"), rs.getLong("created_at"), rs.getString("updated_by"), rs.getLong("updated_at"),
    )

    private fun versionRow(rs: ResultSet) = VersionRow(
        rs.getLong("version"), rs.getString("description"), rs.getInt("file_count"), rs.getString("note"),
        rs.getString("saved_by"), rs.getLong("saved_at"), rs.getLong("restored_from").takeUnless { rs.wasNull() },
    )

    private fun encode(files: List<SkillFile>): String = JsonArray(files.sortedBy { it.path }.map { json(it) }).toString()

    private fun decode(text: String): List<SkillFile> = Json.parseToJsonElement(text).jsonArray.map {
        val o = it.jsonObject
        SkillFile(o["path"]!!.jsonPrimitive.content, o["content"]!!.jsonPrimitive.content, o["executable"]!!.jsonPrimitive.booleanOrNull == true)
    }

    companion object {
        private const val LIBRARY_ID = "skills_library_id"
        const val MAX_SKILLS = 200
        const val KEEP_VERSIONS = 50
        const val MAX_NOTE = 500

        private const val COLUMNS = "id, name, description, version, enabled, digest, file_count, created_by, created_at, updated_by, updated_at"
        private const val VERSION_COLUMNS = "version, description, file_count, note, saved_by, saved_at, restored_from"

        fun json(file: SkillFile): JsonObject = buildJsonObject {
            put("path", file.path)
            put("content", JsonPrimitive(file.content))
            put("executable", file.executable)
        }
    }
}

val Feed.skills get() = Skills(this)
val dev.wildware.feed.server.App.skills get() = feed.skills
