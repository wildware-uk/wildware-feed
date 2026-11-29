package dev.wildware.feed.server.http

import dev.wildware.feed.server.App
import dev.wildware.feed.server.Config
import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.db.Tenant
import dev.wildware.feed.server.domain.Agents
import dev.wildware.feed.server.domain.Secrets
import dev.wildware.feed.server.events.AppEvent
import dev.wildware.feed.server.mcp.Discovery
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `share_secret` (migration 083, docs/SECRETS.md "An agent shares its own secret"): the agent that
 * made a secret lets another agent on its team read it, or takes that back. Nobody else's secret,
 * nobody on another team, nothing paused; and no value anywhere.
 */
class AgentSharesSecretTest {
    private val config = Config(
        dataDir = "unused", adminPasswordHash = "\$argon2id\$x", sessionSecret = "s".repeat(32), tokenSecret = "t".repeat(32),
        publicBaseUrl = "http://127.0.0.1", maxImageBytes = 1, maxVideoBytes = 1, maxFileBytes = 1, holdSeconds = 1,
        apns = null, port = 0, host = "127.0.0.1", origin = "http://127.0.0.1",
        secretsKeys = Config.SecretsKeys("k".repeat(40)),
        teamDomain = "feed.test",
    )

    // Not a real key: a marker the test looks for everywhere it must not be.
    private val value = "sk-test-NOT-REAL-agent-share-5e2a"

    private fun postgres(): Database {
        val url = System.getenv("PG_TEST_URL")
        org.junit.jupiter.api.Assumptions.assumeTrue(!url.isNullOrBlank(), "PG_TEST_URL not set")
        val schema = "t_" + java.util.UUID.randomUUID().toString().replace("-", "")
        Database.postgresConnection(url!!, null).use { c -> c.createStatement().use { it.execute("CREATE SCHEMA \"$schema\"") } }
        return Database.openPostgres(url, schema = schema, onClose = {
            Database.postgresConnection(url, null).use { c -> c.createStatement().use { it.execute("DROP SCHEMA \"$schema\" CASCADE") } }
        })
    }

    private class Ctx(
        val app: App,
        val ownerKey: String,
        /** Makes secrets. */
        val forge: Agents.Agent,
        val scout: Agents.Agent,
        val relay: Agents.Agent,
        /** An agent on the other team, bravo. */
        val stranger: Agents.Agent,
        val transcript: StringBuilder = StringBuilder(),
    )

    private fun withApp(db: Database, block: suspend ApplicationTestBuilder.(Ctx) -> Unit) {
        val app = App(config, db)
        val events = mutableListOf<AppEvent>()
        var stop: () -> Unit = {}
        try {
            Tenant.allTeams {
                for (t in listOf("alpha", "bravo")) app.db.update("INSERT INTO teams (id, slug, name, created_at) VALUES (?, ?, ?, 1)", t, t, t)
            }
            val stranger = Tenant.with("bravo") {
                app.people.createOwner("owner@bravo.test", "Bea", "another long password")
                app.agents.mint("carol").first
            }
            val ctx = Tenant.with("alpha") {
                val owner = app.people.createOwner("owner@alpha.test", "Olive", "a long password here")
                Ctx(
                    app, app.devices.mint("Olive's phone", owner.id).second,
                    app.agents.mint("forge").first, app.agents.mint("scout").first, app.agents.mint("relay").first,
                    stranger,
                )
            }
            stop = Tenant.with("alpha") { app.bus.subscribe { synchronized(events) { events += it } } }
            testApplication {
                application { feed(app) }
                block(ctx)
            }
            assertFalse(value in ctx.transcript.toString(), "a tool result carried the value")
            synchronized(events) { for (e in events) assertFalse(value in e.payload.toString(), "${e.type} carried the value") }
        } finally {
            stop()
            app.close()
        }
    }

    private fun Ctx.tool(agent: Agents.Agent, name: String, args: JsonObject): JsonObject = Tenant.with("alpha") {
        kotlinx.coroutines.runBlocking { app.tools.call(app, agent, buildJsonObject { put("name", name); put("arguments", args) }).json }
    }.also { transcript.append(it) }

    private fun Ctx.share(agent: Agents.Agent, name: String, to: String, share: Boolean? = null) = tool(agent, "share_secret", buildJsonObject {
        put("name", name); put("agent", to); if (share != null) put("share", share)
    })

    /** A secret [by] made, as create_secret_upload makes one: for itself alone, and its own. */
    private fun Ctx.made(by: Agents.Agent, name: String): String = Tenant.with("alpha") {
        app.secrets.create(name, value.toByteArray(), null, false, listOf(by.id), Secrets.Actor.agent(by)).id
    }

    private fun Ctx.visible(agent: Agents.Agent): List<String> =
        tool(agent, "list_secrets", buildJsonObject {}).data()["secrets"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }

    private fun Ctx.audit(id: String) = Tenant.with("alpha") { app.secrets.audit(id).reversed() }

