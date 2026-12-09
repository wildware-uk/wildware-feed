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
        assertNull(policy.returned(start + threshold - 1))
    }

    @Test
    fun aLongTripAwayRebuildsTheScreenOnce() {
        val policy = RenderRefreshPolicy()
        policy.left(start)
        assertEquals(RenderRefreshPolicy.Reason.LongAway, policy.returned(start + threshold))
        assertNull(policy.returned(start + 2 * threshold), "used up even if the rebuild was skipped")
    }

    @Test
    fun comingBackWithoutHavingLeftNeverRebuilds() {
        assertNull(RenderRefreshPolicy().returned(start))
    }

    private val backgroundBuild = RenderRefreshPolicy.DefaultBackgroundBuildMs
    private val backgroundDraw = RenderRefreshPolicy.DefaultBackgroundDrawMs

    @Test
    fun aScreenBuiltInTheBackgroundIsRebuiltTheFirstTimeTheAppComesForward() {
        val policy = RenderRefreshPolicy()
        policy.screenBuilt(start, inBackground = true)
        assertEquals(RenderRefreshPolicy.Reason.BuiltInBackground, policy.returned(start + backgroundBuild), "no trip away is needed")
        policy.comingForward()
        assertEquals(RenderRefreshPolicy.Reason.BuiltInBackground, policy.returned(start + 2 * backgroundBuild), "a skipped rebuild is asked for again")
        policy.comingForward()
        policy.screenBuilt(start + 2 * backgroundBuild, inBackground = false)
        assertNull(policy.returned(start + 3 * backgroundBuild), "until a new screen is built")
    }

    @Test
    fun aLaunchThatComesForwardAtOnceKeepsItsScreen() {
        val policy = RenderRefreshPolicy()
        policy.screenBuilt(start, inBackground = true)
        assertNull(policy.returned(start + backgroundBuild - 1))
        policy.left(start + backgroundBuild)
        assertNull(policy.returned(start + 2 * backgroundBuild), "and keeps it on later quick trips")
    }

    @Test
    fun aBackgroundLaunchThatDrewAndCameForwardAtOnceKeepsItsScreen() {
        val policy = RenderRefreshPolicy()
        policy.screenBuilt(start, inBackground = true)
        assertFalse(policy.drew(start, inBackground = true), "a launch has not left, so its draws don't count")
        assertNull(policy.returned(start + backgroundBuild - 1))
    }

    @Test
    fun aScreenBuiltInFrontIsKept() {
        val policy = RenderRefreshPolicy()
        policy.screenBuilt(start, inBackground = false)
        policy.drew(start, inBackground = false)
        assertNull(policy.returned(start + backgroundBuild))
    }

    @Test
    fun aDrawSoonAfterLeavingKeepsTheScreen() {
        val policy = RenderRefreshPolicy()
        policy.screenBuilt(start, inBackground = false)
        policy.left(start)
        assertFalse(policy.drew(start + backgroundDraw - 1, inBackground = true), "the app-switcher picture")
        assertNull(policy.returned(start + backgroundDraw))
    }

    @Test
    fun aDrawLongAfterLeavingRebuildsTheScreenUntilANewOneIsBuilt() {
        val policy = RenderRefreshPolicy()
        policy.screenBuilt(start, inBackground = false)
        policy.left(start)
        assertTrue(policy.drew(start + backgroundDraw, inBackground = true))
        assertFalse(policy.drew(start + backgroundDraw + 1, inBackground = true), "counted once")
        policy.comingForward()
        assertEquals(RenderRefreshPolicy.Reason.DrewInBackground, policy.returned(start + backgroundDraw + 2))
        policy.comingForward()
        assertEquals(RenderRefreshPolicy.Reason.DrewInBackground, policy.returned(start + backgroundDraw + 3), "a skipped rebuild is asked for again")
        policy.screenBuilt(start + backgroundDraw + 4, inBackground = false)
        policy.comingForward()
        assertNull(policy.returned(start + backgroundDraw + 5))
    }

    @Test
    fun aRememberedReasonWaitsForTheNextComingForward() {
        val policy = RenderRefreshPolicy()
        policy.screenBuilt(start, inBackground = false)
        policy.left(start)
        policy.drew(start + backgroundDraw, inBackground = true)
        policy.comingForward()
        assertEquals(RenderRefreshPolicy.Reason.DrewInBackground, policy.returned(start + backgroundDraw + 1), "skipped: a picker was open")
        assertNull(policy.returned(start + backgroundDraw + 2), "Control Centre closing makes the app active without leaving the background")
        policy.comingForward()
        assertEquals(RenderRefreshPolicy.Reason.DrewInBackground, policy.returned(start + backgroundDraw + 3))
    }

    @Test
    fun aLaunchFirstActiveLateIsRebuiltOnlyThen() {
        val policy = RenderRefreshPolicy()
        policy.screenBuilt(start, inBackground = true)
        assertEquals(RenderRefreshPolicy.Reason.BuiltInBackground, policy.returned(start + backgroundBuild))
        assertNull(policy.returned(start + 2 * backgroundBuild), "not again until the app comes from the background")
    }

    @Test
    fun aDrawInFrontAfterALongTripDoesNotCount() {
        val policy = RenderRefreshPolicy()
        policy.left(start)
        assertFalse(policy.drew(start + backgroundDraw, inBackground = false), "coming back draws before the app is active")
    }

    @Test
    fun aNewScreenForgetsWhatTheOldOneDid() {
        val policy = RenderRefreshPolicy()
        policy.screenBuilt(start, inBackground = true)
        policy.left(start)
        policy.drew(start + backgroundDraw, inBackground = true)
        policy.screenBuilt(start + backgroundDraw, inBackground = false)
        assertNull(policy.returned(start + backgroundDraw + 1))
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
