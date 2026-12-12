package dev.wildware.agents.app

import dev.wildware.agents.app.feed.FeedPageLinks
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FeedPageLinksTest {
    private val own = "https://feed.example.com"
    private val other = "https://other.example.org"
    private val servers = listOf(own, other)

    @Test
    fun aCardInTheOpenTeamOpensInTheApp() {
        assertEquals("$own/projects/game?focus=01ABC", FeedPageLinks.inApp("$own/projects/game?focus=01ABC", servers))
    }

    @Test
    fun aCardInAnotherSavedTeamOpensInTheApp() {
        assertEquals("$other/projects/game?focus=x1", FeedPageLinks.inApp("$other/projects/game?focus=x1", servers))
    }

    @Test
    fun aChannelWithoutAFocusOpensInTheApp() {
        assertEquals("$own/projects/game", FeedPageLinks.inApp("$own/projects/game", servers))
        assertEquals("$own/", FeedPageLinks.inApp(own, servers))
        assertEquals("$own/", FeedPageLinks.inApp("$own/", servers))
    }

    @Test
    fun aTrailingSlashAndAnUpperCaseHostStillMatch() {
        assertEquals("$own/projects/game?focus=x", FeedPageLinks.inApp("HTTPS://Feed.Example.COM/projects/game?focus=x", listOf("$own/")))
        assertEquals("$own/projects/game", FeedPageLinks.inApp("https://FEED.example.com:443/projects/game/", servers))
    }

    @Test
    fun anUnknownHostGoesToTheBrowser() {
        assertNull(FeedPageLinks.inApp("https://unknown.example.net/projects/game?focus=x", servers))
        assertNull(FeedPageLinks.inApp("https://feed.example.com.evil.example.net/projects/game", servers))
    }

    @Test
    fun apiAndMediaPathsGoToTheBrowser() {
        assertNull(FeedPageLinks.inApp("$own/api/updates", servers))
        assertNull(FeedPageLinks.inApp("$own/media/photo.png", servers))
        assertNull(FeedPageLinks.inApp("$own/files/report.pdf", servers))
        assertNull(FeedPageLinks.inApp("$own/login", servers))
        assertNull(FeedPageLinks.inApp("$own/projects/game/extra", servers))
    }

    @Test
    fun otherKindsOfLinkGoToTheBrowser() {
        assertNull(FeedPageLinks.inApp("mailto:a@example.com", servers))
        assertNull(FeedPageLinks.inApp("wildware-doc:Notes", servers))
    }

    @Test
    fun aPlaceKeptAfterTheHashOpensInTheApp() {
        assertEquals("$own/projects/game?focus=abc", FeedPageLinks.inApp("$own/#/projects/game?focus=abc", servers))
        assertEquals("$own/projects/game", FeedPageLinks.inApp("$own/#/projects/game", servers))
        assertNull(FeedPageLinks.inApp("$own/#/api/updates", servers))
    }

    @Test
    fun anyOtherFragmentGoesToTheBrowser() {
        assertNull(FeedPageLinks.inApp("$own/#invite=CODE", servers))
        assertNull(FeedPageLinks.inApp("$own/projects/game#section", servers))
    }

    @Test
    fun httpAndHttpsAreDifferentServers() {
        assertNull(FeedPageLinks.inApp("http://feed.example.com/projects/game", servers))
    }

    @Test
    fun aDifferentPortIsADifferentServer() {
        assertNull(FeedPageLinks.inApp("https://feed.example.com:8443/projects/game", servers))
        assertEquals("$own:8443/", FeedPageLinks.inApp("https://feed.example.com:8443/", listOf("$own:8443")))
    }

    @Test
    fun otherQueryPartsStayWithTheFocus() {
        assertEquals("$own/projects/game?a=1&focus=x&b=2", FeedPageLinks.inApp("$own/projects/game?a=1&focus=x&b=2", servers))
    }
}
