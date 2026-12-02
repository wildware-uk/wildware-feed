package dev.wildware.feed.server.http

import dev.wildware.feed.server.App
import dev.wildware.feed.server.Config
import dev.wildware.feed.server.auth.Passwords
import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.db.Tenant
import dev.wildware.feed.server.domain.Agents
import dev.wildware.feed.server.domain.ChannelAccess
import dev.wildware.feed.server.domain.DomainError
import dev.wildware.feed.server.domain.Mentions
import dev.wildware.feed.server.domain.People
import dev.wildware.feed.server.events.AppEvent
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** User groups (migration 086): who changes them, their names, and what mentioning one does. */
class MemberGroupsTest {
    private val config = Config(
        dataDir = java.nio.file.Files.createTempDirectory("feed-groups").toString(), adminPasswordHash = Passwords.hash("server password"),
        sessionSecret = "s".repeat(32), tokenSecret = "t".repeat(32),
        publicBaseUrl = "http://localhost:5173", maxImageBytes = 5_000_000, maxVideoBytes = 1_000_000, maxFileBytes = 1_000_000, holdSeconds = 1,
        apns = null, port = 0, host = "127.0.0.1", origin = "http://localhost:5173",
        teamDomain = "feed.test",
    )

    /** One team: an owner, an admin (Ada), a member (Sam), and two agents (dev, scout). */
    private class Team(val app: App, val id: String) {
        lateinit var owner: People.Person
        lateinit var ownerKey: String
        lateinit var ada: People.Person
        lateinit var adaKey: String
        lateinit var sam: People.Person
        lateinit var samKey: String
        lateinit var dev: Agents.Agent
        lateinit var devToken: String
        lateinit var scout: Agents.Agent
        lateinit var scoutToken: String

        fun seed() = Tenant.with(id) {
            owner = app.people.createOwner("owner@$id.test", "Owner $id", "password $id $id")
            ownerKey = app.devices.mint("Owner phone", owner.id).second
            ada = join(People.Role.ADMIN, "Ada")
            adaKey = app.devices.mint("Ada phone", ada.id).second
            sam = join(People.Role.MEMBER, "Sam")
            samKey = app.devices.mint("Sam phone", sam.id).second
            app.agents.mint("dev").let { (a, t) -> dev = a; devToken = t }
            app.agents.mint("scout").let { (a, t) -> scout = a; scoutToken = t }
        }

        private fun join(role: People.Role, name: String): People.Person {
            val email = "${name.lowercase()}@$id.test"
            val (_, token) = app.people.invite(owner, role, email)
            return app.people.accept(token, name, email, "password for $name")
        }
    }

    private fun withTeams(block: suspend (App, HttpClient, Team, Team, MutableList<AppEvent>) -> Unit) {
        val app = App(config, Database.memory())
        Tenant.allTeams {
            for (t in listOf("alpha", "bravo")) app.db.update("INSERT INTO teams (id, slug, name, created_at) VALUES (?, ?, ?, 1)", t, t, t)
        }
        val alpha = Team(app, "alpha").apply { seed() }
        val bravo = Team(app, "bravo").apply { seed() }
        val events = mutableListOf<AppEvent>()
        try {
            testApplication {
                application { feed(app) }
                val stop = Tenant.with("alpha") { app.bus.subscribe { synchronized(events) { events += it } } }
                try {
                    block(app, client, alpha, bravo, events)
                } finally {
                    stop()
                }
            }
        } finally {
            app.close()
        }
    }

    private suspend fun HttpClient.call(team: Team, key: String, method: String, path: String, body: String? = null): HttpResponse = request(path) {
        this.method = HttpMethod.parse(method)
        header("Host", "${team.id}.feed.test")
        header("Authorization", "Bearer $key")
        header("Accept", "application/json, text/event-stream")
        if (body != null) {
            header("Content-Type", "application/json")
            setBody(body)
        }
    }

    private suspend fun HttpClient.json(team: Team, key: String, method: String, path: String, body: String? = null, status: Int = 200): JsonObject {
        val r = call(team, key, method, path, body)
        val text = r.bodyAsText()
        assertEquals(status, r.status.value, "$method $path: $text")
        return Wire.json.parseToJsonElement(text).jsonObject
    }

