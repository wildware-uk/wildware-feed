package dev.wildware.agents.app

import dev.wildware.agents.DashboardClient
import dev.wildware.agents.SkillChange
import dev.wildware.agents.app.engine.SkillsWatch
import dev.wildware.agents.app.feed.SkillsAction
import dev.wildware.agents.app.feed.SkillsState
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the Skills page holds: the list, one skill, saving over a newer version, history, the switch, delete. */
class SkillsWatchTest {
    private val answers = Collections.synchronizedMap(mutableMapOf<String, Pair<Int, String>>())
    private val calls = Collections.synchronizedList(mutableListOf<String>())
    private val bodies = Collections.synchronizedList(mutableListOf<String>())
    /** An answer whose call has a gate here waits for it, as on a slow line. */
    private val gates = Collections.synchronizedMap(mutableMapOf<String, CompletableDeferred<Unit>>())
    private val changes = MutableSharedFlow<SkillChange>(extraBufferCapacity = 8)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val client = DashboardClient("https://dash.test/", "key", MockEngine { request ->
        val query = request.url.encodedQuery
        val call = "${request.method.value} ${request.url.encodedPath}" + if (query.isEmpty()) "" else "?$query"
        calls += call
        (request.body as? OutgoingContent.ByteArrayContent)?.let { bodies += it.bytes().decodeToString() }
        gates[call]?.await()
        val (status, answer) = answers[call] ?: (404 to """{"error":"not_found"}""")
        respond(answer, HttpStatusCode.fromValue(status), headersOf(HttpHeaders.ContentType, "application/json"))
    })

    @AfterTest
    fun stop() = scope.cancel()

    private fun summary(name: String, version: Int = 1, enabled: Boolean = true) =
        """"id":"$name","name":"$name","description":"About $name.","version":$version,"enabled":$enabled,"fileCount":1,""" +
            """"updatedBy":{"kind":"agent","name":"robot"},"updatedAt":"2026-12-01T10:00:00Z","canManage":true"""

    private fun detail(version: Int = 1, words: String = "Steps.", enabled: Boolean = true) =
        """{"skill":{${summary("notes", version, enabled)},"instructions":"$words","files":[{"path":"SKILL.md","content":"$words"}]}}"""

    private fun list(vararg names: String) = 200 to """{"skills":[${names.joinToString(",") { "{${summary(it)}}" }}]}"""

    private fun watch(): SkillsWatch {
        if ("GET /api/skills" !in answers) answers["GET /api/skills"] = list("notes")
        answers.getOrPut("GET /api/skills/notes") { 200 to detail() }
        return SkillsWatch(client, scope, changes, ago = { "just now" })
    }

    private suspend fun SkillsWatch.until(test: (SkillsState) -> Boolean) = withTimeout(10_000) { state.first(test) }

    private suspend fun SkillsWatch.openNotes(): SkillsWatch {
        handle(SkillsAction.Show(true))
        until { it.loaded }
        handle(SkillsAction.Open("notes"))
        until { it.open != null }
        changesHeard()
        return this
    }

    private suspend fun changesHeard() = withTimeout(10_000) { changes.subscriptionCount.first { it > 0 } }

    @Test
    fun theListIsReadWithWhoChangedItAndWhen() = runBlocking {
        val watch = watch()
        val row = watch.until { it.loaded }.skills.single()
        assertTrue(watch.state.value.available)
        assertEquals("notes", row.name)
        assertEquals("About notes.", row.description)
        assertEquals("robot", row.changedBy)
        assertEquals("just now", row.changedAgo)
        assertTrue(row.enabled)
    }

    @Test
    fun aDashboardWithoutSkillsOffersNoPageAndSaysNothing() = runBlocking {
        answers["GET /api/skills"] = 404 to """{"error":"not_found"}"""
        val watch = watch()
        val state = watch.until { it.loaded }
        assertFalse(state.available)
        assertNull(state.problem)
    }

    @Test
    fun aSearchReadsTheListAgain() = runBlocking {
        answers["GET /api/skills?q=rel"] = list("release")
        val watch = watch()
        watch.handle(SkillsAction.Show(true))
        watch.until { it.loaded }
        watch.handle(SkillsAction.Search("rel"))
        watch.until { it.skills.map { s -> s.name } == listOf("release") }
        Unit
    }

    @Test
    fun aChangeReadsTheListAndTheOpenSkillAgainAtTheSameVersionToo() = runBlocking {
        val watch = watch().openNotes()
        answers["GET /api/skills/notes"] = 200 to detail(enabled = false)
        changes.emit(SkillChange("notes", 1, "disabled"))
        watch.until { it.open?.enabled == false }
        answers["GET /api/skills"] = list("notes", "release")
        changes.emit(SkillChange("release", 1, "created"))
        watch.until { it.skills.size == 2 }
        Unit
    }

    @Test
    fun aSkillSomeoneDeletedClosesAndSaysSo() = runBlocking {
        val watch = watch().openNotes()
        changes.emit(SkillChange("notes", 1, "deleted"))
        val state = watch.until { it.open == null }
        assertEquals("“notes” was deleted.", state.problem)
    }

