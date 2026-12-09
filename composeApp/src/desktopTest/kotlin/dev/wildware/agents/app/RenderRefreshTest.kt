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

    private val backgroundBuild = RenderRefreshPolicy.DefaultBackgroundBuildMs

    @Test
    fun aScreenBuiltInTheBackgroundIsRebuiltTheFirstTimeTheAppComesForward() {
        val policy = RenderRefreshPolicy()
        policy.screenBuilt(start, inBackground = true)
        assertTrue(policy.returned(start + backgroundBuild), "no trip away is needed")
        assertFalse(policy.returned(start + 2 * backgroundBuild), "once")
    }

    @Test
    fun aLaunchThatComesForwardAtOnceKeepsItsScreen() {
        val policy = RenderRefreshPolicy()
        policy.screenBuilt(start, inBackground = true)
        assertFalse(policy.returned(start + backgroundBuild - 1))
    }

    @Test
    fun aScreenBuiltInFrontIsKept() {
        val policy = RenderRefreshPolicy()
        policy.screenBuilt(start, inBackground = false)
        policy.drew(inBackground = false)
        assertFalse(policy.returned(start + backgroundBuild))
    }

    @Test
    fun aScreenThatDrewInTheBackgroundIsRebuiltEvenAfterAQuickTrip() {
        val policy = RenderRefreshPolicy()
        policy.screenBuilt(start, inBackground = false)
        policy.left(start)
        policy.drew(inBackground = true)
        policy.drew(inBackground = false)
        assertTrue(policy.returned(start + 1))
        assertFalse(policy.returned(start + 2), "once")
    }

    @Test
    fun aNewScreenForgetsWhatTheOldOneDid() {
        val policy = RenderRefreshPolicy()
        policy.screenBuilt(start, inBackground = true)
        policy.drew(inBackground = true)
        policy.screenBuilt(start + 1, inBackground = false)
        assertFalse(policy.returned(start + backgroundBuild + 1))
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
    fun keptDraftsOutliveTheScreenAndNeverCrossSignIns() {
        val navigator = AppNavigator().apply { keepsDrafts = true }
        navigator.drafts("a|d1")!!["project:p1"] = "half a thought"

        // A new screen on the same sign-in finds it.
        assertEquals("half a thought", navigator.drafts("a|d1")!!["project:p1"])
        // Another team's box with the same key does not, nor does a new sign-in on the same server.
        assertNull(navigator.drafts("b|d1")!!["project:p1"])
        assertNull(navigator.drafts("a|d2")!!["project:p1"])
    }

    @Test
    fun draftsOfASignInThatIsGoneAreDropped() {
        val navigator = AppNavigator().apply { keepsDrafts = true }
        navigator.drafts("a|d1")!!["project:p1"] = "for a"
        navigator.drafts("b|d1")!!["project:p1"] = "for b"

        navigator.keepDraftsOf(setOf("b|d1"))

        assertNull(navigator.drafts("a|d1")!!["project:p1"], "signed out: the next person never sees it")
        assertEquals("for b", navigator.drafts("b|d1")!!["project:p1"])
    }
}
