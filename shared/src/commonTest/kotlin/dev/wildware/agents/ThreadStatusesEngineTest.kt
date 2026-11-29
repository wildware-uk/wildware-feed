package dev.wildware.agents

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Live statuses on threads (docs/THREAD_STATUS.md): read once, read again on a change, drawn on their card. */
class ThreadStatusesEngineTest {
    private fun TestScope.started(server: FakeDashboard): Dashboard {
        val dashboard = Dashboard(server.client(), backgroundScope, ReadMarks(), clock = { testScheduler.currentTime })
        dashboard.start()
        runCurrent()
        return dashboard
    }

    /** Lets the reads in flight land, without running the engine's timers for ever. */
    private fun TestScope.settle() = repeat(5) {
        runCurrent()
        advanceTimeBy(10)
    }

    private fun Dashboard.card(): UpdateCard = everything.state.value.cards.single() as UpdateCard

    private fun status(state: String, text: String, at: Long) =
        ThreadStatusView(CardRef(CardKinds.Update, "u1"), "p1", "a1", "Rover", state, text, at, at)

    private fun event() = buildJsonObject {
        put("card", buildJsonObject { put("kind", "update"); put("id", "u1") })
        put("projectId", "p1")
        put("agentId", "a1")
    }

    @Test
    fun aStatusShowsOnItsCardAndAChangeReadsTheListAgain() = runTest {
        val server = FakeDashboard(testScheduler).apply {
            updates = listOf(FakeDashboard.update("u1", 5))
            statuses = listOf(status("working", "Starting", 1))
        }
        val dashboard = started(server)
        settle()
        assertEquals(listOf("Starting"), dashboard.card().statuses.map { it.text })
        val snapshots = server.count("/api/snapshot?")

        server.statuses = listOf(status("blocked", "Key refused", 2))
        server.seq = 11
        val stream = server.connections.single()
        stream.event("thread_status.updated", 11, event())
        stream.event("thread_status.updated", 12, event())
        settle()

        assertEquals(listOf("blocked"), dashboard.card().statuses.map { it.state })
        assertEquals(snapshots, server.count("/api/snapshot?"), "no page read for a status")
        assertTrue(server.count("/api/thread-statuses") <= 3, "a burst reads the small list, not once per event")
    }

    @Test
    fun clearingOneTakesItOffAtOnceAndTellsTheServer() = runTest {
        val server = FakeDashboard(testScheduler).apply {
            updates = listOf(FakeDashboard.update("u1", 5))
            statuses = listOf(status("waiting", "Which region?", 1))
        }
        val dashboard = started(server)
        settle()
        assertEquals(1, dashboard.card().statuses.size)

        server.statuses = emptyList()
        dashboard.clearThreadStatus(CardRef(CardKinds.Update, "u1"), "a1")
        settle()
        assertTrue(dashboard.card().statuses.isEmpty())
        assertEquals(listOf("DELETE /api/cards/update/u1/statuses/a1"), server.writes.map { it.first })
    }
}
