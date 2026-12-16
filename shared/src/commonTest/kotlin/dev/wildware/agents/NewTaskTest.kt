package dev.wildware.agents

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NewTaskTest {
    private val json = headersOf(HttpHeaders.ContentType, "application/json")

    @Test
    fun `the title is the bold first line and the description follows`() {
        assertEquals("**Fix login**", NewTask("  Fix login ").body)
        assertEquals("**Fix login**\n\nIt fails on Safari.", NewTask("Fix login", "  It fails on Safari.\n").body)
    }

    @Test
    fun `a task posts first and then sets its status and assignees and size and due date`() = runTest {
        val calls = mutableListOf<String>()
        val client = DashboardClient("https://dash.test/", "key", MockEngine { request ->
            calls += request.url.encodedPath
            when (request.url.encodedPath) {
                "/api/messages" -> respond("""{"message":{"id":"m1"}}""", HttpStatusCode.Created, json)
                "/api/cards/message/m1/assignees" -> respond("""{"assignees":[]}""", HttpStatusCode.OK, json)
                "/api/cards/message/m1/work" -> respond("""{"card":{"kind":"message","id":"m1"}}""", HttpStatusCode.OK, json)
                else -> respond("""{"status":"in_progress"}""", HttpStatusCode.OK, json)
            }
        })
        val made = client.createTask(
            mapOf("project" to "garden"),
            NewTask("Fix login", status = "in_progress", assignees = listOf("agent:a1"), size = 5, due = "2026-12-31"),
        )
        assertEquals(TaskCreated("m1", emptyList()), made)
        assertEquals(
            listOf("/api/messages", "/api/cards/message/m1/status", "/api/cards/message/m1/assignees", "/api/cards/message/m1/work"),
            calls,
        )
    }

    @Test
    fun `only the details that were chosen are sent`() = runTest {
        val calls = mutableListOf<String>()
        val client = DashboardClient("https://dash.test/", "key", MockEngine { request ->
            calls += request.url.encodedPath
            if (request.url.encodedPath == "/api/messages") respond("""{"message":{"id":"m2"}}""", HttpStatusCode.Created, json)
            else respond("""{"status":"todo"}""", HttpStatusCode.OK, json)
        })
        assertTrue(client.createTask(mapOf("project" to "garden"), NewTask("Plain")).complete)
        assertEquals(listOf("/api/messages", "/api/cards/message/m2/status"), calls)
    }

    @Test
    fun `a detail that fails is named and the post stays and the other details still go`() = runTest {
        val calls = mutableListOf<String>()
        val client = DashboardClient("https://dash.test/", "key", MockEngine { request ->
            calls += request.url.encodedPath
            when (request.url.encodedPath) {
                "/api/messages" -> respond("""{"message":{"id":"m3"}}""", HttpStatusCode.Created, json)
                "/api/cards/message/m3/assignees" -> respondError(HttpStatusCode.Forbidden)
                "/api/cards/message/m3/work" -> respond("""{"card":{"kind":"message","id":"m3"}}""", HttpStatusCode.OK, json)
                else -> respond("""{"status":"todo"}""", HttpStatusCode.OK, json)
            }
        })
        val made = client.createTask(mapOf("project" to "garden"), NewTask("T", assignees = listOf("member:x"), size = 3))
        assertEquals("m3", made.id)
        assertEquals(listOf("assignees"), made.unsaved)
        assertTrue("/api/cards/message/m3/work" in calls)
    }

    @Test
    fun `a post that fails throws and sets nothing`() = runTest {
        val calls = mutableListOf<String>()
        val client = DashboardClient("https://dash.test/", "key", MockEngine { request ->
            calls += request.url.encodedPath
            respondError(HttpStatusCode.ServiceUnavailable)
        })
        val failed = runCatching { client.createTask(mapOf("project" to "garden"), NewTask("T")) }
        assertTrue(failed.isFailure)
        assertEquals(listOf("/api/messages"), calls)
    }
}
