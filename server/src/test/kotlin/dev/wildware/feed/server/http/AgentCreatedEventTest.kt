package dev.wildware.feed.server.http

import dev.wildware.feed.server.App
import dev.wildware.feed.server.Config
import dev.wildware.feed.server.db.Database
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

/** A new agent is announced to its team's screens, whichever way it came in. */
class AgentCreatedEventTest {
    private val config = Config(
        dataDir = "unused", adminPasswordHash = "\$argon2id\$x", sessionSecret = "s".repeat(32), tokenSecret = "t".repeat(32),
        publicBaseUrl = "https://feed.example.com", maxImageBytes = 1, maxVideoBytes = 1, maxFileBytes = 1, holdSeconds = 1,
        apns = null, port = 0, host = "127.0.0.1", origin = "https://feed.example.com",
    )

    @Test
    fun `minting an agent publishes agent created to its team`() {
        val app = App(config, Database.memory())
        val seen = mutableListOf<Triple<String, String, String>>()
        val stop = app.bus.subscribe { e -> if (e.type == "agent.created") seen += Triple(e.team, e.payload["agentId"]!!.jsonPrimitive.content, e.payload["name"]!!.jsonPrimitive.content) }
        val (agent, _) = app.agents.mint("alpha")
        stop()
        assertEquals(listOf(Triple(dev.wildware.feed.server.db.Tenant.HOME, agent.id, "alpha")), seen)
        app.close()
    }

    @Test
    fun `approving a pairing publishes agent created`() {
        val app = App(config, Database.memory())
        val (_, key) = app.devices.mint("Phone")
        val seen = mutableListOf<Pair<String, String>>()
        val stop = app.bus.subscribe { e -> if (e.type == "agent.created") seen += e.payload["agentId"]!!.jsonPrimitive.content to e.payload["name"]!!.jsonPrimitive.content }
        testApplication {
            application { feed(app) }
            val started = client.post("/api/pair") { header("Content-Type", "application/json"); setBody("""{"name":"laptop","host":"h","cwd":"/w"}""") }
            val id = Wire.json.parseToJsonElement(started.bodyAsText()).jsonObject["pairing_id"]!!.jsonPrimitive.content
            assertEquals(0, seen.size)
            val approved = client.post("/api/pairings/$id/approve") { header("Authorization", "Bearer $key") }
            assertEquals(200, approved.status.value)
        }
        stop()
        assertEquals(1, seen.size)
        assertEquals("laptop", seen.single().second)
        app.close()
    }
}
