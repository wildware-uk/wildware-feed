package dev.wildware.agents.app

import dev.wildware.agents.CardKinds
import dev.wildware.agents.CardRef
import dev.wildware.agents.ProjectSummary
import dev.wildware.agents.ProjectView
import dev.wildware.agents.StreamStatus
import dev.wildware.agents.ThreadStatusView
import dev.wildware.agents.UpdateCard
import dev.wildware.agents.UpdateView
import dev.wildware.agents.app.desktop.DesktopNotice
import dev.wildware.agents.app.desktop.NotificationRules
import dev.wildware.agents.app.engine.FeedMapper
import dev.wildware.agents.app.engine.liveState
import dev.wildware.agents.app.feed.FeedItem
import dev.wildware.agents.app.feed.LiveState
import dev.wildware.agents.app.feed.statusSummary
import dev.wildware.agents.app.sound.Sound
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import dev.wildware.agents.FeedState as EngineFeed

/** Live statuses on threads (docs/THREAD_STATUS.md): what a card and a thread say, and which changes notify. */
class ThreadStatusUiTest {
    // 2026-11-18 12:00 UTC.
    private val noon = 1_795_003_200_000L
    private val mapper = FeedMapper("https://dash.test/", now = { noon }, zone = TimeZone.UTC)
    private val mega = ProjectSummary(ProjectView(id = "p1", slug = "mega", name = "Mega"), waiting = 0, unread = 0)

    private fun status(agent: String, state: String, text: String, at: Long, name: String = agent.replaceFirstChar { it.uppercase() }) =
        ThreadStatusView(CardRef(CardKinds.Update, "u1"), "p1", agent, name, state, text, at, at)

    private fun card(statuses: List<ThreadStatusView>) = UpdateCard(
        update = UpdateView(id = "u1", seq = 1, projectId = "p1", agentId = "rover", title = "Deploy", body = "Shipping", createdAt = noon - 3_600_000),
        agentName = "Rover", projectName = "Mega", isNew = false, activityAt = noon - 3_600_000,
        replies = emptyList(), unread = 0, tags = emptyList(), fields = emptyList(), apps = emptyList(), statuses = statuses,
    )

    private fun feed(vararg cards: UpdateCard) =
        EngineFeed(null, null, StreamStatus.Live, true, false, false, emptyList(), emptyList(), cards.toList(), 0, false, emptyList())

    @Test
    fun aCardCarriesEachStatusNewestFirstWithItsAge() {
        val statuses = listOf(
            status("rover", "blocked", "Waiting on the **Heroku** key", noon - 3 * 60_000),
            status("scout", "working", "Reviewing", noon - 10 * 60_000),
        )
        val state = mapper.map(feed(card(statuses)), listOf(mega), emptyList(), emptyList(), null)
        val item = state.sections.flatMap { it.items }.single() as FeedItem.Update
        assertEquals(listOf("Rover", "Scout"), item.statuses.map { it.agent.name })
        val newest = item.statuses.first()
        assertEquals(LiveState.Blocked, newest.state)
        assertEquals("updated 3m ago", newest.updated)
        assertEquals(CardKinds.Update to "u1", newest.cardKind to newest.cardId)
        // One line on the card, in plain words.
        assertEquals("Rover · Blocked: Waiting on the Heroku key", statusSummary(newest))
        assertEquals("Scout · Working: Reviewing", statusSummary(item.statuses[1]))
    }

    @Test
    fun waitingReadsAsWaitingOnYouAndAnUnknownStateAsWorking() {
        assertEquals("Waiting on you", liveState("waiting").label)
        assertEquals(LiveState.Done, liveState("done"))
        assertEquals(LiveState.Working, liveState("sleeping"))
    }

    @Test
    fun aCardWithoutStatusesHasNone() {
        val state = mapper.map(feed(card(emptyList())), listOf(mega), emptyList(), emptyList(), null)
        assertTrue((state.sections.flatMap { it.items }.single() as FeedItem.Update).statuses.isEmpty())
    }

    @Test
    fun onlyAMoveIntoBlockedOrWaitingNotifies() {
        val rules = NotificationRules()
        fun next(vararg statuses: ThreadStatusView) = rules.next(true, emptyList(), feed(card(statuses.toList())))
        // What was there when the app opened is never announced.
        assertEquals(emptyList(), next(status("rover", "blocked", "Old news", noon - 60_000)))
        // Its words changing while it stays blocked: quiet.
        assertEquals(emptyList(), next(status("rover", "blocked", "Still old news", noon - 50_000)))
        assertEquals(emptyList(), next(status("rover", "working", "Deploying", noon - 40_000)))
        assertEquals(
            listOf(DesktopNotice("status-update-u1-rover-${noon - 30_000}", "Rover is blocked · Mega", "Key refused", "u1", sound = Sound.Message)),
            next(status("rover", "blocked", "Key **refused**", noon - 30_000)),
        )
        assertEquals(
            listOf("Rover is waiting on you · Mega"),
            next(status("rover", "waiting", "Which region?", noon - 20_000)).map { it.title },
        )
        assertEquals(emptyList(), next(status("rover", "done", "Deployed", noon - 10_000)))
        // A second agent's new status, made blocked after the app opened, is announced.
        assertEquals(
            listOf("Scout is blocked · Mega"),
            next(status("rover", "done", "Deployed", noon - 10_000), status("scout", "blocked", "Tests red", noon - 5_000)).map { it.title },
        )
    }
}
