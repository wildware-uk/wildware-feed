package dev.wildware.agents

import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import kotlin.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * Shared skills (`/api/skills`): a team's folders of instructions that agents load by name. Each is
 * a SKILL.md and any other text files. A save names the version it started from, so one someone
 * else beat is refused and nothing of theirs is written over. A dashboard from before skills
 * answers 404.
 */

/** A skill as the list shows it. [canManage]: this person may switch it off, restore or delete it. */
@Serializable
data class SkillSummary(
    val id: String = "",
    val name: String = "",
    val description: String = "",
    val version: Long = 0,
    val enabled: Boolean = true,
    val fileCount: Int = 1,
    val createdBy: DocAuthor = DocAuthor(),
    val updatedBy: DocAuthor = DocAuthor(),
    val createdAt: String = "",
    val updatedAt: String = "",
    val canManage: Boolean = false,
) {
    val createdAtMillis: Long get() = isoMillis(createdAt)
    val updatedAtMillis: Long get() = isoMillis(updatedAt)
}

/** One text file of a skill, SKILL.md among them. */
@Serializable
data class SkillFile(val path: String = "", val content: String = "", val executable: Boolean = false)

/** One skill in full. [instructions] is SKILL.md without its frontmatter. */
@Serializable
data class Skill(
    val id: String = "",
    val name: String = "",
    val description: String = "",
    val version: Long = 0,
    val enabled: Boolean = true,
    val fileCount: Int = 1,
    val createdBy: DocAuthor = DocAuthor(),
    val updatedBy: DocAuthor = DocAuthor(),
    val createdAt: String = "",
    val updatedAt: String = "",
    val canManage: Boolean = false,
    val instructions: String = "",
    val files: List<SkillFile> = emptyList(),
) {
    val updatedAtMillis: Long get() = isoMillis(updatedAt)
}

/** One kept version. The list leaves [instructions] and [files] empty; asking for one fills them. */
@Serializable
data class SkillVersion(
    val version: Long = 0,
    val description: String = "",
    val note: String? = null,
    val savedBy: DocAuthor = DocAuthor(),
    val savedAt: String = "",
    val restoredFrom: Long? = null,
    val fileCount: Int = 1,
    val instructions: String = "",
    val files: List<SkillFile> = emptyList(),
) {
    val savedAtMillis: Long get() = isoMillis(savedAt)
}

/** A skill's kept versions, newest first; the dashboard keeps the newest [kept]. */
@Serializable
data class SkillVersions(val versions: List<SkillVersion> = emptyList(), val kept: Int = 50)

/** A skill changed, as `skill.updated` tells it: "created", "edited", "restored", "enabled", "disabled" or "deleted". */
data class SkillChange(val name: String, val version: Long, val change: String)

/** What a save or a restore came to. */
sealed interface SkillSave {
    data class Saved(val skill: Skill) : SkillSave
    /** Someone saved first: nothing was written over, and [theirs] is the skill as it is now. */
    data class Conflict(val message: String, val theirs: Skill) : SkillSave
}

private val SkillName = Regex("^[a-z0-9]+(-[a-z0-9]+)*$")

/** Why [name] can't name a skill, in plain words; null when it can. */
fun skillNameProblem(name: String): String? = when {
    name.isEmpty() -> "Give it a name."
    name.length > 64 -> "A name can be 64 characters at most."
    !SkillName.matches(name) -> "Use small letters, numbers and single hyphens, like release-notes."
    name == "synced" || name.startsWith("anthropic") || name.startsWith("claude") -> "That name is reserved. Choose another."
    else -> null
}

/** Why [description] can't describe a skill, in plain words; null when it can. */
fun skillDescriptionProblem(description: String): String? = when {
    description.isBlank() -> "Say in a line what it is for and when to use it."
    description.length > 1024 -> "A description can be 1024 characters at most."
    '\n' in description || '\r' in description -> "Keep the description on one line."
    '<' in description || '>' in description -> "A description can't have < or > in it."
    else -> null
}

@Serializable
private data class SkillsBody(val skills: List<SkillSummary> = emptyList())

@Serializable
private data class SkillBody(val skill: Skill)

@Serializable
private data class SkillVersionBody(val version: SkillVersion)

@Serializable
private data class SkillConflictBody(val message: String? = null, val skill: Skill? = null)

