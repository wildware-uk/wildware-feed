package dev.wildware.feed.server.mcp

/**
 * The headings of a markdown doc, so an agent can read one part of a long doc instead of all of it.
 * A heading is a line of 1 to 6 `#` then text; lines inside a fenced code block are not headings.
 */
object DocSections {
    class Heading(val level: Int, val title: String, val start: Int, val end: Int) {
        val size get() = end - start
    }

    private val HEADING = Regex("^(#{1,6})\\s+(.*?)\\s*#*\\s*$")

    /** Every heading in [body], in order. A section runs to the next heading of its level or a higher one (or the end). */
    fun parse(body: String): List<Heading> {
        class Raw(val level: Int, val title: String, val start: Int)
        val raws = mutableListOf<Raw>()
        var fence: String? = null
        var offset = 0
        for (line in body.split("\n")) {
            val trimmed = line.trimStart()
            val mark = if (trimmed.startsWith("```")) "```" else if (trimmed.startsWith("~~~")) "~~~" else null
            if (mark != null) {
                fence = if (fence == null) mark else if (fence == mark) null else fence
            } else if (fence == null) {
                HEADING.matchEntire(line.trimEnd('\r'))?.let { m ->
                    if (m.groupValues[2].isNotBlank()) raws += Raw(m.groupValues[1].length, m.groupValues[2], offset)
                }
            }
            offset += line.length + 1
        }
        return raws.mapIndexed { i, r ->
            val end = raws.drop(i + 1).firstOrNull { it.level <= r.level }?.start ?: body.length
            Heading(r.level, r.title, r.start, end.coerceAtMost(body.length))
        }
    }

    /** The first heading called [name], any case. */
    fun find(headings: List<Heading>, name: String): Heading? {
        val want = name.trim().trimStart('#').trim().lowercase()
        return headings.firstOrNull { it.title.lowercase() == want }
    }
}