    private suspend fun ApplicationTestBuilder.owner(c: Ctx, method: String, path: String, body: String? = null): HttpResponse {
        val setup: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {
            header("Host", "alpha.feed.test")
            header("Authorization", "Bearer ${c.ownerKey}")
            if (body != null) { header("Content-Type", "application/json"); setBody(body) }
        }
        return if (method == "PATCH") client.patch(path, setup) else client.get(path, setup)
    }

    /** The readers of [name] as the owner's Settings reads them: id to the agent that shared it (null: a person did). */
    private suspend fun ApplicationTestBuilder.readers(c: Ctx, name: String): Map<String, Pair<String?, String?>> {
        val text = owner(c, "GET", "/api/secrets").bodyAsText()
        assertFalse(value in text)
        val secret = Wire.json.parseToJsonElement(text).jsonObject["secrets"]!!.jsonArray.map { it.jsonObject }
            .single { it["name"]!!.jsonPrimitive.content == name }
        return secret["agents"]!!.jsonArray.associate { a ->
            val o = a.jsonObject
            o["id"]!!.jsonPrimitive.content to ((o["sharedBy"] as? JsonPrimitive)?.content to (o["sharedByName"] as? JsonPrimitive)?.content)
        }
    }

    private fun JsonObject.data() = this["structuredContent"]!!.jsonObject
    private fun JsonObject.error(): String? = this["structuredContent"]?.jsonObject?.get("error")?.jsonPrimitive?.content
    private fun JsonObject.state() = data()["state"]!!.jsonPrimitive.content
    private fun JsonObject.text(): String = this["content"]!!.jsonArray.joinToString(" ") { it.jsonObject["text"]!!.jsonPrimitive.content }

    @Test
    fun `on SQLite the maker shares a secret with another agent and takes it back`() = withApp(Database.memory()) { sharesAndUnshares(it) }

    @Test
    fun `on Postgres the maker shares a secret with another agent and takes it back`() = withApp(postgres()) { sharesAndUnshares(it) }

