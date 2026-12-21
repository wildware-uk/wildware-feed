package dev.wildware.agents

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Shared skills on the wire: every answer the app reads, every write it sends. */
class SkillsClientTest {
    private val sam = """{"kind":"person","name":"Sam"}"""
    private val robot = """{"kind":"agent","name":"robot"}"""

    private val summary = """"id":"s1","name":"release-notes","description":"How to write release notes.","version":3,"enabled":true,""" +
        """"fileCount":2,"createdBy":$sam,"updatedBy":$robot,"createdAt":"2026-12-01T10:00:00Z","updatedAt":"2026-12-02T10:00:00Z","canManage":true"""
    private val detail = """{$summary,"instructions":"# Steps","files":[{"path":"SKILL.md","content":"# Steps","executable":false},""" +
        """{"path":"scripts/run.sh","content":"echo hi","executable":true}]}"""

    private val calls = mutableListOf<String>()
    private var sent = ""

    private fun client(status: HttpStatusCode = HttpStatusCode.OK, answer: String) =
        DashboardClient("https://dash.test/", "device-key", MockEngine { request ->
            val query = request.url.encodedQuery
            calls += "${request.method.value} ${request.url.encodedPath}" + if (query.isEmpty()) "" else "?$query"
            sent = (request.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString() ?: ""
            respond(answer, status, headersOf(HttpHeaders.ContentType, "application/json"))
        })

    @Test
    fun theListReadsEverySummaryField() = runTest {
        val skill = client(answer = """{"skills":[{$summary}]}""").skills()!!.single()
        assertEquals("release-notes", skill.name)
        assertEquals("How to write release notes.", skill.description)
        assertEquals(3, skill.version)
        assertTrue(skill.enabled)
        assertTrue(skill.canManage)
        assertEquals(2, skill.fileCount)
        assertEquals("agent", skill.updatedBy.kind)
        assertEquals("robot", skill.updatedBy.name)
        assertEquals("Sam", skill.createdBy.name)
        assertTrue(skill.updatedAtMillis > skill.createdAtMillis)
        assertEquals(listOf("GET /api/skills"), calls)
    }

    @Test
    fun aSearchIsSentAsQ() = runTest {
        client(answer = """{"skills":[]}""").skills("release")
        assertEquals(listOf("GET /api/skills?q=release"), calls)
    }

    @Test
    fun aDashboardWithoutSkillsAnswersNull() = runTest {
        assertNull(client(HttpStatusCode.NotFound, """{"error":"not_found"}""").skills())
        assertNull(client(HttpStatusCode.NotFound, "Not found").skills())
    }

    @Test
    fun oneSkillReadsItsInstructionsAndFiles() = runTest {
        val skill = client(answer = """{"skill":$detail}""").skill("release-notes")!!
        assertEquals("# Steps", skill.instructions)
        assertEquals(listOf("SKILL.md", "scripts/run.sh"), skill.files.map { it.path })
        assertTrue(skill.files[1].executable)
        assertEquals("echo hi", skill.files[1].content)
        assertEquals(listOf("GET /api/skills/release-notes"), calls)
        assertNull(client(HttpStatusCode.NotFound, """{"error":"not_found"}""").skill("gone"))
    }

    @Test
    fun aNewSkillSendsItsWords() = runTest {
        val skill = client(HttpStatusCode.Created, """{"skill":$detail}""").createSkill("release-notes", "How.", "# Steps", null)
        assertEquals("release-notes", skill.name)
        assertEquals(listOf("POST /api/skills"), calls)
        assertEquals("""{"name":"release-notes","description":"How.","instructions":"# Steps"}""", sent)
    }

    @Test
    fun anEditNamesTheVersionItStartedFrom() = runTest {
        val saved = client(answer = """{"skill":$detail}""").saveSkill("release-notes", 2, "How.", "# Steps", "Tidied")
        assertEquals("release-notes", (saved as SkillSave.Saved).skill.name)
        assertEquals(listOf("PUT /api/skills/release-notes"), calls)
        assertEquals("""{"baseVersion":2,"description":"How.","instructions":"# Steps","note":"Tidied"}""", sent)
    }

    @Test
    fun anEditSomeoneElseBeatGivesTheirs() = runTest {
        val saved = client(HttpStatusCode.Conflict, """{"error":"conflict","message":"changed since version 2","baseVersion":2,"skill":$detail}""")
            .saveSkill("release-notes", 2, "How.", "# Mine", null)
        val conflict = saved as SkillSave.Conflict
        assertEquals(3, conflict.theirs.version)
        assertEquals("# Steps", conflict.theirs.instructions)
    }

    @Test
    fun theHistoryAndAnOldVersionRead() = runTest {
        val version = """"version":1,"description":"First.","note":"Made","savedBy":$sam,"savedAt":"2026-12-01T10:00:00Z","restoredFrom":null,"fileCount":1"""
        val history = client(answer = """{"versions":[{$version}],"kept":50}""").skillVersions("release-notes")
        assertEquals(50, history.kept)
        assertEquals("Made", history.versions.single().note)
        assertNull(history.versions.single().restoredFrom)
        assertNotNull(history.versions.single().savedBy)
        val old = client(answer = """{"version":{$version,"instructions":"Old words","files":[{"path":"SKILL.md","content":"Old words"}]}}""")
            .skillVersion("release-notes", 1)
        assertEquals("Old words", old.instructions)
        assertEquals("SKILL.md", old.files.single().path)
        assertEquals(listOf("GET /api/skills/release-notes/versions", "GET /api/skills/release-notes/versions/1"), calls)
    }

    @Test
    fun restoreSwitchAndDeleteSendWhatTheDashboardExpects() = runTest {
        client(answer = """{"skill":$detail}""").restoreSkill("release-notes", 1, 3)
        assertEquals("""{"version":1,"baseVersion":3}""", sent)
        client(answer = """{"skill":$detail}""").setSkillEnabled("release-notes", false)
        assertEquals("""{"enabled":false}""", sent)
        client(answer = """{"skill":{"id":"s1","name":"release-notes","deleted":true}}""").deleteSkill("release-notes")
        assertEquals(
            listOf("POST /api/skills/release-notes/restore", "POST /api/skills/release-notes/enabled", "DELETE /api/skills/release-notes"),
            calls,
        )
    }

    @Test
    fun skillUpdatedIsReadAndOtherEventsAreNot() {
        val payload = Json.parseToJsonElement("""{"name":"release-notes","version":4,"change":"edited"}""") as JsonObject
        assertEquals(SkillChange("release-notes", 4, "edited"), skillChange(StreamEvent("skill.updated", 1, payload)))
        assertNull(skillChange(StreamEvent("doc.updated", 1, payload)))
        assertNull(skillChange(StreamEvent("something.new", 1, payload)))
        assertEquals("resync", skillChange(StreamEvent(StreamEvent.Resync, 0, null))?.change)
    }

    @Test
    fun namesFollowTheRule() {
        for (good in listOf("a", "release-notes", "web-3d", "a".repeat(64))) assertNull(skillNameProblem(good), good)
        for (bad in listOf("", "Release", "a_b", "-a", "a-", "a--b", "a b", "a".repeat(65), "synced", "anthropic-x", "claude", "claude-tips")) {
            assertNotNull(skillNameProblem(bad), bad)
        }
    }

    @Test
    fun descriptionsFollowTheRule() {
        assertNull(skillDescriptionProblem("How to write release notes."))
        for (bad in listOf("", "two\nlines", "a <tag>", "x".repeat(1025))) assertNotNull(skillDescriptionProblem(bad), bad.take(20))
    }
}