    @Test
    fun aSaveSendsTheVersionItStartedFromAndCallsBack() = runBlocking {
        val watch = watch().openNotes()
        answers["PUT /api/skills/notes"] = 200 to detail(2, "New steps.")
        var done = false
        watch.handle(SkillsAction.Save("notes", "About notes.", "New steps.", "", 1) { done = true })
        watch.until { it.open?.version == 2L && !it.saving }
        assertTrue(done)
        assertTrue(bodies.last().contains("\"baseVersion\":1"))
        assertFalse(bodies.last().contains("\"note\""), "an empty note is not sent")
    }

    @Test
    fun aSaveSomeoneElseBeatKeepsBothTexts() = runBlocking {
        val watch = watch().openNotes()
        answers["PUT /api/skills/notes"] = 409 to """{"error":"conflict","baseVersion":1,"skill":${detail(2, "Theirs.").removePrefix("""{"skill":""").removeSuffix("}")}}"""
        var done = false
        watch.handle(SkillsAction.Save("notes", "About notes.", "Mine.", "why", 1) { done = true })
        val conflict = watch.until { it.conflict != null }.conflict!!
        assertFalse(done)
        assertEquals("Theirs.", conflict.theirsInstructions)
        assertEquals("Mine.", conflict.mineInstructions)
        assertEquals("why", conflict.mineNote)
        assertEquals(2, conflict.theirsVersion)
        assertEquals("robot", conflict.theirsBy)
    }

    @Test
    fun aRefusedSaveSaysWhyAndKeepsTheDraft() = runBlocking {
        val watch = watch().openNotes()
        answers["PUT /api/skills/notes"] = 400 to """{"error":"invalid_argument","message":"Too big."}"""
        var done = false
        watch.handle(SkillsAction.Save("notes", "About notes.", "Mine.", "", 1) { done = true })
        assertEquals("Couldn't save it. Too big.", watch.until { it.saveProblem != null }.saveProblem)
        assertFalse(done)
    }

    @Test
    fun aSaveOfASkillThatHasGoneSaysSo() = runBlocking {
        val watch = watch().openNotes()
        answers["PUT /api/skills/notes"] = 404 to """{"error":"not_found"}"""
        watch.handle(SkillsAction.Save("notes", "About notes.", "Mine.", "", 1))
        val state = watch.until { it.gone == "notes" && !it.saving }
        assertEquals("“notes” was deleted.", state.problem)
    }

    @Test
    fun aSaveThatLandsAfterTheFormIsGoneStillShowsOnItsSkill() = runBlocking {
        val watch = watch().openNotes()
        answers["PUT /api/skills/notes"] = 200 to detail(2, "New steps.")
        val gate = CompletableDeferred<Unit>().also { gates["PUT /api/skills/notes"] = it }
        watch.handle(SkillsAction.Save("notes", "About notes.", "New steps.", "", 1))
        watch.handle(SkillsAction.ClearProblem)
        gate.complete(Unit)
        watch.until { it.open?.version == 2L }
        Unit
    }

    @Test
    fun aNewSkillOpensOnceMade() = runBlocking {
        answers["POST /api/skills"] = 201 to detail()
        val watch = watch()
        watch.handle(SkillsAction.Show(true))
        var done = false
        watch.handle(SkillsAction.Create("notes", "About notes.", "Steps.", "") { done = true })
        watch.until { it.open?.name == "notes" && !it.saving }
        assertTrue(done)
    }

    @Test
    fun theSwitchSendsAndShowsTheNewState() = runBlocking {
        answers["POST /api/skills/notes/enabled"] = 200 to detail(enabled = false)
        val watch = watch().openNotes()
        watch.handle(SkillsAction.SetEnabled(false))
        watch.until { it.open?.enabled == false }
        assertEquals("""{"enabled":false}""", bodies.last())
    }

    @Test
    fun deleteClosesItAndReadsTheList() = runBlocking {
        answers["DELETE /api/skills/notes"] = 200 to """{"skill":{"id":"s","name":"notes","deleted":true}}"""
        val watch = watch().openNotes()
        answers["GET /api/skills"] = list()
        watch.handle(SkillsAction.Delete)
        watch.until { it.open == null && it.skills.isEmpty() }
        assertNull(watch.state.value.problem)
    }

    @Test
    fun historyShowsAnOldVersionAndRestoresIt() = runBlocking {
        val old = """"version":1,"description":"About notes.","note":"Made","savedBy":{"kind":"person","name":"Sam"},"savedAt":"2026-12-01T10:00:00Z","fileCount":1"""
        answers["GET /api/skills/notes"] = 200 to detail(2, "Now.")
        answers["GET /api/skills/notes/versions"] = 200 to """{"versions":[{$old}],"kept":50}"""
        answers["GET /api/skills/notes/versions/1"] = 200 to """{"version":{$old,"instructions":"Then.","files":[]}}"""
        answers["POST /api/skills/notes/restore"] = 200 to detail(3, "Then.")
        val watch = watch().openNotes()
        watch.handle(SkillsAction.History(true))
        val row = watch.until { !it.open?.history.isNullOrEmpty() }.open!!.history!!.single()
        assertEquals("Made", row.note)
        assertEquals("Sam", row.savedBy)
        watch.handle(SkillsAction.ViewVersion(1))
        assertEquals("Then.", watch.until { it.open?.viewing != null }.open!!.viewing!!.instructions)
        watch.handle(SkillsAction.Restore(1))
        val restored = watch.until { it.open?.version == 3L }.open!!
        assertNull(restored.viewing)
        assertEquals("""{"version":1,"baseVersion":2}""", bodies.last())
    }

    @Test
    fun aHistoryThatCannotBeReadCloses() = runBlocking {
        answers["GET /api/skills/notes"] = 200 to detail(2, "Now.")
        val watch = watch().openNotes()
        watch.handle(SkillsAction.History(true))
        val state = watch.until { it.problem != null }
        assertNull(state.open!!.history)
    }

    @Test
    fun nothingIsReadAgainOnceThePageIsOff() = runBlocking {
        val watch = watch().openNotes()
        watch.handle(SkillsAction.Show(false))
        delay(100)
        val before = calls.size
        changes.emit(SkillChange("notes", 2, "edited"))
        delay(200)
        assertEquals(before, calls.size)
    }

    private fun other() = """{"skill":{${summary("other")},"instructions":"Other.","files":[]}}"""

    private fun listReads() = synchronized(calls) { calls.count { it == "GET /api/skills" } }

    /**
     * Sends [action] for "notes" on a slow line, opens "other" meanwhile, then lets the answer in:
     * "other" must still be the open skill.
     */
    private suspend fun SkillsWatch.lateAnswerFor(call: String, action: SkillsAction) {
        answers["GET /api/skills/other"] = 200 to other()
        val gate = CompletableDeferred<Unit>().also { gates[call] = it }
        handle(action)
        withTimeout(10_000) { while (call !in calls) delay(5) }
        handle(SkillsAction.Open("other"))
        until { it.open?.name == "other" }
        val before = listReads()
        gate.complete(Unit)
        withTimeout(10_000) { while (listReads() == before) delay(5) }
        delay(100)
        assertEquals("other", state.value.open?.name)
    }

    @Test
    fun aLateSwitchNeverChangesWhichSkillIsOpen() = runBlocking {
        answers["POST /api/skills/notes/enabled"] = 200 to detail(enabled = false)
        watch().openNotes().lateAnswerFor("POST /api/skills/notes/enabled", SkillsAction.SetEnabled(false))
    }

    @Test
    fun aSlowReadThatFailsNeverStopsTheSkillClickedAfterIt() = runBlocking {
        val watch = watch()
        watch.handle(SkillsAction.Show(true))
        watch.until { it.loaded }
        answers["GET /api/skills/notes"] = 500 to """{"error":"broken"}"""
        answers["GET /api/skills/other"] = 200 to other()
        val first = CompletableDeferred<Unit>().also { gates["GET /api/skills/notes"] = it }
        val second = CompletableDeferred<Unit>().also { gates["GET /api/skills/other"] = it }
        watch.handle(SkillsAction.Open("notes"))
        watch.handle(SkillsAction.Open("other"))
        withTimeout(10_000) { while (!calls.containsAll(listOf("GET /api/skills/notes", "GET /api/skills/other"))) delay(5) }
        first.complete(Unit)
        delay(200)
        second.complete(Unit)
        val state = watch.until { it.open?.name == "other" }
        assertEquals(null, state.problem)
    }

    @Test
    fun aLateDeleteNeverClosesAnotherSkill() = runBlocking {
        answers["DELETE /api/skills/notes"] = 200 to """{"skill":{"id":"s","name":"notes","deleted":true}}"""
        watch().openNotes().lateAnswerFor("DELETE /api/skills/notes", SkillsAction.Delete)
    }

    @Test
    fun aLateRestoreNeverChangesWhichSkillIsOpen() = runBlocking {
        answers["POST /api/skills/notes/restore"] = 200 to detail(2)
        watch().openNotes().lateAnswerFor("POST /api/skills/notes/restore", SkillsAction.Restore(1))
    }

    @Test
    fun aLateNewSkillNeverTakesOverFromOneOpenedMeanwhile() = runBlocking {
        answers["POST /api/skills"] = 201 to detail()
        val watch = watch().openNotes()
        // The form is put away before another skill is opened.
        answers["GET /api/skills/other"] = 200 to other()
        val gate = CompletableDeferred<Unit>().also { gates["POST /api/skills"] = it }
        watch.handle(SkillsAction.Create("notes", "About notes.", "Steps.", ""))
        withTimeout(10_000) { while ("POST /api/skills" !in calls) delay(5) }
        watch.handle(SkillsAction.ClearProblem)
        watch.handle(SkillsAction.Open("other"))
        watch.until { it.open?.name == "other" }
        val before = listReads()
        gate.complete(Unit)
        withTimeout(10_000) { while (listReads() == before) delay(5) }
        delay(100)
        assertEquals("other", watch.state.value.open?.name)
    }
}