    private suspend fun HttpClient.tool(team: Team, token: String, name: String, args: JsonObject = JsonObject(emptyMap())): JsonObject {
        val text = call(
            team, token, "POST", "/mcp",
            buildJsonObject {
                put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
                put("params", buildJsonObject { put("name", name); put("arguments", args) })
            }.toString(),
        ).bodyAsText()
        return Wire.json.parseToJsonElement(text).jsonObject["result"]!!.jsonObject
    }

    private fun JsonObject.data(): JsonObject = this["structuredContent"]!!.jsonObject
    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

    private fun body(name: String, vararg members: Pair<String, String>) =
        """{"name":"$name","members":[${members.joinToString(",") { """{"kind":"${it.first}","id":"${it.second}"}""" }}]}"""

    private suspend fun HttpClient.make(team: Team, name: String, vararg members: Pair<String, String>): JsonObject =
        json(team, team.ownerKey, "POST", "/api/member-groups", body(name, *members), status = 201)["group"]!!.jsonObject

    private suspend fun HttpClient.groups(team: Team, key: String): List<JsonObject> =
        json(team, key, "GET", "/api/member-groups")["groups"]!!.jsonArray.map { it.jsonObject }

    private fun JsonObject.memberNames() = this["members"]!!.jsonArray.map { it.jsonObject.str("name") }

    @Test
    fun `a group mention is a mention of each member, but never of the agent writing it`() = withTeams { app, client, a, _, _ ->
        client.make(a, "Crew", "agent" to a.dev.id, "agent" to a.scout.id, "person" to a.sam.id)
        Tenant.with(a.id) {
            assertEquals(setOf(a.dev.id, a.scout.id), Mentions.mentionedAgentIds(app.db, "hi @crew", "human").toSet())
            assertEquals(listOf(a.scout.id), Mentions.mentionedAgentIds(app.db, "hi @CREW", "agent:${a.dev.id}"))
            assertEquals(listOf(a.sam.id), Mentions.mentionedPeople(app.db, "hi @crew"))
            assertEquals(emptyList(), Mentions.mentionedAgentIds(app.db, "`@crew` and ```\n@crew\n```", "human"))
            assertEquals(emptyList(), Mentions.mentionedPeople(app.db, "`@crew`"))
            assertEquals(emptyList(), Mentions.mentionedAgentIds(app.db, "@crews", "human"))
        }
    }

    @Test
    fun `a group's name can't be taken, from either side`() = withTeams { app, client, a, b, _ ->
        client.make(a, "crew")
        for (taken in listOf("Crew", "\u0441rew", "d\u0435v", "dev", "sam", "here", "everyone", "owner", "human", "system", "you", "@all", "a\\\"b")) {
            val status = client.call(a, a.ownerKey, "POST", "/api/member-groups", """{"name":"$taken"}""").status.value
            assertTrue(status in listOf(400, 409), "$taken: $status")
        }
        // A rename is checked the same way.
        val other = client.make(a, "other").str("id")
        for (taken in listOf("CREW", "Dev", "SAM", "Here", "system", "\u0441rew")) {
            val status = client.call(a, a.ownerKey, "PATCH", "/api/member-groups/$other", """{"name":"$taken"}""").status.value
            assertTrue(status in listOf(400, 409), "$taken: $status")
        }
        // Another team may use it.
        client.make(b, "crew")
        Tenant.with(a.id) {
            assertFailsWith<DomainError> { app.agents.mint("Crew") }
            assertFailsWith<DomainError> { app.agents.rename(a.dev.id, "CREW") }
        }
        val (_, invite) = Tenant.with(a.id) { app.people.invite(a.owner, People.Role.MEMBER, "crew@alpha.test") }
        val joined = Tenant.with(a.id) { app.people.accept(invite, "Crew", "crew@alpha.test", "password for crew") }
        assertEquals("crew-2", joined.handle)
    }

