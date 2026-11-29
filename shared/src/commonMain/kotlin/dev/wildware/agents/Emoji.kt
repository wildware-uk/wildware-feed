package dev.wildware.agents

/**
 * Emoji by name, as GitHub and Slack write them: `:tada:` is 🎉, `:+1:` and `:thumbsup:` are 👍.
 * The names come from gemoji ([EmojiData]).
 *
 * The message box uses [typingAt], [matches] and [insert] for its list of suggestions, and
 * [closedAt] to turn a finished `:name:` into its emoji as it is typed. Cards and messages use
 * [render], so a name an agent wrote shows as the emoji.
 */
object Emoji {
    /** One emoji and all its names, the usual one first. [order] is its place in the list. */
    class Entry(val emoji: String, val names: List<String>, val order: Int)

    /** An emoji the list offers, with the name it matched by. */
    data class Match(val emoji: String, val name: String)

    /** A `:` at [start] and the name typed after it, up to the cursor. */
    data class Typing(val start: Int, val query: String)

    /** A finished `:name:` from [start] up to the cursor, and the emoji it stands for. */
    data class Closed(val start: Int, val emoji: String)

    /** How many letters after the `:` before the list opens: one would match half the list. */
    const val MinQuery = 2

    /** How many suggestions the list shows. */
    const val MaxMatches = 8

    val entries: List<Entry> by lazy {
        var order = 0
        EmojiData.chunks.flatMap { chunk ->
            chunk.split('\n').mapNotNull { line ->
                val parts = line.split(' ').filter { it.isNotEmpty() }
                if (parts.size < 2) null else Entry(parts[0], parts.drop(1), order++)
            }
        }
    }

    private val byName: Map<String, String> by lazy {
        HashMap<String, String>().also { map -> entries.forEach { e -> e.names.forEach { map.getOrPut(it) { e.emoji } } } }
    }

    /**
     * Common ones, ranked ahead of others that match as well: typing `:th` should offer 👍 before
     * 🤔 or 🌩️. Recently used emoji still come first.
     */
    private val popular: Map<String, Int> = listOf(
        "👍", "🎉", "🚀", "✅", "👀", "🔥", "❤️", "😂", "🙏", "👋", "💯", "👌", "✨", "⚠️", "❌", "🐛",
        "🤔", "🙌", "👏", "💪", "⭐", "💡", "📝", "🚧", "🚨", "⚡", "😄", "😅", "😊", "😉", "🙂", "😢",
        "😭", "👎", "🙈", "🤝", "📦", "🔒", "🧪", "🛠️", "⏳", "📌",
    ).withIndex().associate { (i, e) -> e to i }