    private suspend fun ApplicationTestBuilder.sharesAndUnshares(c: Ctx) {
        val id = c.made(c.forge, "STRIPE_TEST_KEY")
        assertEquals(emptyList(), c.visible(c.scout))

        // By name, as an @mention takes it: any case, a leading @ is fine.
        val shared = c.share(c.forge, "STRIPE_TEST_KEY", "@Scout")
        assertNull(shared.error(), shared.toString())
        assertEquals("shared", shared.state())
        assertEquals(c.scout.id, shared.data()["agent"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        assertEquals(listOf("STRIPE_TEST_KEY"), c.visible(c.scout))
        assertNull(c.tool(c.scout, "secret_url", buildJsonObject { put("name", "STRIPE_TEST_KEY") }).error())

        // Audited as shared, by the agent, naming the reader.
        val row = c.audit(id).single { it.action == "shared" }
        assertEquals("agent", row.actor.kind)
        assertEquals(c.forge.id, row.actor.id)
        assertEquals("with scout", row.detail)

        // Settings says who shared it; the maker's own reader was not shared by anyone.
        assertEquals(mapOf(c.forge.id to (null to null), c.scout.id to (c.forge.id to "forge")), readers(c, "STRIPE_TEST_KEY"))

        // Again: nothing changes, and nothing more is audited.
        assertEquals("already_shared", c.share(c.forge, "STRIPE_TEST_KEY", "scout").state())
        assertEquals(1, c.audit(id).count { it.action == "shared" })

        // Taken back: scout can no longer read it, and that is audited too.
        val unshared = c.share(c.forge, "STRIPE_TEST_KEY", "scout", share = false)
        assertEquals("unshared", unshared.state(), unshared.toString())
        assertEquals(emptyList(), c.visible(c.scout))
        assertEquals("not_found", c.tool(c.scout, "secret_url", buildJsonObject { put("name", "STRIPE_TEST_KEY") }).error())
        val undone = c.audit(id).single { it.action == "unshared" }
        assertEquals(c.forge.id, undone.actor.id)
        assertEquals("from scout", undone.detail)
        assertEquals("not_shared", c.share(c.forge, "STRIPE_TEST_KEY", "scout", share = false).state())
        assertEquals(1, c.audit(id).count { it.action == "unshared" })

        // The same tool through call_tool, as a plain /mcp session runs it.
        val viaCall = Tenant.with("alpha") {
            kotlinx.coroutines.runBlocking {
                Discovery.call(c.app, c.forge, buildJsonObject {
                    put("name", "call_tool")
                    put("arguments", buildJsonObject {
                        put("name", "share_secret")
                        put("arguments", buildJsonObject { put("name", "STRIPE_TEST_KEY"); put("agent", "scout") })
                    })
                }).json
            }
        }
        assertEquals("shared", viaCall.state(), viaCall.toString())
        assertEquals("secrets", Discovery.area("share_secret"))
    }

    @Test
    fun `on SQLite it is refused for anyone else's secret, another team's agent, an unknown agent and a paused secret`() =
        withApp(Database.memory()) { refuses(it) }

    @Test
    fun `on Postgres it is refused for anyone else's secret, another team's agent, an unknown agent and a paused secret`() =
        withApp(postgres()) { refuses(it) }

    private suspend fun ApplicationTestBuilder.refuses(c: Ctx) {
        val mine = c.made(c.forge, "FORGE_KEY")
        // The owner's own secret, shared with forge: forge may read it, not pass it on.
        Tenant.with("alpha") { c.app.secrets.create("OWNER_KEY", value.toByteArray(), null, false, listOf(c.forge.id), Secrets.Actor.owner(null)) }
        // One relay made: forge can't even see it.
        c.made(c.relay, "RELAY_ONLY")

        val notMaker = c.share(c.forge, "OWNER_KEY", "scout")
        assertEquals("not_your_secret", notMaker.error(), notMaker.toString())
        assertEquals(emptyList(), c.visible(c.scout))

        // A secret it can't see, or none at all: not found, and the name is not said back.
        for (name in listOf("RELAY_ONLY", "NO_SUCH_KEY")) {
            val hidden = c.share(c.forge, name, "scout")
            assertEquals("not_found", hidden.error(), hidden.toString())
            assertFalse(name in hidden.text(), "the refusal repeated $name")
        }

        // Another team's agent, by name or by id, is not there to find; nor is a made-up one.
        for (who in listOf("carol", c.stranger.id, "nobody")) {
            assertEquals("not_found", c.share(c.forge, "FORGE_KEY", who).error(), "sharing with $who")
        }
        assertEquals("invalid_argument", c.share(c.forge, "FORGE_KEY", "forge").error())

        // Paused by the owner: refused until resumed.
        assertEquals(200, owner(c, "PATCH", "/api/secrets/$mine", """{"paused":true}""").status.value)
        val paused = c.share(c.forge, "FORGE_KEY", "scout")
        assertEquals("conflict", paused.error(), paused.toString())
        assertTrue("paused" in paused.text())
        assertEquals(emptyList(), c.visible(c.scout))
        // Pausing was the owner's change, so once resumed the secret is theirs to share, not forge's.
        assertEquals(200, owner(c, "PATCH", "/api/secrets/$mine", """{"paused":false}""").status.value)
        assertEquals("not_your_secret", c.share(c.forge, "FORGE_KEY", "scout").error())

        // Nothing was shared, so nothing was audited as shared.
        Tenant.with("alpha") { assertTrue(c.app.secrets.audit().none { it.action == "shared" || it.action == "unshared" }) }
    }

    @Test
    fun `the owner keeps an agent's share when changing who may read it, and the agent takes back only its own`() =
        withApp(Database.memory()) { c ->
            val id = c.made(c.forge, "DEPLOY_TOKEN")
            assertEquals("shared", c.share(c.forge, "DEPLOY_TOKEN", "scout").state())

            // The owner adds relay in Settings: scout is still forge's share, relay is the owner's.
            val patched = owner(c, "PATCH", "/api/secrets/$id", """{"agentIds":["${c.forge.id}","${c.scout.id}","${c.relay.id}"]}""")
            assertEquals(200, patched.status.value, patched.bodyAsText())
            val readers = readers(c, "DEPLOY_TOKEN")
            assertEquals(c.forge.id to "forge", readers[c.scout.id])
            assertEquals(null to null, readers[c.relay.id])

            // forge can't take back the owner's share.
            val notMine = c.share(c.forge, "DEPLOY_TOKEN", "relay", share = false)
            assertEquals("not_your_share", notMine.error(), notMine.toString())
            assertEquals(listOf("DEPLOY_TOKEN"), c.visible(c.relay))

            // The owner changed it, so it is the owner's now: forge shares no more, but may take back its own.
            assertEquals("not_your_secret", c.share(c.forge, "DEPLOY_TOKEN", "relay").error())
            assertEquals("unshared", c.share(c.forge, "DEPLOY_TOKEN", "scout", share = false).state())
            assertEquals(emptyList(), c.visible(c.scout))

            // The owner can remove any share.
            val second = c.made(c.forge, "SECOND_KEY")
            assertEquals("shared", c.share(c.forge, "SECOND_KEY", "scout").state())
            assertEquals(200, owner(c, "PATCH", "/api/secrets/$second", """{"agentIds":["${c.forge.id}"]}""").status.value)
            assertEquals(listOf("DEPLOY_TOKEN"), c.visible(c.relay))
            assertFalse("SECOND_KEY" in c.visible(c.scout))
        }

    @Test
    fun `share_secret is listed with the other secrets tools`() {
        val tools = Wire.json.parseToJsonElement(javaClass.getResource("/mcp/tools-list.json")!!.readText()) as JsonArray
        val entry = tools.map { it.jsonObject }.single { it["name"]!!.jsonPrimitive.content == "share_secret" }
        val required = entry["inputSchema"]!!.jsonObject["required"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("name", "agent"), required)
        assertTrue("share_secret" in Discovery.AREAS.getValue("secrets"))
    }
}
