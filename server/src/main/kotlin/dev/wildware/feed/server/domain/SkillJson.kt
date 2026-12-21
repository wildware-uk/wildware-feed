package dev.wildware.feed.server.domain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

/** Files and edits as a request names them, for the tools and both HTTP APIs. */
object SkillJson {
    private fun list(value: JsonElement?, field: String): List<JsonElement> = when (value) {
        null, JsonNull -> emptyList()
        is JsonArray -> value
        else -> throw invalid("$field must be a list")
    }

    private fun text(o: JsonObject, key: String, where: String): String = o[key].jsString ?: throw invalid("$where.$key must be a string")

    fun files(value: JsonElement?, field: String): List<SkillFile> = list(value, field).mapIndexed { i, item ->
        val o = item as? JsonObject ?: throw invalid("$field[$i] must be {path, content, executable?}")
        val executable = o["executable"]?.takeIf { it != JsonNull }
        SkillFile(
            text(o, "path", "$field[$i]"),
            text(o, "content", "$field[$i]"),
            executable != null && (executable.jsBoolean ?: throw invalid("$field[$i].executable must be true or false")),
        )
    }

    fun paths(value: JsonElement?, field: String): List<String> = list(value, field).mapIndexed { i, item ->
        item.jsString ?: throw invalid("$field[$i] must be a path")
    }

    fun edits(value: JsonElement?, field: String): List<Skills.Edit> = list(value, field).mapIndexed { i, item ->
        val o = item as? JsonObject ?: throw invalid("$field[$i] must be {path?, old_str, new_str}")
        val path = o["path"]?.takeIf { it != JsonNull }?.let { text(o, "path", "$field[$i]") } ?: SkillRules.SKILL_MD
        Skills.Edit(path, text(o, "old_str", "$field[$i]"), text(o, "new_str", "$field[$i]"))
    }
}
