package dev.wildware.agents

/**
 * Finds web addresses written bare in text (`https://example.com/a`, `www.example.com`) so every
 * view of text can make them links the same way. Email addresses are left alone.
 */
object WebLinks {
    /** One address found: where it sits in the text, and the full address to open. */
    data class Found(val range: IntRange, val url: String)

    private val candidate = Regex("""(?i)(?:https?://|www\.)[^\s<>|]+""")
    private val trailing = ".,;:!?'\"*_~\u2019\u201D\u00BB\u3002\u3001\uFF09\uFF0C\uFF1B\u300D\u300F\u3011"
    private val referenceDefinition = Regex("""^ {0,3}\[[^\]]+]:\s*$""")

    /** The addresses in [text], in order. Plain text: nothing is skipped for code or markdown. */
    fun find(text: String): List<Found> = scan(text, 0, text.length, markdown = false)

    private fun scan(text: String, from: Int, to: Int, markdown: Boolean): List<Found> {
        val out = ArrayList<Found>()
        for (m in candidate.findAll(text.substring(from, to))) {
            val start = from + m.range.first
            // Part of a longer word or an email (`me@www.x.com`, `foohttp://`): not an address of its own.
            if (start > 0 && text[start - 1].let { it.isLetterOrDigit() || it == '@' || it == '.' || it == '/' || it == '_' }) continue
            // A markdown link label ends the address at `](`.
            val cut = m.value.indexOf("](").takeIf { it >= 0 } ?: m.value.length
            val end = trimmedEnd(text, start, start + cut)
            val body = text.substring(start, end)
            // A bare `www.` or `https://` with nothing after it.
            val host = body.substringAfter("://", body).removePrefix("www.").removePrefix("WWW.").removePrefix("Www.")
            if (host.isEmpty() || !host.first().isLetterOrDigit()) continue
            if (markdown && insideMarkdownLink(text, start, end)) continue
            out += Found(start until end, if (body.startsWith("www.", ignoreCase = true)) "https://$body" else body)
        }
        return out
    }

    /** Where the address ends once trailing punctuation and unmatched closing brackets are left off. */
    private fun trimmedEnd(text: String, start: Int, rawEnd: Int): Int {
        var end = rawEnd
        while (end > start) {
            val c = text[end - 1]
            val drop = when {
                c in trailing -> true
                c == ')' -> count(text, start, end, '(') < count(text, start, end, ')')
                c == ']' -> count(text, start, end, '[') < count(text, start, end, ']')
                c == '}' -> count(text, start, end, '{') < count(text, start, end, '}')
                else -> false
            }
            if (!drop) break
            end--
        }
        return end
    }

    private fun count(text: String, start: Int, end: Int, c: Char): Int {
        var n = 0
        for (i in start until end) if (text[i] == c) n++
        return n
    }

    /** Whether the address is already a markdown link's target, its label, or an `<autolink>`. */
    private fun insideMarkdownLink(text: String, start: Int, end: Int): Boolean {
        val before = if (start > 0) text[start - 1] else ' '
        if (before == '<' || before == '"' || before == '=') return true
        if (start >= 2 && text[start - 1] == '(' && text[start - 2] == ']') return true
        if (before == '(' && start >= 3 && text[start - 2] == '<' ) return true
        val lineStart = text.lastIndexOf('\n', start) + 1
        // A link's label: the nearest `[` before the address is still open, and `](` follows it.
        val open = text.lastIndexOf('[', start - 1)
        if (open >= lineStart && text.indexOf(']', open).let { it < 0 || it >= start }) {
            var i = end
            while (i < text.length && text[i] != '\n' && text[i] != ']') i++
            if (i + 1 < text.length && text[i] == ']' && text[i + 1] == '(') return true
        }
        // A reference definition: `[id]: https://…`.
        return referenceDefinition.matches(text.substring(lineStart, start))
    }

    /**
     * [markdown] with each bare address outside code turned into an ordinary markdown link, so any
     * markdown view draws it as a link. Addresses already inside a link, and code, are untouched.
     */
    fun toMarkdownLinks(markdown: String): String {
        if (!markdown.contains("http", ignoreCase = true) && !markdown.contains("www.", ignoreCase = true)) return markdown
        val parts = DocLinks.pieces(markdown)
        if (parts.none { !it.second }) return markdown
        // Scan each non-code piece inside the whole text so context before a piece still counts.
        var at = 0
        val sb = StringBuilder()
        for ((part, code) in parts) {
            val from = at
            at += part.length
            if (code) { sb.append(part); continue }
            var last = from
            for (f in scan(markdown, from, at, markdown = true)) {
                sb.append(markdown, last, f.range.first)
                // A `!` right before would turn the link into an image.
                if (f.range.first > last && markdown[f.range.first - 1] == '!') { sb.setLength(sb.length - 1); sb.append("\\!") }
                sb.append('[').append(escapeLabel(markdown.substring(f.range))).append("](").append(f.url).append(')')
                last = f.range.last + 1
            }
            sb.append(markdown, last, at)
        }
        return sb.toString()
    }

    private fun escapeLabel(text: String) = buildString {
        for (c in text) { if (c in "\\[]*_~`<>") append('\\'); append(c) }
    }
}
