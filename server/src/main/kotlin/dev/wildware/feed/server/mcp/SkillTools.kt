package dev.wildware.feed.server.mcp

import dev.wildware.feed.server.App
import dev.wildware.feed.server.domain.Docs
import dev.wildware.feed.server.domain.Js
import dev.wildware.feed.server.domain.SkillFile
import dev.wildware.feed.server.domain.SkillJson
import dev.wildware.feed.server.domain.SkillRules
import dev.wildware.feed.server.domain.Skills
import dev.wildware.feed.server.domain.docs
import dev.wildware.feed.server.domain.feed
import dev.wildware.feed.server.domain.invalid
import dev.wildware.feed.server.domain.jsNumber
import dev.wildware.feed.server.domain.jsString
import dev.wildware.feed.server.domain.notFound
import dev.wildware.feed.server.domain.skills
import dev.wildware.feed.server.http.Wire
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The team's shared skills (spec/18): list_skills, read_skill, create_skill, edit_skill. */
fun ToolRegistry.registerSkillTools(app: App) {
    fun who(names: Map<String, Docs.Who>, principal: String) =
        names[principal]?.let { buildJsonObject { put("kind", it.kind); put("name", it.name) } } ?: JsonNull

    fun summary(skill: Skills.SkillRow, names: Map<String, Docs.Who> = app.feed.docs.names(listOf(skill.updatedBy))): JsonObject = buildJsonObject {
        put("name", skill.name)
        put("description", skill.description)
        put("version", skill.version)
        put("enabled", skill.enabled)
        put("updated_by", who(names, skill.updatedBy))
        put("updated_at", Wire.isoOf(skill.updatedAt))
        put("files", skill.fileCount)
    }

    fun saved(text: String, skill: Skills.SkillRow) = ToolResult.ok(text, buildJsonObject { put("skill", summary(skill)) })

    fun ToolCall.required(field: String): String = args[field].jsString ?: throw invalid("$field is required")
    fun ToolCall.optional(field: String): String? = args[field]?.takeIf { it != JsonNull }?.let { it.jsString ?: throw invalid("$field must be a string") }

    fun conflict(e: Skills.Conflict): ToolResult {
        val by = app.feed.docs.names(listOf(e.current.updatedBy))[e.current.updatedBy]?.name ?: "someone"
        return ToolResult.failed("conflict", "${e.message}. It was last saved by $by at ${Wire.isoOf(e.current.updatedAt)}. Nothing was saved.")
    }

    register("list_skills") { call ->
        val list = app.skills.list(call.optional("query"))
        val names = app.feed.docs.names(list.map { it.updatedBy })
        val text = if (list.isEmpty()) "No shared skills match. create_skill makes one for the whole team."
        else "${list.size} shared skill${if (list.size == 1) "" else "s"}. read_skill {name} gives one's instructions."
        ToolResult.ok(text, buildJsonObject { put("skills", JsonArray(list.map { summary(it, names) })) })
    }

    register("read_skill") { call ->
        val skill = app.skills.get(call.required("name"))
        val files = app.skills.files(skill)
        val path = call.optional("path")
        val off = if (skill.enabled) "" else " It is switched off: agents aren't given it."
        if (path != null) {
            val file = files.firstOrNull { it.path == path }
                ?: throw notFound("no file called $path in ${skill.name}: it has ${files.joinToString(", ") { it.path }}")
            return@register ToolResult.ok("${file.path} of ${skill.name}, version ${skill.version}.$off", buildJsonObject {
                put("name", skill.name)
                put("version", skill.version)
                put("file", Skills.json(file))
            })
        }
        ToolResult.ok("${skill.name}, version ${skill.version}.$off", buildJsonObject {
            put("skill", JsonObject(summary(skill) - "files" + mapOf(
                "content" to kotlinx.serialization.json.JsonPrimitive(files.first { it.path == SkillRules.SKILL_MD }.content),
                "other_files" to JsonArray(files.filter { it.path != SkillRules.SKILL_MD }.map { f: SkillFile ->
                    buildJsonObject {
                        put("path", f.path)
                        put("bytes", f.content.toByteArray().size)
                        put("executable", f.executable)
                    }
                }),
            )))
        })
    }

    register("create_skill") { call ->
        try {
            val skill = app.skills.create(
                call.required("name"), call.required("description"), call.required("instructions"),
                SkillJson.files(call.args["files"], "files"), call.optional("note"), call.author,
            )
            saved("Made ${skill.name}: everyone on the team can use it now.", skill)
        } catch (e: Skills.Conflict) {
            conflict(e)
        }
    }

    register("edit_skill") { call ->
        val name = call.required("name")
        val n = call.args["base_version"].jsNumber ?: throw invalid("base_version is required: the version you read (read_skill gives it)")
        if (!Js.isInteger(n) || n < 1) throw invalid("base_version must be a whole number")
        val change = Skills.Change(
            files = SkillJson.files(call.args["files"], "files"),
            deleteFiles = SkillJson.paths(call.args["delete_files"], "delete_files"),
            instructions = call.optional("instructions"),
            edits = SkillJson.edits(call.args["edits"], "edits"),
            description = call.optional("description"),
            note = call.optional("note"),
        )
        if (change.files.isEmpty() && change.deleteFiles.isEmpty() && change.instructions == null && change.edits.isEmpty() && change.description == null) {
            throw invalid("send a change: description, instructions, edits, files or delete_files")
        }
        try {
            val skill = app.skills.edit(name, n.toLong(), change, call.author)
            saved(if (skill.version == n.toLong()) "Nothing differed: ${skill.name} stays at version ${skill.version}." else "Saved ${skill.name}, version ${skill.version}.", skill)
        } catch (e: Skills.Conflict) {
            conflict(e)
        }
    }
}