    @Test
    fun `only owners and admins change groups, and everyone reads them`() = withTeams { _, client, a, b, events ->
        client.json(a, a.samKey, "POST", "/api/member-groups", """{"name":"crew"}""", status = 403)
        // An agent never writes them: not with its token, and there is no tool for it.
        val asAgent = client.call(a, a.devToken, "POST", "/api/member-groups", body("crew", "agent" to a.dev.id)).status.value
        assertTrue(asAgent in listOf(401, 403), "$asAgent")
        val tools = client.call(a, a.devToken, "POST", "/mcp", """{"jsonrpc":"2.0","id":1,"method":"tools/list"}""").bodyAsText()
        assertTrue(Regex("\"[a-z_]*(create|set|add|update|change|delete|remove|join)[a-z_]*_(member_)?groups?\"").find(tools) == null)
        val id = client.json(a, a.adaKey, "POST", "/api/member-groups", body("crew", "agent" to a.dev.id), status = 201)["group"]!!.jsonObject.str("id")!!
        assertTrue(synchronized(events) { events.any { it.type == "member_groups.updated" } })
        client.json(a, a.samKey, "PATCH", "/api/member-groups/$id", """{"name":"mine"}""", status = 403)
        client.json(a, a.samKey, "DELETE", "/api/member-groups/$id", status = 403)
        assertEquals(listOf("dev"), client.groups(a, a.samKey).single().memberNames())
        assertEquals(emptyList(), client.groups(b, b.ownerKey))
        // Another team's member or group is not found.
        client.json(a, a.ownerKey, "PATCH", "/api/member-groups/$id", body("crew", "agent" to b.dev.id), status = 404)
        client.json(b, b.ownerKey, "DELETE", "/api/member-groups/$id", status = 404)

        val changed = client.json(a, a.ownerKey, "PATCH", "/api/member-groups/$id", body("team", "person" to a.ada.id))["group"]!!.jsonObject
        assertEquals("team", changed.str("name"))
        assertEquals(listOf("Ada"), changed.memberNames())
        client.json(a, a.ownerKey, "DELETE", "/api/member-groups/$id")
        assertEquals(emptyList(), client.groups(a, a.ownerKey))
    }

    @Test
    fun `a group reaches, and shows an agent, only those with access to the channel`() = withTeams { app, client, a, _, _ ->
        client.make(a, "crew", "agent" to a.dev.id, "agent" to a.scout.id)
        val secret = client.tool(a, a.devToken, "create_project", buildJsonObject { put("name", "Secret") })
        assertTrue(secret["isError"]?.jsonPrimitive?.content != "true", "$secret")
        Tenant.with(a.id) {
            val channel = app.db.one("SELECT id FROM projects WHERE team_id = :team") { it.getString(1) }!!
            val access = ChannelAccess(app.db, app.clock)
            access.setPrivate("channel", channel, true, a.owner)
            access.setLevel("channel", channel, "agent:${a.dev.id}", ChannelAccess.Level.POST, a.owner)
        }
        client.json(a, a.ownerKey, "POST", "/api/messages", """{"project":"secret","body":"@crew the launch word"}""", status = 201)
        fun JsonObject.seen() = toString().contains("the launch word")
        assertTrue(client.tool(a, a.devToken, "get_messages").seen())
        assertFalse(client.tool(a, a.scoutToken, "get_messages").seen())

        // scout shares no channel with dev: counted, not named.
        val listed = client.tool(a, a.devToken, "list_groups").data()["groups"]!!.jsonArray.single().jsonObject
        assertEquals(listOf("dev"), listed.memberNames())
        assertEquals("2", listed.str("member_count"))
    }

    @Test
    fun `list_groups names the members, and removing one drops them`() = withTeams { app, client, a, _, _ ->
        client.make(a, "crew", "agent" to a.dev.id, "agent" to a.scout.id, "person" to a.sam.id)
        client.tool(a, a.devToken, "create_project", buildJsonObject { put("name", "General") })
        val listed = client.tool(a, a.devToken, "list_groups").data()["groups"]!!.jsonArray.single().jsonObject
        assertEquals("@crew", listed.str("handle"))
        assertEquals(listOf("person", "agent", "agent"), listed["members"]!!.jsonArray.map { it.jsonObject.str("kind") })
        assertEquals(listOf("Sam", "dev", "scout"), listed.memberNames())

        client.json(a, a.ownerKey, "DELETE", "/api/agents/${a.scout.id}")
        client.json(a, a.ownerKey, "DELETE", "/api/people/${a.sam.id}")
        assertEquals(listOf("dev"), client.groups(a, a.ownerKey).single().memberNames())
        val rows = Tenant.with(a.id) { app.db.one("SELECT count(*) FROM member_group_members WHERE team_id = :team") { it.getLong(1) } }
        assertEquals(1L, rows)
    }
}