/** The team's skills matching [query], switched-off ones too; null on a dashboard without skills. */
@Throws(Exception::class)
suspend fun DashboardClient.skills(query: String = ""): List<SkillSummary>? {
    val answer = http.get("api/skills") {
        authorise()
        if (query.isNotBlank()) parameter("q", query)
    }
    if (answer.status.value == 404) return null
    return answer.decoded<SkillsBody>().skills
}

/** One skill in full; null when there is none by that name. */
@Throws(Exception::class)
suspend fun DashboardClient.skill(name: String): Skill? {
    val answer = http.get(path(name)) { authorise() }
    if (answer.status.value == 404) return null
    return answer.decoded<SkillBody>().skill
}

@Throws(Exception::class)
suspend fun DashboardClient.createSkill(name: String, description: String, instructions: String, note: String?): Skill =
    http.post("api/skills") {
        authorise()
        jsonBody(buildJsonObject {
            put("name", name)
            put("description", description)
            put("instructions", instructions)
            if (note != null) put("note", note)
        })
    }.decoded<SkillBody>().skill

/** Saves over version [baseVersion]. The files other than SKILL.md stay as they are. */
@Throws(Exception::class)
suspend fun DashboardClient.saveSkill(name: String, baseVersion: Long, description: String, instructions: String, note: String?): SkillSave {
    val answer = http.put(path(name)) {
        authorise()
        jsonBody(buildJsonObject {
            put("baseVersion", baseVersion)
            put("description", description)
            put("instructions", instructions)
            if (note != null) put("note", note)
        })
    }
    return savedOrBeaten(answer)
}

@Throws(Exception::class)
suspend fun DashboardClient.skillVersions(name: String): SkillVersions =
    http.get(path(name) + "/versions") { authorise() }.decoded()

@Throws(Exception::class)
suspend fun DashboardClient.skillVersion(name: String, version: Long): SkillVersion =
    http.get(path(name) + "/versions/$version") { authorise() }.decoded<SkillVersionBody>().version

/** Puts an old [version] back, as a new version on top of [baseVersion]. */
@Throws(Exception::class)
suspend fun DashboardClient.restoreSkill(name: String, version: Long, baseVersion: Long): SkillSave {
    val answer = http.post(path(name) + "/restore") {
        authorise()
        jsonBody(buildJsonObject {
            put("version", version)
            put("baseVersion", baseVersion)
        })
    }
    return savedOrBeaten(answer)
}

/** Switches a skill on or off; agents don't load one that is off. */
@Throws(Exception::class)
suspend fun DashboardClient.setSkillEnabled(name: String, enabled: Boolean): Skill =
    http.post(path(name) + "/enabled") {
        authorise()
        jsonBody(buildJsonObject { put("enabled", enabled) })
    }.decoded<SkillBody>().skill

@Throws(Exception::class)
suspend fun DashboardClient.deleteSkill(name: String) {
    http.delete(path(name)) { authorise() }.requireSuccess()
}

private fun path(name: String) = "api/skills/${name.encodeURLPathPart()}"

private fun HttpRequestBuilder.jsonBody(body: JsonObject) {
    contentType(ContentType.Application.Json)
    setBody(body)
}

private suspend fun DashboardClient.savedOrBeaten(answer: HttpResponse): SkillSave {
    if (answer.status.value != 409) return SkillSave.Saved(answer.decoded<SkillBody>().skill)
    val text = answer.bodyAsText()
    val body = runCatching { json.decodeFromString<SkillConflictBody>(text) }.getOrNull()
    val theirs = body?.skill ?: throw DashboardException(409, "conflict", body?.message ?: "The dashboard answered 409.")
    return SkillSave.Conflict(body.message ?: "Someone else saved first.", theirs)
}

/** The skill change [event] tells of, or a resync's; null for any other event. */
internal fun skillChange(event: StreamEvent): SkillChange? {
    if (event.type == StreamEvent.Resync) return SkillChange("", 0, "resync")
    if (event.type != "skill.updated") return null
    val p = event.payload ?: return null
    fun text(key: String) = (p[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
    val version = (p["version"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 0
    return SkillChange(text("name"), version, text("change"))
}

private fun isoMillis(text: String): Long = runCatching { Instant.parse(text).toEpochMilliseconds() }.getOrDefault(0L)
