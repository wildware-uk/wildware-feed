package dev.wildware.agents

import kotlin.test.Test
import kotlin.test.assertEquals

class WebLinksTest {
    private fun urls(text: String) = WebLinks.find(text).map { it.url }

    @Test fun findsHttpAddressWithQuery() = assertEquals(listOf("https://example.com/a?b=c"), urls("go to https://example.com/a?b=c now"))

    @Test fun trailingFullStopIsNotPartOfIt() = assertEquals(listOf("https://x.dev/path"), urls("see https://x.dev/path."))

    @Test fun trailingPunctuationIsDropped() = assertEquals(listOf("https://x.dev/p"), urls("(is it https://x.dev/p?!)"))

    @Test fun wwwGetsHttps() = assertEquals(listOf("https://www.example.com/x"), urls("try www.example.com/x today"))

    @Test fun balancedBracketsStay() = assertEquals(listOf("https://en.wikipedia.org/wiki/Foo_(bar)"), urls("https://en.wikipedia.org/wiki/Foo_(bar)"))

    @Test fun closingBracketAroundItGoes() = assertEquals(listOf("https://x.dev/a"), urls("(see https://x.dev/a)"))

    @Test fun emailsAreLeftAlone() = assertEquals(emptyList(), urls("write to me@www.example.com or a@b.com"))

    @Test fun bareSchemeIsNotAnAddress() = assertEquals(emptyList(), urls("use https:// or www. here"))

    @Test fun markdownLinksBare() =
        assertEquals("see [https://x.dev/path](https://x.dev/path).", WebLinks.toMarkdownLinks("see https://x.dev/path."))

    @Test fun markdownWwwLinkTargetHasScheme() =
        assertEquals("[www.a.com](https://www.a.com)", WebLinks.toMarkdownLinks("www.a.com"))

    @Test fun markdownUnderscoresInLabelAreEscaped() =
        assertEquals("[https://a.com/x\\_y\\_z](https://a.com/x_y_z)", WebLinks.toMarkdownLinks("https://a.com/x_y_z"))

    @Test fun markdownLeavesExistingLinksAlone() {
        val md = "[docs](https://x.dev/a) and [https://x.dev/b](https://x.dev/b) and <https://x.dev/c>"
        assertEquals(md, WebLinks.toMarkdownLinks(md))
    }

    @Test fun markdownLeavesCodeAlone() {
        val md = "run `curl https://x.dev/a` or\n```\nhttps://x.dev/b\n```\nthen https://x.dev/c"
        assertEquals(md.replace("then https://x.dev/c", "then [https://x.dev/c](https://x.dev/c)"), WebLinks.toMarkdownLinks(md))
    }

    @Test fun markdownLeavesReferenceDefinitionsAlone() {
        val md = "[id]: https://x.dev/a"
        assertEquals(md, WebLinks.toMarkdownLinks(md))
    }

    @Test fun markdownWithoutAddressesIsSameText() = assertEquals("plain words", WebLinks.toMarkdownLinks("plain words"))
}
