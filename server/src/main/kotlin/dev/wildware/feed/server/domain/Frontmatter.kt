package dev.wildware.feed.server.domain

/**
 * SKILL.md's frontmatter, read strictly (spec/18): a small, plain part of YAML. Anything it can't
 * read is refused, never guessed at, so no other YAML reader can find more in it than we did.
 */
class Frontmatter private constructor(
    val name: String?,
    val description: String?,
    /** Everything after the closing `---` line. */
    val body: String,
    /** The file's lines up to and including the closing `---`, as written (any `\r` kept). */
    private val header: List<String>,
    private val descriptionLines: IntRange?,
) {
    /** The same file with [text] as its body. */
    fun withBody(text: String): String = header.joinToString("\n") + "\n" + text

    /** The same file with its description set to [value]; every other line stays. */
    fun withDescription(value: String): String {
        val at = descriptionLines ?: throw invalid("SKILL.md frontmatter needs a description")
        val cr = if (header[at.first].endsWith('\r')) "\r" else ""
        val lines = header.subList(0, at.first) + ("description: ${quoted(value)}$cr") + header.subList(at.last + 1, header.size)
        return lines.joinToString("\n") + "\n" + body
    }

    companion object {
        private val FIELDS = listOf("name", "description", "license", "compatibility", "metadata")
        private val KEY = Regex("([A-Za-z0-9_.-]+):(?:[ \\t]+(.*))?")

        /** Plain words YAML reads as something other than a string. */
        private val NOT_STRINGS = Regex("(?i)null|~|true|false|yes|no|on|off|y|n|[-+]?(\\.\\d+|\\d[\\d_]*(\\.\\d*)?([eE][-+]?\\d+)?)|[-+]?0[xXoObB][0-9a-fA-F_]+|[-+]?\\.(inf|nan)|\\d{4}-\\d\\d-\\d\\d.*")

        /** The frontmatter of a new skill. */
        fun write(name: String, description: String, body: String): String =
            "---\nname: ${if (NOT_STRINGS.matches(name)) quoted(name) else name}\ndescription: ${quoted(description)}\n---\n$body"

        private fun quoted(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

        private fun refuse(line: Int, why: String): Nothing = throw invalid("SKILL.md frontmatter, line ${line + 1}: $why")

        /** A `---` line: only spaces, tabs and a carriage return may follow, as the plugins read it. */
        private fun marker(line: String) = line.startsWith("---") && line.substring(3).all { it == ' ' || it == '\t' || it == '\r' }

        /** YAML's blanks are the space and the tab; readers disagree about every other one. */
        private fun oddBlank(c: Char) = c != ' ' && c != '\t' && (c.isWhitespace() || c == '\uFEFF')

        /** Refuse a value that starts or ends with a blank a tool might keep, or might drop. */
        private fun checkEnds(value: String, line: Int, key: String) {
            // Ordinary blanks (and a block's line breaks) don't hide an odd one behind them.
            val text = value.trim(' ', '\t', '\n')
            if (text.isNotEmpty() && (oddBlank(text.first()) || oddBlank(text.last()))) {
                refuse(line, "$key starts or ends with an unusual blank character (like a no-break space): only spaces and tabs may be there")
            }
        }

        private fun trimBlanks(text: String) = text.trim(' ', '\t')

        fun parse(content: String): Frontmatter {
            val lines = content.split('\n')
            if (!marker(lines.first()) || lines.size < 2) throw invalid("SKILL.md must start with frontmatter: a --- line, name and description, then a --- line")
            val close = (1 until lines.size).firstOrNull { marker(lines[it]) }
                ?: throw invalid("SKILL.md frontmatter has no closing --- line (only spaces or tabs may follow the ---)")
            // The first line is a checked marker: all it may hold besides --- is blanks.
            val inner = listOf("---") + lines.subList(1, close).map { it.removeSuffix("\r") }
            inner.forEachIndexed { i, line ->
                if (line.any { (it.isISOControl() && it != '\t') || it == '\u2028' || it == '\u2029' || it == '\u0085' }) refuse(i, "a control character or odd line break in the frontmatter")
            }
            inner.forEachIndexed { i, line ->
                if (line.any(::oddBlank) && line.all { it == ' ' || it == '\t' || oddBlank(it) }) {
                    refuse(i, "a line holding an unusual blank character (like a no-break space): a blank line may hold only spaces and tabs")
                }
            }
            // Claude Code ends the frontmatter at the first --- it meets, even mid-line.
            for (i in 1 until inner.size) {
                if ("---" in inner[i]) refuse(i, "--- may not appear between the two --- lines, not even inside a value or a comment")
            }
            val values = HashMap<String, String>()
            var descriptionLines: IntRange? = null
            var i = 1
            while (i < inner.size) {
                val line = inner[i]
                if (line.isBlank() || line.startsWith('#')) { i++; continue }
                if (line.startsWith(' ') || line.startsWith('\t')) refuse(i, "an indented line that belongs to no field; write each value on its key's line, or as a | or > block")
                val match = KEY.matchEntire(line) ?: refuse(i, "expected \"key: value\"")
                val key = match.groupValues[1]
                if (key !in FIELDS) throw invalid("SKILL.md frontmatter can't have ${JsText.quote(key)}: a shared skill may set only ${FIELDS.joinToString(", ")}")
                if (key in values) refuse(i, "$key is there twice")
                val raw = trimBlanks(match.groupValues[2])
                checkEnds(raw, i, key)
                val start = i
                i++
                // The plugins read these two more simply than YAML does.
                if (key == "name" && (raw.startsWith('|') || raw.startsWith('>'))) refuse(start, "name must be written on one line")
                if ((key == "name" || key == "description") && hasComment(raw)) refuse(start, "$key can't have a comment after it: put the comment on its own line")
                values[key] = when {
                    key == "metadata" -> { i = metadata(inner, start, raw); "" }
                    raw.startsWith('|') || raw.startsWith('>') -> {
                        var end = i
                        while (end < inner.size && (inner[end].isBlank() || inner[end].startsWith(' '))) end++
                        val text = block(inner.subList(i, end), raw, start, key)
                        i = end
                        text
                    }
                    else -> scalar(raw, start, key).also {
                        if (i < inner.size && inner[i].isNotBlank() && inner[i].first() in " \t") refuse(start, "$key runs onto the next line: write it on one line, or as a | or > block")
                    }
                }
                values[key]?.let { checkEnds(it, start, key) }
                if (key == "description") descriptionLines = start until i
            }
            return Frontmatter(
                values["name"],
                // A block's closing newline is YAML's, not the writer's.
                values["description"]?.trimEnd('\n'),
                lines.subList(close + 1, lines.size).joinToString("\n"),
                lines.subList(0, close + 1),
                descriptionLines,
            )
        }

        /** The indented `key: value` lines under `metadata:`; answers the line after them. */
        private fun metadata(lines: List<String>, start: Int, raw: String): Int {
            if (raw.isNotEmpty()) refuse(start, "metadata must be indented \"key: value\" lines under it")
            var i = start + 1
            var indent = 0
            val keys = HashSet<String>()
            while (i < lines.size && (lines[i].isBlank() || lines[i].startsWith(' '))) {
                val line = lines[i]
                val text = line.trimStart(' ')
                if (line.isBlank() || text.startsWith('#')) { i++; continue }
                if (indent == 0) indent = line.length - text.length
                if (line.length - text.length != indent) refuse(i, "metadata must be a flat list of \"key: value\" lines, all indented alike")
                val match = KEY.matchEntire(text) ?: refuse(i, "metadata expects \"key: value\"")
                val key = "metadata.${match.groupValues[1]}"
                if (!keys.add(key)) refuse(i, "$key is there twice")
                val value = trimBlanks(match.groupValues[2])
                checkEnds(value, i, key)
                checkEnds(scalar(value, i, key), i, key)
                i++
            }
            return i
        }

        /** Whether a quoted value is followed by a `#` comment (a plain one with " #" is refused anyway). */
        private fun hasComment(raw: String): Boolean {
            val quote = raw.firstOrNull()?.takeIf { it == '"' || it == '\'' } ?: return false
            var i = 1
            while (i < raw.length) {
                when {
                    quote == '"' && raw[i] == '\\' -> i += 2
                    raw[i] != quote -> i++
                    quote == '\'' && raw.getOrNull(i + 1) == '\'' -> i += 2
                    else -> return raw.substring(i + 1).trimStart().startsWith('#')
                }
            }
            return false
        }

        /** A one-line value: plain, 'single quoted' or "double quoted". */
        private fun scalar(raw: String, line: Int, key: String): String {
            if (raw.isEmpty()) refuse(line, "$key needs a value: one string")
            if (raw[0] == '"' || raw[0] == '\'') return inQuotes(raw, line, key)
            if (raw[0] in "[]{}&*!%@`#,|>" || raw == "-" || raw == "?" || raw == ":" || raw.startsWith("- ") || raw.startsWith("? ") || raw.startsWith(": ")) {
                refuse(line, "$key must be a plain string: put it in quotes")
            }
            if (": " in raw || ":\t" in raw || raw.endsWith(':') || " #" in raw || "\t#" in raw) refuse(line, "$key has \": \" or \" #\" in it: put the value in quotes")
            if (NOT_STRINGS.matches(raw)) refuse(line, "$key would be read as something other than a string: put it in quotes")
            return raw
        }

        private fun inQuotes(raw: String, line: Int, key: String): String {
            val quote = raw[0]
            val out = StringBuilder()
            var i = 1
            while (i < raw.length) {
                val c = raw[i]
                if (c == quote) {
                    if (quote == '\'' && raw.getOrNull(i + 1) == '\'') { out.append('\''); i += 2; continue }
                    val rest = raw.substring(i + 1)
                    if (rest.isNotEmpty() && !(rest.first() in " \t" && trimBlanks(rest).startsWith('#'))) refuse(line, "$key has text after its closing quote")
                    return out.toString()
                }
                if (quote == '"' && c == '\\') {
                    out.append(
                        when (raw.getOrNull(i + 1)) {
                            '\\' -> '\\'
                            '"' -> '"'
                            '/' -> '/'
                            'n' -> '\n'
                            't' -> '\t'
                            else -> refuse(line, "$key uses an escape that isn't read here: only \\\\ \\\" \\/ \\n \\t")
                        },
                    )
                    i += 2
                    continue
                }
                out.append(c)
                i++
            }
            refuse(line, "$key has no closing quote on its line")
        }

        /** A `|` (lines kept) or `>` (lines joined) block, clipped, stripped (`-`) or kept (`+`). */
        private fun block(lines: List<String>, header: String, line: Int, key: String): String {
            val folded = header[0] == '>'
            val chomp = header.substring(1)
            if (chomp !in listOf("", "-", "+")) refuse(line, "$key: only |, >, |-, >-, |+ and >+ start a block")
            val indent = lines.firstOrNull { it.isNotBlank() }?.takeWhile { it == ' ' }?.length ?: 0
            val text = lines.mapIndexed { n, l ->
                if (l.isBlank()) "" else {
                    if (l.takeWhile { it == ' ' }.length < indent) refuse(line + 1 + n, "$key: every line of the block needs the same indent")
                    l.substring(indent).also { if (folded && (it.startsWith(' ') || it.startsWith('\t'))) refuse(line + 1 + n, "$key: an extra-indented line in a > block isn't read here; use |") }
                }
            }
            val content = text.dropLastWhile { it.isEmpty() }
            val joined = if (!folded) content.joinToString("\n") else buildString {
                var blank = true
                for (l in content) {
                    if (l.isEmpty()) append('\n') else {
                        if (!blank) append(' ')
                        append(l)
                    }
                    blank = l.isEmpty()
                }
            }
            val trailing = text.size - content.size
            return when (chomp) {
                "-" -> joined
                "+" -> joined + "\n".repeat(trailing + 1)
                else -> if (content.isEmpty()) "" else joined + "\n"
            }
        }
    }
}