    private fun nameChar(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '+' || c == '-'

    /** The emoji called [name] (without colons), or null. */
    fun of(name: String): String? = byName[name] ?: byName[name.lowercase()]

    /**
     * The emoji name being typed at [cursor] in [text], if any: a `:` at the start or after a space,
     * then at least [MinQuery] name characters (letters, digits, `_`, `+`, `-`) up to the cursor.
     * So `12:30`, `http://` and `:)` open nothing.
     */
    fun typingAt(text: CharSequence, cursor: Int): Typing? {
        if (cursor < 1 || cursor > text.length) return null
        var i = cursor - 1
        while (i >= 0 && nameChar(text[i])) i--
        if (i < 0 || text[i] != ':') return null
        if (i > 0 && !text[i - 1].isWhitespace()) return null
        val query = text.subSequence(i + 1, cursor).toString()
        if (query.length < MinQuery) return null
        return Typing(i, query)
    }

    /**
     * The emoji matching [query], at most [max]: names that start with it first, then names that
     * contain it. Within each, [recent] (emoji, most recent first) leads, then common ones, then
     * shorter names. Each emoji shows once, by the best of its names.
     */
    fun matches(query: String, recent: List<String>, max: Int): List<Match> {
        val q = query.lowercase()
        if (q.isEmpty()) return emptyList()
        val recentRank = recent.withIndex().associate { (i, e) -> e to i }
        class Ranked(val match: Match, val prefix: Boolean, val entry: Entry)
        val ranked = ArrayList<Ranked>()
        for (e in entries) {
            val prefix = e.names.filter { it.startsWith(q) }
            val pool = prefix.ifEmpty { e.names.filter { it.contains(q) } }
            val name = pool.minByOrNull { it.length } ?: continue
            ranked += Ranked(Match(e.emoji, name), prefix.isNotEmpty(), e)
        }
        val order = compareBy<Ranked>(
            { !it.prefix },
            // An exact name is the best match of all.
            { it.match.name != q },
            { recentRank[it.entry.emoji] ?: Int.MAX_VALUE },
            { popular[it.entry.emoji] ?: Int.MAX_VALUE },
            { it.match.name.length },
            { it.entry.order },
        )
        return ranked.sortedWith(order).take(max).map { it.match }
    }

    /**
     * [text] with what was typed from the `:` up to [cursor] replaced by [emoji], and where the
     * cursor goes: just after the emoji.
     */
    fun insert(text: String, typing: Typing, emoji: String, cursor: Int): Pair<String, Int> {
        val end = cursor.coerceIn(typing.start, text.length)
        val before = text.substring(0, typing.start)
        return (before + emoji + text.substring(end)) to (before.length + emoji.length)
    }

    /**
     * A known `:name:` that ends at [cursor] in [text], its first `:` at the start or after a space,
     * so typing the closing `:` can turn it into the emoji at once. Null for anything else.
     */
    fun closedAt(text: CharSequence, cursor: Int): Closed? {
        if (cursor < 3 || cursor > text.length || text[cursor - 1] != ':') return null
        var i = cursor - 2
        while (i >= 0 && nameChar(text[i])) i--
        if (i < 0 || text[i] != ':' || i == cursor - 2) return null
        if (i > 0 && !text[i - 1].isWhitespace()) return null
        val emoji = of(text.subSequence(i + 1, cursor - 1).toString()) ?: return null
        return Closed(i, emoji)
    }

    // Code is left alone: a fenced block (as DocLinks reads one), or an inline span.
    private val fence = Regex("(?m)^ {0,3}(```|~~~)[\\s\\S]*?(^ {0,3}\\1[^\\n]*$|\\z)")
    private val inlineCode = Regex("``[^\\n]*?``|`[^`\\n]*`")

    // So are web addresses: a bare one, a markdown link's target, or one in <angle brackets>.
    private val address = Regex("[A-Za-z][A-Za-z0-9+.-]*://[^\\s<>\"]*|www\\.[^\\s<>\"]*|]\\([^)\\s]*|<[^>\\s]+>")

    /**
     * [markdown] with each known `:name:` drawn as its emoji, except in code (fenced blocks and
     * inline spans) and web addresses. A name run on from a word or number (`1:100:2`) stays as
     * written.
     */
    fun render(markdown: String): String {
        if (markdown.indexOf(':') < 0) return markdown
        val kept = ArrayList<IntRange>()
        val fences = fence.findAll(markdown).map { it.range }.toList()
        kept += fences
        kept += inlineCode.findAll(markdown).map { it.range }.filter { r -> fences.none { r.first in it } }
        kept += address.findAll(markdown).map { it.range }
        kept.sortBy { it.first }
        val out = StringBuilder(markdown.length)
        var at = 0
        for (range in kept) {
            if (range.last < at) continue
            if (range.first > at) replaceNames(markdown, at, range.first, out)
            val from = maxOf(at, range.first)
            out.append(markdown, from, range.last + 1)
            at = range.last + 1
        }
        if (at < markdown.length) replaceNames(markdown, at, markdown.length, out)
        return out.toString()
    }

    /** Appends [text] from [from] to [to], its names as emoji. */
    private fun replaceNames(text: String, from: Int, to: Int, out: StringBuilder) {
        var i = from
        while (i < to) {
            val c = text[i]
            if (c == ':' && (i == 0 || !text[i - 1].isLetterOrDigit())) {
                var j = i + 1
                while (j < to && nameChar(text[j])) j++
                if (j < to && j > i + 1 && text[j] == ':' && (j + 1 >= text.length || !text[j + 1].isLetterOrDigit())) {
                    val emoji = byName[text.substring(i + 1, j)]
                    if (emoji != null) {
                        out.append(emoji)
                        i = j + 1
                        continue
                    }
                }
            }
            out.append(c)
            i++
        }
    }
}

/**
 * The emoji picked lately on this device, most recent first, so the list offers them first. At most
 * [Max], kept in [store] one per line.
 */
class RecentEmoji(private val store: TextStore) {
    private var list: List<String> = runCatching { store.read() }.getOrNull()
        ?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() }?.distinct()?.take(Max).orEmpty()

    val emoji: List<String> get() = list

    fun use(emoji: String) {
        list = (listOf(emoji) + list.filter { it != emoji }).take(Max)
        runCatching { store.write(list.joinToString("\n")) }
    }

    companion object {
        const val Max = 24
    }
}
