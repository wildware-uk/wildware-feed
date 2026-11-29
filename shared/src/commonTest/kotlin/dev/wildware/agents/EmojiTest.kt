package dev.wildware.agents

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EmojiTest {
    // --- Names ------------------------------------------------------------------------------

    @Test
    fun commonNamesAndTheirAliasesAreKnown() {
        assertEquals("🎉", Emoji.of("tada"))
        assertEquals("🚀", Emoji.of("rocket"))
        assertEquals("👍", Emoji.of("+1"))
        assertEquals("👍", Emoji.of("thumbsup"))
        assertEquals("✅", Emoji.of("white_check_mark"))
        assertEquals("👀", Emoji.of("eyes"))
        assertEquals("🔥", Emoji.of("fire"))
        assertNull(Emoji.of("not_an_emoji"))
    }

    // --- When the list opens ----------------------------------------------------------------

    @Test
    fun aColonAndTwoLettersOpenTheList() {
        assertEquals(Emoji.Typing(0, "ta"), Emoji.typingAt(":ta", 3))
        assertEquals(Emoji.Typing(3, "roc"), Emoji.typingAt("hi :roc", 7))
        assertEquals(Emoji.Typing(3, "+1"), Emoji.typingAt("ok\n:+1", 6))
    }

    @Test
    fun oneLetterIsNotEnough() {
        assertNull(Emoji.typingAt(":t", 2))
        assertNull(Emoji.typingAt("hi :", 4))
    }

    @Test
    fun aColonInsideAWordOpensNothing() {
        assertNull(Emoji.typingAt("12:30", 5))
        assertNull(Emoji.typingAt("see http://fo", 13))
        assertNull(Emoji.typingAt("note:ta", 7))
        assertNull(Emoji.typingAt(":ta da", 6))
    }

    @Test
    fun onlyTheWordAtTheCursorCounts() {
        assertEquals(Emoji.Typing(0, "ta"), Emoji.typingAt(":tada and more", 3))
        assertNull(Emoji.typingAt(":tada and more", 14))
    }

    // --- What it offers ---------------------------------------------------------------------

    @Test
    fun namesThatStartWithItComeBeforeNamesThatContainIt() {
        val found = Emoji.matches("cat", emptyList(), 8)
        assertEquals("🐱", found.first().emoji)
        val firstContains = found.indexOfFirst { !it.name.startsWith("cat") }
        assertTrue(firstContains > 0)
        assertTrue(found.drop(firstContains).none { it.name.startsWith("cat") })
    }

    @Test
    fun anAliasFindsItsEmojiOnce() {
        val thumbs = Emoji.matches("thumbsu", emptyList(), 8)
        assertEquals(listOf(Emoji.Match("👍", "thumbsup")), thumbs)
        assertEquals("👍", Emoji.matches("+1", emptyList(), 8).first().emoji)
    }

    @Test
    fun commonOnesRankAboveRareOnes() {
        assertEquals("👍", Emoji.matches("th", emptyList(), 8).first().emoji)
        assertEquals("🎉", Emoji.matches("ta", emptyList(), 8).first().emoji)
    }

    @Test
    fun recentlyUsedOnesRankHigher() {
        val plain = Emoji.matches("ro", emptyList(), 8)
        val rose = plain.first { it.name == "rose" }
        assertTrue(plain.first() != rose)
        assertEquals(rose, Emoji.matches("ro", listOf("🌹"), 8).first())
    }

    @Test
    fun theListIsCappedAndMatchesAnyCase() {
        assertEquals(8, Emoji.matches("a", emptyList(), 8).size)
        assertEquals("🎉", Emoji.matches("TADA", emptyList(), 8).first().emoji)
        assertTrue(Emoji.matches("zzzzqq", emptyList(), 8).isEmpty())
    }

    // --- Picking ----------------------------------------------------------------------------

    @Test
    fun pickingReplacesThePartWithTheEmojiAndPutsTheCursorAfterIt() {
        assertEquals("hi 🎉" to 5, Emoji.insert("hi :ta", Emoji.Typing(3, "ta"), "🎉", 6))
        assertEquals("🚀 go" to 2, Emoji.insert(":roc go", Emoji.Typing(0, "roc"), "🚀", 4))
    }

    @Test
    fun aFinishedNameTurnsIntoItsEmoji() {
        assertEquals(Emoji.Closed(3, "🎉"), Emoji.closedAt("hi :tada:", 9))
        assertEquals(Emoji.Closed(0, "👍"), Emoji.closedAt(":+1:", 4))
        assertNull(Emoji.closedAt("hi :nope:", 9))
        assertNull(Emoji.closedAt("10:30:", 6))
        assertNull(Emoji.closedAt("::", 2))
    }

    // --- Drawing ----------------------------------------------------------------------------

    @Test
    fun namesInTextShowAsEmoji() {
        assertEquals("Shipped 🚀 and 👍", Emoji.render("Shipped :rocket: and :+1:"))
        assertEquals("🔥🎉", Emoji.render(":fire::tada:"))
        assertEquals("**✅ done**", Emoji.render("**:white_check_mark: done**"))
    }

    @Test
    fun unknownNamesAndTimesStayAsWritten() {
        assertEquals("at 10:30:00 ok", Emoji.render("at 10:30:00 ok"))
        assertEquals("ratio 1:100:2", Emoji.render("ratio 1:100:2"))
        assertEquals(":nope: 🎉", Emoji.render(":nope: :tada:"))
        assertEquals("plain text", Emoji.render("plain text"))
    }

    @Test
    fun codeSpansAndBlocksAreLeftAlone() {
        assertEquals("`:tada:` 🎉", Emoji.render("`:tada:` :tada:"))
        assertEquals("``a :fire: b``", Emoji.render("``a :fire: b``"))
        val block = "```\nlet x = :rocket:\n```\n:rocket:"
        assertEquals("```\nlet x = :rocket:\n```\n🚀", Emoji.render(block))
    }

    @Test
    fun webAddressesAreLeftAlone() {
        assertEquals("https://example.com/:tada:/x 🎉", Emoji.render("https://example.com/:tada:/x :tada:"))
        assertEquals("[🎉](https://x.dev/:tada:)", Emoji.render("[:tada:](https://x.dev/:tada:)"))
        assertEquals("<https://x.dev/:fire:>", Emoji.render("<https://x.dev/:fire:>"))
    }

    // --- Recent -----------------------------------------------------------------------------

    @Test
    fun recentEmojiAreKeptNewestFirst() {
        val store = MemoryTextStore()
        val recent = RecentEmoji(store)
        recent.use("🎉")
        recent.use("🚀")
        recent.use("🎉")
        assertEquals(listOf("🎉", "🚀"), recent.emoji)
        assertEquals(listOf("🎉", "🚀"), RecentEmoji(store).emoji)
        repeat(30) { recent.use("x$it") }
        assertEquals(RecentEmoji.Max, recent.emoji.size)
    }
}
