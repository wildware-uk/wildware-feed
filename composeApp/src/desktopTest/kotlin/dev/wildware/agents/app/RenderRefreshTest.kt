package dev.wildware.agents.app

import dev.wildware.agents.app.feed.AppNavigator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** When the iPhone app rebuilds its screen after coming back, and what a rebuild must not lose. */
class RenderRefreshTest {
    private val threshold = RenderRefreshPolicy.DefaultAwayThresholdMs
    private val start = 1_000_000_000L

    @Test
    fun aQuickTripAwayKeepsTheScreen() {
        val policy = RenderRefreshPolicy()
        policy.left(start)
        assertFalse(policy.returned(start + threshold - 1))
    }

    @Test
    fun aLongTripAwayRebuildsTheScreenOnce() {
        val policy = RenderRefreshPolicy()
        policy.left(start)
        assertTrue(policy.returned(start + threshold))
        assertFalse(policy.returned(start + 2 * threshold))
    }

    @Test
    fun comingBackWithoutHavingLeftNeverRebuilds() {
        assertFalse(RenderRefreshPolicy().returned(start))
    }

    @Test
    fun aCardOpenedThisTripIsOpenedAgainOnce() {
        val navigator = AppNavigator()
        navigator.newTrip()
        navigator.open("p", "c")
        navigator.handled(navigator.requests.value!!)

        navigator.replayThisTrip()
        assertEquals("c", navigator.requests.value?.cardId)

        // The new screen takes it, and the next trip away starts clean.
        navigator.handled(navigator.requests.value!!)
        navigator.newTrip()
        navigator.replayThisTrip()
        assertNull(navigator.requests.value)
    }

    @Test
    fun aCardOpenedBeforeThisTripIsNotReplayed() {
        val navigator = AppNavigator()
        navigator.open("p", "c")
        navigator.handled(navigator.requests.value!!)
        navigator.newTrip()

        navigator.replayThisTrip()

        assertNull(navigator.requests.value)
    }

    @Test
    fun aCardStillWaitingIsNotReplacedByAnOlderOne() {
        val navigator = AppNavigator()
        navigator.open("p", "old")
        navigator.handled(navigator.requests.value!!)
        navigator.open("p", "new")

        navigator.replayThisTrip()

        assertEquals("new", navigator.requests.value?.cardId)
    }

    @Test
    fun aReplacedScreenTakesNoMoreRequests() {
        val navigator = AppNavigator()
        val old = navigator.generation
        assertTrue(navigator.isLive(old))

        navigator.nextGeneration()

        assertFalse(navigator.isLive(old), "the old screen leaves requests to the new one")
        assertTrue(navigator.isLive(navigator.generation))
    }

    @Test
    fun draftsStayWithTheScreenUnlessKept() {
        assertNull(AppNavigator().drafts("https://a.test"), "Android, desktop and web keep drafts on the screen, as before")
    }

    @Test
    fun keptDraftsOutliveTheScreenAndNeverCrossTeams() {
        val navigator = AppNavigator().apply { keepsDrafts = true }
        navigator.drafts("https://a.test")!!["project:p1"] = "half a thought"

        // A new screen on the same team finds it, whichever way the address is written.
        assertEquals("half a thought", navigator.drafts("https://a.test/")!!["project:p1"])
        // Another team's box with the same key does not.
        assertNull(navigator.drafts("https://b.test")!!["project:p1"])
    }
}
