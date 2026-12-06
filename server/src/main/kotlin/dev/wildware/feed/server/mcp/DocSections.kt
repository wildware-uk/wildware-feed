package dev.wildware.feed.server.mcp

/**
 * The headings of a markdown doc, so an agent can read one part of a long doc instead of all of it.
 * A heading is an ATX line (1 to 3 spaces of indent, 1 to 6 `#`, text, optional closing `#`s) or a
 * setext one (a line of text underlined with `===` or `---`). Lines inside a fenced code block are
 * not headings; a fence is 3 or more backticks or tildes, closed by a run at least as long.
 */
object DocSections {
    /** [ref] is how to ask for it: the title, or "title#2" for the second heading with that title. */
    class Heading(val level: Int, val title: String, val ref: String, val start: Int, val end: Int) {
        val size get() = end - start
    }

    private val ATX = Regex("^ {0,3}(#{1,6})(?:[ \\t]+(.*?))?(?:[ \\t]+#+)?[ \\t]*$")
    private val SETEXT = Regex("^ {0,3}(=+|-+)[ \\t]*$")
    private val ORDERED = Regex("^\\d{1,9}[.)](\\s|$)")
    private val FENCE = Regex("^ {0,3}(`{3,}|~{3,})(.*)$")

    /** Every heading in [body], in order. A section runs to the next heading of its level or a higher one (or the end). */
    fun parse(body: String): List<Heading> {
        class Raw(val level: Int, val title: String, val start: Int)
        val raws = mutableListOf<Raw>()
        var fence: String? = null
        var offset = 0
        // The text line just above, if it can be a setext heading's text.
        var paragraph: Raw? = null
        var first = true
        var frontMatter = false
        for (full in body.split("\n")) {
            val line = full.trimEnd('\r')
            // YAML front matter: from a first line of --- to the next --- or ..., none of it is text.
            if (frontMatter) {
                if (line.trim() == "---" || line.trim() == "...") frontMatter = false
                offset += full.length + 1
                continue
            }
            if (first && line.trim() == "---" && closesFrontMatter(body)) { first = false; frontMatter = true; offset += full.length + 1; continue }
            first = false
            val open = fence
            val f = FENCE.matchEntire(line)
            if (open != null) {
                // Only a bare run of the same mark, at least as long, closes it.
                if (f != null && f.groupValues[1][0] == open[0] && f.groupValues[1].length >= open.length && f.groupValues[2].isBlank()) fence = null
                paragraph = null
            } else if (f != null && !(f.groupValues[1][0] == '`' && f.groupValues[2].contains('`'))) {
                fence = f.groupValues[1]
                paragraph = null
            } else {
                val atx = ATX.matchEntire(line)
                val under = SETEXT.matchEntire(line)
                when {
                    atx != null -> {
                        val title = atx.groupValues[2].trim()
                        if (title.isNotEmpty()) raws += Raw(atx.groupValues[1].length, title, offset)
                        paragraph = null
                    }
                    under != null && paragraph != null -> {
                        raws += Raw(if (under.groupValues[1][0] == '=') 1 else 2, paragraph.title, paragraph.start)
                        paragraph = null
                    }
                    line.isBlank() -> paragraph = null
                    // A list item, a quote or an indented code line is not a setext heading's text.
                    line.startsWith("    ") || line.startsWith("\t") || line.trimStart().let { it.startsWith(">") || it.startsWith("- ") || it.startsWith("* ") || it.startsWith("+ ") || ORDERED.containsMatchIn(it) } -> paragraph = null
                    else -> paragraph = if (paragraph == null) Raw(0, line.trim(), offset) else paragraph
                }
            }
            offset += full.length + 1
        }
        val seen = HashMap<String, Int>()
        return raws.mapIndexed { i, r ->
            val end = raws.drop(i + 1).firstOrNull { it.level <= r.level }?.start ?: body.length
            val n = seen.merge(r.title.lowercase(), 1, Int::plus)!!
            Heading(r.level, r.title, if (n == 1) r.title else "${r.title}#$n", r.start, end.coerceAtMost(body.length))
        }
    }

    /** Whether the doc opens with front matter: a first line of --- and a later line of --- or .... */
    private fun closesFrontMatter(body: String): Boolean = body.split("\n").drop(1).any { it.trim() == "---" || it.trim() == "..." }

    /** The heading asked for by [name]: its title (the first with that title, any case), or its ref ("title#2"). */
    fun find(headings: List<Heading>, name: String): Heading? {
        val exact = name.trim().lowercase()
        // "## Goals" is accepted too, but a title that itself starts with # ("#2 priority") matches as given first.
        val stripped = name.trim().replace(Regex("^#{1,6}\\s+"), "").trim().lowercase()
        return headings.firstOrNull { it.ref.lowercase() == exact } ?: headings.firstOrNull { it.title.lowercase() == exact }
            ?: headings.firstOrNull { it.ref.lowercase() == stripped } ?: headings.firstOrNull { it.title.lowercase() == stripped }
            ?: name.trim().trimStart('#').trim().lowercase().let { bare -> headings.firstOrNull { it.ref.lowercase() == bare } ?: headings.firstOrNull { it.title.lowercase() == bare } }
    }
}
