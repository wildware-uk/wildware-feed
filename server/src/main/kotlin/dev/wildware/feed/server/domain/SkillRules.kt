package dev.wildware.feed.server.domain

import java.security.MessageDigest

/** One file of a skill: a relative `/`-separated [path] and its text. */
data class SkillFile(val path: String, val content: String, val executable: Boolean = false)

/**
 * What a shared skill may hold (spec/18). Every save goes through here, whoever makes it, and every
 * refusal says which field or file to change.
 */
object SkillRules {
    const val MAX_NAME = 64
    const val MAX_DESCRIPTION = 1024
    const val MAX_PATH = 200
    const val MAX_FILES = 50
    const val MAX_BYTES = 512 * 1024
    const val SKILL_MD = "SKILL.md"

    private val NAME = Regex("[a-z0-9]+(-[a-z0-9]+)*")
    private val PART = Regex("[A-Za-z0-9._-]+")

    /** Claude's run-on-load forms: `!` right before a backtick command, and a fence opened with `!`. */
    private val RUN_INLINE = Regex("(?<!`)!`[^`]+`")
    private val RUN_FENCE = Regex("(```|~~~)[ \\t]*!")

    fun checkName(name: String) {
        if (name.length > MAX_NAME || !NAME.matches(name)) {
            throw invalid("name must be lowercase letters and digits, in words joined by single hyphens, at most $MAX_NAME characters (like deploy-notes)")
        }
        if (name == "synced" || name.startsWith("anthropic") || name.startsWith("claude")) {
            throw invalid("name ${JsText.quote(name)} is reserved: it can't be \"synced\" or start with \"anthropic\" or \"claude\"")
        }
    }

    fun checkDescription(description: String) {
        if (description.isBlank()) throw invalid("description is required: what the skill does and when to use it")
        if (description.length > MAX_DESCRIPTION) throw invalid("description must be at most $MAX_DESCRIPTION characters")
        if (description.any { it.isISOControl() || it == '\u2028' || it == '\u2029' || it == '\u0085' }) throw invalid("description must be one line, without control characters")
        if ('<' in description || '>' in description) throw invalid("description can't contain < or >")
        // Claude Code ends the frontmatter at the first --- it meets, even mid-line.
        if ("---" in description) throw invalid("description can't contain ---: it would end SKILL.md's frontmatter early")
    }

    /** Check a whole skill folder, and answer the description its SKILL.md gives. */
    fun check(name: String, files: List<SkillFile>): String {
        checkName(name)
        if (files.size > MAX_FILES) throw invalid("a skill holds at most $MAX_FILES files; this has ${files.size}")
        val seen = HashMap<String, String>()
        var bytes = 0L
        for (file in files) {
            checkPath(file.path)
            seen.put(file.path.lowercase(), file.path)?.let { throw invalid("two paths are the same when case is ignored: ${JsText.quote(it)} and ${JsText.quote(file.path)}") }
            if ('\u0000' in file.content || hasLoneSurrogate(file.content)) throw invalid("${file.path} is not text: a skill holds only UTF-8 text files, without NUL")
            bytes += file.content.toByteArray(Charsets.UTF_8).size
            if (RUN_INLINE.containsMatchIn(file.content)) {
                throw invalid("${file.path} has !`…`, which runs a command as the skill loads: a shared skill can't do that. Put a space after the ! or drop it")
            }
            if (RUN_FENCE.containsMatchIn(file.content)) {
                throw invalid("${file.path} has a ```! fence, which runs as the skill loads: a shared skill can't do that. Open it with ```sh")
            }
        }
        for (path in seen.keys) {
            var slash = path.indexOf('/')
            while (slash >= 0) {
                seen[path.substring(0, slash)]?.let { throw invalid("path ${JsText.quote(it)} is both a file and a folder") }
                slash = path.indexOf('/', slash + 1)
            }
        }
        if (bytes > MAX_BYTES) throw invalid("a skill holds at most 512 KB of text in all; this has $bytes bytes")
        val skill = files.firstOrNull { it.path == SKILL_MD } ?: throw invalid("$SKILL_MD is required, at the top of the folder and spelled exactly so")
        val front = Frontmatter.parse(skill.content)
        val named = front.name ?: throw invalid("$SKILL_MD frontmatter needs name: $name")
        if (named != name) throw invalid("$SKILL_MD frontmatter name is ${JsText.quote(named)}: it must be the skill's name, $name (a name is fixed once made)")
        val description = front.description ?: throw invalid("$SKILL_MD frontmatter needs a description")
        checkDescription(description)
        return description
    }

    /** Made by Windows or Python by itself: the plugins refuse them, so a skill holding one would never sync. */
    private val CLUTTER = setOf("desktop.ini", "thumbs.db", "__pycache__")

    private fun checkPath(path: String) {
        if (path.split('/').any { it.lowercase() in CLUTTER }) {
            throw invalid("bad path ${JsText.quote(path.take(MAX_PATH))}: a skill can't hold desktop.ini, Thumbs.db or __pycache__; leave that file out")
        }
        val parts = path.split('/')
        // Codex reads agents/openai.yaml as the skill's settings, and lists a nested SKILL.md as a skill of its own.
        if (parts.size > 1 && parts.first().lowercase() == "agents") {
            throw invalid("bad path ${JsText.quote(path.take(MAX_PATH))}: a skill can't hold a top-level agents/ folder, which Codex reads as settings; rename the folder")
        }
        if (path != SKILL_MD && parts.last().equals(SKILL_MD, ignoreCase = true)) {
            throw invalid("bad path ${JsText.quote(path.take(MAX_PATH))}: only the file at the top may be called $SKILL_MD; rename this one")
        }
        val bad = path.length > MAX_PATH || path.split('/').any { !PART.matches(it) || it.startsWith('.') }
        if (bad) {
            throw invalid(
                "bad path ${JsText.quote(path.take(MAX_PATH))}: a path is relative, at most $MAX_PATH characters, " +
                    "its parts joined by / and made of A-Z a-z 0-9 . _ -, none starting with a dot",
            )
        }
    }

    private fun hasLoneSurrogate(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c.isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) i += 2
            else if (c.isSurrogate()) return true
            else i++
        }
        return false
    }

    /**
     * Lowercase hex SHA-256 of the files sorted by path (byte order), each as
     * `path \0 (x|-) \0 content \0` in UTF-8. The plugins compute the same.
     */
    fun digest(files: List<SkillFile>): String {
        val sha = MessageDigest.getInstance("SHA-256")
        // Paths are ASCII ([checkPath]), so string order is byte order.
        for (file in files.sortedBy { it.path }) {
            sha.update("${file.path}\u0000${if (file.executable) "x" else "-"}\u0000${file.content}\u0000".toByteArray(Charsets.UTF_8))
        }
        return sha.digest().joinToString("") { "%02x".format(it) }
    }
}
