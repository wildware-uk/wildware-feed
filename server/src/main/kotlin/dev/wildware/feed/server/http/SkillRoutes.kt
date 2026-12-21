package dev.wildware.feed.server.http

import dev.wildware.feed.server.App
import dev.wildware.feed.server.db.Viewer
import dev.wildware.feed.server.domain.Docs
import dev.wildware.feed.server.domain.Frontmatter
import dev.wildware.feed.server.domain.Js
import dev.wildware.feed.server.domain.SkillFile
import dev.wildware.feed.server.domain.SkillJson
import dev.wildware.feed.server.domain.SkillRules
import dev.wildware.feed.server.domain.Skills
import dev.wildware.feed.server.domain.docs
import dev.wildware.feed.server.domain.feed
import dev.wildware.feed.server.domain.forbidden
import dev.wildware.feed.server.domain.invalid
import dev.wildware.feed.server.domain.jsBoolean
import dev.wildware.feed.server.domain.jsNumber
import dev.wildware.feed.server.domain.jsString
import dev.wildware.feed.server.domain.notFound
import dev.wildware.feed.server.domain.skills
import dev.wildware.feed.server.media.Serve
import io.ktor.http.HttpMethod
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest

/**
 * The team's shared skills (migration 094, spec/18): the apps' routes under `/api/skills`, and the
 * plugins' under `/api/agent/skills`, which take an agent's bearer token.
 */
fun Route.skillRoutes(app: App) {
    fun RoutingContext.name() = call.parameters["name"] ?: ""
    fun RoutingContext.actor() = Viewer.MEMBER + call.person.id

    fun RoutingContext.summary(skill: Skills.SkillRow, names: Map<String, Docs.Who>): JsonObject = buildJsonObject {
        put("id", skill.id)
        put("name", skill.name)
        put("description", skill.description)
        put("version", skill.version)
        put("enabled", skill.enabled)
        put("fileCount", skill.fileCount)
        put("createdBy", names[skill.createdBy]?.json ?: JsonNull)
        put("updatedBy", names[skill.updatedBy]?.json ?: JsonNull)
        put("createdAt", Wire.isoOf(skill.createdAt))
        put("updatedAt", Wire.isoOf(skill.updatedAt))
        put("canManage", app.skills.canManage(skill, call.person))
    }

    fun names(skill: Skills.SkillRow) = app.feed.docs.names(listOf(skill.createdBy, skill.updatedBy))

    fun instructions(files: List<SkillFile>) = Frontmatter.parse(files.first { it.path == SkillRules.SKILL_MD }.content).body

    fun RoutingContext.full(skill: Skills.SkillRow): JsonObject {
        val files = app.skills.files(skill)
        return JsonObject(
            summary(skill, names(skill)) + mapOf(
                "instructions" to JsonPrimitive(instructions(files)),
                "files" to JsonArray(files.map { Skills.json(it) }),
            ),
        )
    }

    suspend fun RoutingContext.answer(status: Int, skill: Skills.SkillRow) =
        call.respondOwner(status, buildJsonObject { put("skill", full(skill)) })

    /** A refused save says what the skill is now, so the app can show both texts to merge. */
    suspend fun RoutingContext.saving(block: () -> Skills.SkillRow) {
        try {
            answer(200, block())
        } catch (e: Skills.Conflict) {
            call.respondOwner(409, buildJsonObject {
                Wire.error(e.code, e.message).forEach { (k, v) -> put(k, v) }
                e.baseVersion?.let { put("baseVersion", it) }
                put("skill", full(e.current))
            })
        }
    }

    fun version(value: JsonElement?, field: String): Long {
        val n = value.jsNumber ?: throw invalid("$field must be a whole number")
        if (!Js.isInteger(n) || n < 1) throw invalid("$field must be a whole number")
        return n.toLong()
    }

    fun optional(body: JsonObject, field: String): String? = body[field]?.takeIf { it != JsonNull }?.let { text(it, field) }

    /** The skill the path names, when this person may switch it off, restore or delete it. */
    fun RoutingContext.managed(): Skills.SkillRow {
        val skill = app.skills.get(name())
        if (!app.skills.canManage(skill, call.person)) throw forbidden("only the team's owner, an admin or whoever made this skill can do that")
        return skill
    }

    fun RoutingContext.versionJson(v: Skills.VersionRow, names: Map<String, Docs.Who>): JsonObject = buildJsonObject {
        put("version", v.version)
        put("description", v.description)
        put("note", v.note?.let(::JsonPrimitive) ?: JsonNull)
        put("savedBy", names[v.savedBy]?.json ?: JsonNull)
        put("savedAt", Wire.isoOf(v.savedAt))
        put("restoredFrom", v.restoredFrom?.let(::JsonPrimitive) ?: JsonNull)
        put("fileCount", v.fileCount)
    }

    endpoint(
        "/api/skills",
        HttpMethod.Get to {
            val list = app.skills.list(call.request.queryParameters["q"])
            val names = app.feed.docs.names(list.flatMap { listOf(it.createdBy, it.updatedBy) })
            call.respondOwner(200, buildJsonObject { put("skills", JsonArray(list.map { summary(it, names) })) })
        },
        HttpMethod.Post to {
            val body = call.jsonObjectBody(SKILL_BODY_MAX)
            val skill = app.skills.create(
                text(body["name"], "name"), text(body["description"], "description"), text(body["instructions"], "instructions"),
                SkillJson.files(body["files"], "files"), optional(body, "note"), actor(),
            )
            answer(201, skill)
        },
    )

    endpoint(
        "/api/skills/{name}",
        HttpMethod.Get to { answer(200, app.skills.get(name())) },
        HttpMethod.Put to {
            val body = call.jsonObjectBody(SKILL_BODY_MAX)
            val base = version(body["baseVersion"], "baseVersion")
            val change = Skills.Change(
                files = SkillJson.files(body["files"], "files"),
                deleteFiles = SkillJson.paths(body["deleteFiles"], "deleteFiles"),
                instructions = optional(body, "instructions"),
                description = optional(body, "description"),
                note = optional(body, "note"),
            )
            if (change.files.isEmpty() && change.deleteFiles.isEmpty() && change.instructions == null && change.description == null) {
                throw invalid("send a new description, instructions, files or deleteFiles")
            }
            saving { app.skills.edit(name(), base, change, actor()) }
        },
        HttpMethod.Delete to {
            val skill = app.skills.delete(managed())
            call.respondOwner(200, buildJsonObject { put("skill", buildJsonObject { put("id", skill.id); put("name", skill.name); put("deleted", true) }) })
        },
    )

    endpoint(
        "/api/skills/{name}/versions",
        HttpMethod.Get to {
            val versions = app.skills.versions(app.skills.get(name()))
            val names = app.feed.docs.names(versions.map { it.savedBy })
            call.respondOwner(200, buildJsonObject {
                put("versions", JsonArray(versions.map { versionJson(it, names) }))
                put("kept", Skills.KEEP_VERSIONS)
            })
        },
    )

    endpoint(
        "/api/skills/{name}/versions/{version}",
        HttpMethod.Get to {
            val n = call.parameters["version"]?.toLongOrNull()?.takeIf { it >= 1 } ?: throw invalid("version must be a whole number")
            val skill = app.skills.get(name())
            val v = app.skills.version(skill, n)
            val files = app.skills.files(skill, n)
            val json = versionJson(v, app.feed.docs.names(listOf(v.savedBy))) + mapOf(
                "instructions" to JsonPrimitive(instructions(files)),
                "files" to JsonArray(files.map { Skills.json(it) }),
            )
            call.respondOwner(200, buildJsonObject { put("version", JsonObject(json)) })
        },
    )

    endpoint(
        "/api/skills/{name}/restore",
        HttpMethod.Post to {
            val body = call.jsonObjectBody()
            val v = version(body["version"], "version")
            val base = version(body["baseVersion"], "baseVersion")
            val skill = managed()
            saving { app.skills.restore(skill, v, base, actor()) }
        },
    )

    endpoint(
        "/api/skills/{name}/enabled",
        HttpMethod.Post to {
            val body = call.jsonObjectBody()
            val enabled = body["enabled"].jsBoolean ?: throw invalid("enabled must be true or false")
            answer(200, app.skills.setEnabled(managed(), enabled))
        },
    )

    // ---- the plugins' side, by agent token ------------------------------------------------------

    endpoint(
        "/api/agent/skills",
        HttpMethod.Get to {
            call.agentFor(app, app.skillReadLimiter, mcpStyle = false, teamLimiter = app.teamSkillReadLimiter) ?: return@to
            val body = buildJsonObject {
                put("team", app.skills.libraryId())
                put("skills", JsonArray(app.skills.list().filter { it.enabled }.map { buildJsonObject {
                    put("name", it.name)
                    put("description", it.description)
                    put("version", it.version)
                    put("digest", it.digest)
                } }))
            }
            val etag = "\"" + MessageDigest.getInstance("SHA-256").digest(Wire.encode(body).toByteArray()).joinToString("") { "%02x".format(it) } + "\""
            val headers = arrayOf("Cache-Control" to "no-cache", "ETag" to etag)
            if (Serve.notModified(call.request.headers["If-None-Match"], etag)) return@to call.respondRaw(304, "", null, *headers)
            call.respondJson(200, body, Wire.JSON_UTF8, *headers)
        },
    )

    endpoint(
        "/api/agent/skills/{name}",
        HttpMethod.Get to {
            call.agentFor(app, app.skillReadLimiter, mcpStyle = false, teamLimiter = app.teamSkillReadLimiter) ?: return@to
            // A switched-off skill is not there, as far as a plugin goes.
            val skill = app.skills.find(name())?.takeIf { it.enabled } ?: throw notFound("no such skill: ${name().take(SkillRules.MAX_NAME)}")
            call.respondJson(200, buildJsonObject {
                put("name", skill.name)
                put("description", skill.description)
                put("version", skill.version)
                put("digest", skill.digest)
                put("files", JsonArray(app.skills.files(skill).map { Skills.json(it) }))
            }, Wire.JSON_UTF8, "Cache-Control" to "no-store")
        },
        HttpMethod.Put to {
            val agent = call.agentFor(app, app.skillWriteLimiter, mcpStyle = false) ?: return@to
            val body = call.jsonObjectBody(SKILL_BODY_MAX)
            if ("baseVersion" !in body) throw invalid("baseVersion is required: null to make a new skill, or the version you changed")
            val base = body["baseVersion"].takeIf { it != JsonNull }?.let { version(it, "baseVersion") }
            val files = SkillJson.files(body["files"], "files")
            val note = optional(body, "note")
            val author = Viewer.AGENT + agent.id
            try {
                val skill = if (base == null) app.skills.createFolder(name(), files, note, author)
                else app.skills.edit(name(), base, Skills.Change(folder = files, note = note), author)
                call.respondJson(if (base == null) 201 else 200, buildJsonObject {
                    put("name", skill.name)
                    put("description", skill.description)
                    put("version", skill.version)
                    put("digest", skill.digest)
                }, Wire.JSON_UTF8, "Cache-Control" to "no-store")
            } catch (e: Skills.Conflict) {
                call.respondJson(409, buildJsonObject {
                    Wire.error(e.code, e.message).forEach { (k, v) -> put(k, v) }
                    put("version", e.current.version)
                }, Wire.JSON_UTF8, "Cache-Control" to "no-store")
            }
        },
    )
}

/** A skill is at most 512 KB of text; as JSON, with every character escaped, it may be several times that. */
private const val SKILL_BODY_MAX = 8 * SkillRules.MAX_BYTES
