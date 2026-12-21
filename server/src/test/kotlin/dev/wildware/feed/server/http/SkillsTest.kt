package dev.wildware.feed.server.http

import java.sql.SQLException
import dev.wildware.feed.server.domain.SkillFile
import dev.wildware.feed.server.db.Dialect
import dev.wildware.feed.server.App
import dev.wildware.feed.server.Config
import dev.wildware.feed.server.auth.Passwords
import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.domain.Agents
import dev.wildware.feed.server.domain.DomainError
import dev.wildware.feed.server.domain.People
import dev.wildware.feed.server.domain.Skills
import dev.wildware.feed.server.domain.skills
import dev.wildware.feed.server.events.AppEvent
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpRequest
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Shared skills (migration 094, spec/18): one library per team, written over MCP, the agent routes
 * and the owner routes; what a skill may hold; who may switch off, restore and delete; the digest
 * the plugins compare; the `skill.updated` event.
 *
 * Runs on SQLite, and on Postgres when PG_TEST_URL names one ([Database.memory]).
 */
class SkillsTest {
    private fun config(dir: String) = Config(
        dataDir = dir, adminPasswordHash = Passwords.hash("owner password"), sessionSecret = "s".repeat(32), tokenSecret = "t".repeat(32),
        publicBaseUrl = "http://127.0.0.1", maxImageBytes = 1_000_000, maxVideoBytes = 1_000_000, maxFileBytes = 1_000_000, holdSeconds = 1,
        apns = null, port = 0, host = "127.0.0.1", origin = "http://127.0.0.1",
    )

    /** The founder, a member (Sam), and two agents: rover, and scout. */
    private class Team(val app: App) {
        val owner: People.Person = app.people.find(People.FOUNDER)!!
        val ownerKey = app.devices.mint("Owner phone").second
        val sam: People.Person
        val samKey: String
        val rover: Agents.Agent
        val roverToken: String
        val scout: Agents.Agent
        val scoutToken: String

        init {
            val (_, token) = app.people.invite(owner, People.Role.MEMBER, "sam@example.test")
            sam = app.people.accept(token, "Sam", "sam@example.test", "password for Sam")
            samKey = app.devices.mint("Sam phone", sam.id).second
            app.agents.mint("rover").let { (a, t) -> rover = a; roverToken = t }
            app.agents.mint("scout").let { (a, t) -> scout = a; scoutToken = t }
        }
    }

    private fun withTeam(block: suspend Team.(HttpClient) -> Unit) {
        val dir = Files.createTempDirectory("skills").toFile()
        val app = App(config(dir.path), Database.memory())
        try {
            testApplication {
                application { feed(app) }
                Team(app).block(client)
            }
        } finally {
            app.close()
            dir.deleteRecursively()
        }
    }

    private suspend fun HttpClient.call(key: String, method: String, path: String, body: String? = null, extra: Pair<String, String>? = null): HttpResponse = request(path) {
        this.method = HttpMethod.parse(method)
        header("Authorization", "Bearer $key")
        header("Accept", "application/json, text/event-stream")
        if (extra != null) header(extra.first, extra.second)
        if (body != null) {
            header("Content-Type", "application/json")
            setBody(body)
        }
    }

    private suspend fun HttpClient.json(key: String, method: String, path: String, body: String? = null, status: Int = 200): JsonObject {
        val r = call(key, method, path, body)
        val text = r.bodyAsText()
        assertEquals(status, r.status.value, "$method $path: $text")
        return Wire.json.parseToJsonElement(text).jsonObject
    }

    private suspend fun HttpClient.tool(token: String, name: String, args: JsonObject): JsonObject {
        val r = call(
            token, "POST", "/mcp",
            buildJsonObject {
                put("jsonrpc", "2.0"); put("id", 1); put("method", "tools/call")
                put("params", buildJsonObject { put("name", name); put("arguments", args) })
            }.toString(),
        )
        return Wire.json.parseToJsonElement(r.bodyAsText()).jsonObject["result"]!!.jsonObject
    }

    private fun JsonObject.error(): String? = this["structuredContent"]?.jsonObject?.get("error")?.jsonPrimitive?.content
    private fun JsonObject.message(): String = this["structuredContent"]?.jsonObject?.get("message")?.jsonPrimitive?.content ?: ""
    private fun JsonObject.data(): JsonObject {
        assertFalse(this["isError"]?.jsonPrimitive?.content == "true", "tool failed: ${this["content"]}")
        return this["structuredContent"]!!.jsonObject
    }

    private fun obj(vararg pairs: Pair<String, Any?>): JsonObject = buildJsonObject {
        for ((k, v) in pairs) put(k, element(v))
    }

    private fun element(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is String -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is Boolean -> JsonPrimitive(v)
        is JsonElement -> v
        is List<*> -> JsonArray(v.map(::element))
        else -> error("no JSON for $v")
    }

    private fun file(path: String, content: String, executable: Boolean = false) = obj("path" to path, "content" to content, "executable" to executable)

    private fun md(name: String, description: String = "Does a thing.", body: String = "# Body\n", extra: String = "") =
        "---\nname: $name\ndescription: \"$description\"\n$extra---\n$body"

    private fun JsonObject.text(key: String) = this[key]!!.jsonPrimitive.content
    private fun JsonObject.number(key: String) = this[key]!!.jsonPrimitive.long
    private fun JsonObject.child(key: String) = this[key]!!.jsonObject
    private fun JsonObject.items(key: String) = this[key]!!.jsonArray.map { it.jsonObject }
    private fun JsonObject.names(key: String = "skills") = items(key).map { it.text("name") }

    private suspend fun Team.create(client: HttpClient, name: String, description: String = "Does a thing.", instructions: String = "# Body\n") =
        client.tool(roverToken, "create_skill", obj("name" to name, "description" to description, "instructions" to instructions)).data()

    private suspend fun Team.put(client: HttpClient, name: String, baseVersion: Int?, files: List<JsonObject>, status: Int) =
        client.json(scoutToken, "PUT", "/api/agent/skills/$name", obj("baseVersion" to baseVersion, "files" to files).toString(), status)

    // ---- MCP ----------------------------------------------------------------------------------------

    @Test
    fun `an agent creates, lists, reads and edits a skill over MCP`() = withTeam { client ->
        val made = client.tool(
            roverToken, "create_skill",
            obj(
                "name" to "deploy-notes", "description" to "Write \"deploy\" notes: what changed.", "instructions" to "# Deploy notes\nStep one.\n",
                "files" to listOf(file("scripts/run.sh", "#!/bin/sh\n", true), file("reference.md", "Long text")), "note" to "first go",
            ),
        ).data()
        assertEquals(1L, made.child("skill").number("version"))

        val listed = client.tool(scoutToken, "list_skills", obj()).data().items("skills").single()
        assertEquals("deploy-notes", listed.text("name"))
        assertEquals("Write \"deploy\" notes: what changed.", listed.text("description"))
        assertEquals("true", listed.text("enabled"))
        assertEquals(3L, listed.number("files"))
        assertEquals("rover", listed.child("updated_by").text("name"))
        assertFalse("instructions" in listed)

        val read = client.tool(scoutToken, "read_skill", obj("name" to "deploy-notes")).data().child("skill")
        assertEquals("---\nname: deploy-notes\ndescription: \"Write \\\"deploy\\\" notes: what changed.\"\n---\n# Deploy notes\nStep one.\n", read.text("content"))
        assertEquals(listOf("reference.md", "scripts/run.sh"), read.items("other_files").map { it.text("path") })
        val one = client.tool(scoutToken, "read_skill", obj("name" to "deploy-notes", "path" to "scripts/run.sh")).data().child("file")
        assertEquals("#!/bin/sh\n", one.text("content"))
        assertEquals("true", one.text("executable"))
        assertEquals("not_found", client.tool(scoutToken, "read_skill", obj("name" to "deploy-notes", "path" to "nope.md")).error())
        assertEquals("not_found", client.tool(scoutToken, "read_skill", obj("name" to "nope")).error())

        val edited = client.tool(
            scoutToken, "edit_skill",
            obj(
                "name" to "deploy-notes", "base_version" to 1, "description" to "Write notes after a deploy.",
                "edits" to listOf(obj("old_str" to "Step one.", "new_str" to "Step one.\nStep two."), obj("path" to "reference.md", "old_str" to "Long", "new_str" to "Short")),
                "delete_files" to listOf("scripts/run.sh"), "files" to listOf(file("more.md", "More")),
            ),
        ).data().child("skill")
        assertEquals(2L, edited.number("version"))
        val now = client.tool(scoutToken, "read_skill", obj("name" to "deploy-notes")).data().child("skill")
        assertContains(now.text("content"), "description: \"Write notes after a deploy.\"")
        assertContains(now.text("content"), "Step two.")
        assertEquals(listOf("more.md", "reference.md"), now.items("other_files").map { it.text("path") })
        assertEquals("Short text", client.tool(scoutToken, "read_skill", obj("name" to "deploy-notes", "path" to "reference.md")).data().child("file").text("content"))

        // New instructions replace the body and keep the frontmatter.
        client.tool(scoutToken, "edit_skill", obj("name" to "deploy-notes", "base_version" to 2, "instructions" to "New body\n")).data()
        val after = client.tool(scoutToken, "read_skill", obj("name" to "deploy-notes")).data().child("skill").text("content")
        assertEquals("---\nname: deploy-notes\ndescription: \"Write notes after a deploy.\"\n---\nNew body\n", after)
        // The same text again is no new version.
        assertEquals(3L, client.tool(scoutToken, "edit_skill", obj("name" to "deploy-notes", "base_version" to 3, "instructions" to "New body\n")).data().child("skill").number("version"))

        val stale = client.tool(roverToken, "edit_skill", obj("name" to "deploy-notes", "base_version" to 1, "instructions" to "rover's"))
        assertEquals("conflict", stale.error())
        assertContains(stale.message(), "version 3")
        assertContains(stale.message(), "scout")
        // Edits are all or none.
        val bad = client.tool(
            roverToken, "edit_skill",
            obj("name" to "deploy-notes", "base_version" to 3, "edits" to listOf(obj("old_str" to "New", "new_str" to "Old"), obj("old_str" to "missing", "new_str" to "x"))),
        )
        assertEquals("invalid_argument", bad.error())
        assertEquals(3L, client.tool(roverToken, "read_skill", obj("name" to "deploy-notes")).data().child("skill").number("version"))

        assertEquals(listOf("deploy-notes"), client.tool(roverToken, "list_skills", obj("query" to "DEPLOY")).data().names())
        assertEquals(emptyList(), client.tool(roverToken, "list_skills", obj("query" to "zebra")).data().names())
        assertEquals("conflict", client.tool(roverToken, "create_skill", obj("name" to "deploy-notes", "description" to "x", "instructions" to "y")).error())
    }

    @Test
    fun `editing a description keeps the other frontmatter fields`() = withTeam { client ->
        val front = "---\n# kept comment\nname: tidy\ndescription: >-\n  Tidy up\n  the repo.\nlicense: 'MIT'\ncompatibility: |-\n  any shell\nmetadata:\n  owner: \"ops\"\n---\nBody\n"
        put(client, "tidy", null, listOf(file("SKILL.md", front)), 201)
        assertEquals("Tidy up the repo.", client.tool(roverToken, "list_skills", obj()).data().items("skills").single().text("description"))
        client.tool(roverToken, "edit_skill", obj("name" to "tidy", "base_version" to 1, "description" to "Tidy it.")).data()
        val content = client.tool(roverToken, "read_skill", obj("name" to "tidy")).data().child("skill").text("content")
        assertEquals("---\n# kept comment\nname: tidy\ndescription: \"Tidy it.\"\nlicense: 'MIT'\ncompatibility: |-\n  any shell\nmetadata:\n  owner: \"ops\"\n---\nBody\n", content)
    }

    // ---- the agent routes ---------------------------------------------------------------------------

    @Test
    fun `the plugin lists with an ETag, fetches, and saves a whole folder`() = withTeam { client ->
        val created = put(client, "one", null, listOf(file("SKILL.md", md("one")), file("run.sh", "#!/bin/sh\n", true)), 201)
        assertEquals(1L, created.number("version"))
        val first = client.call(roverToken, "GET", "/api/agent/skills")
        val tag = first.headers["ETag"]!!
        val list = Wire.json.parseToJsonElement(first.bodyAsText()).jsonObject
        assertTrue(Regex("home-[0-9a-f]{32}").matches(list.text("team")), list.text("team"))
        val row = list.items("skills").single()
        assertEquals(setOf("name", "description", "version", "digest"), row.keys)
        assertEquals(created.text("digest"), row.text("digest"))
        val unchanged = client.call(roverToken, "GET", "/api/agent/skills", extra = "If-None-Match" to tag)
        assertEquals(304, unchanged.status.value)
        assertEquals("", unchanged.bodyAsText())

        val one = client.json(roverToken, "GET", "/api/agent/skills/one")
        assertEquals(setOf("name", "description", "version", "digest", "files"), one.keys)
        assertEquals(listOf("SKILL.md", "run.sh"), one.items("files").map { it.text("path") })
        assertEquals(listOf("false", "true"), one.items("files").map { it.text("executable") })

        val saved = put(client, "one", 1, listOf(file("SKILL.md", md("one", "Better."))), 200)
        assertEquals(2L, saved.number("version"))
        assertNotEquals(created.text("digest"), saved.text("digest"))
        assertEquals(listOf("SKILL.md"), client.json(roverToken, "GET", "/api/agent/skills/one").items("files").map { it.text("path") }, "the whole folder is replaced")
        assertEquals(200, client.call(roverToken, "GET", "/api/agent/skills", extra = "If-None-Match" to tag).status.value)

        val stale = put(client, "one", 1, listOf(file("SKILL.md", md("one", "Mine."))), 409)
        assertEquals("conflict", stale.text("error"))
        assertEquals(2L, stale.number("version"))
        assertEquals(2L, put(client, "one", null, listOf(file("SKILL.md", md("one"))), 409).number("version"), "null means new, and it isn't")
        put(client, "ghost", 1, listOf(file("SKILL.md", md("ghost"))), 404)
        client.json(roverToken, "GET", "/api/agent/skills/ghost", status = 404)
        assertEquals(401, client.call("nonsense", "GET", "/api/agent/skills").status.value)
    }

    @Test
    fun `the digest is the one in spec 18`() = withTeam { client ->
        val saved = put(
            client, "deploy-notes", null,
            listOf(
                file("scripts/run.sh", "#!/bin/sh\necho café\n", true),
                file("SKILL.md", "---\nname: deploy-notes\ndescription: \"Write deploy notes. Use after a release.\"\n---\n# Deploy notes\nList what changed.\n"),
            ),
            201,
        )
        assertEquals("0506385457f6bed3f70176b8d42d1e7b51f0e2728e387a4d88fbb4d6d633c472", saved.text("digest"))
    }

    // ---- the owner routes ---------------------------------------------------------------------------

    @Test
    fun `a person creates, saves, reads old versions, restores, switches off and deletes`() = withTeam { client ->
        val events = mutableListOf<AppEvent>()
        val stop = app.bus.subscribe { events += it }
        val made = client.json(
            samKey, "POST", "/api/skills",
            obj("name" to "triage", "description" to "Sort bugs.", "instructions" to "One\n", "files" to listOf(file("a.md", "A"))).toString(), 201,
        ).child("skill")
        assertEquals(
            setOf("id", "name", "description", "version", "enabled", "fileCount", "createdBy", "updatedBy", "createdAt", "updatedAt", "canManage", "instructions", "files"),
            made.keys,
        )
        assertEquals("One\n", made.text("instructions"))
        assertEquals(listOf("SKILL.md", "a.md"), made.items("files").map { it.text("path") })
        assertEquals("Sam", made.child("createdBy").text("name"))
        assertEquals("person", made.child("createdBy").text("kind"))
        assertEquals("true", made.text("canManage"), "the author may manage it")

        create(client, "alpha")
        val listed = client.json(samKey, "GET", "/api/skills")
        assertEquals(listOf("alpha", "triage"), listed.names())
        assertFalse("instructions" in listed.items("skills").first())
        assertEquals(listOf("false", "true"), listed.items("skills").map { it.text("canManage") })
        assertEquals(listOf("true", "true"), client.json(ownerKey, "GET", "/api/skills").items("skills").map { it.text("canManage") })
        assertEquals(listOf("triage"), client.json(ownerKey, "GET", "/api/skills?q=bugs").names())

        val saved = client.json(samKey, "PUT", "/api/skills/triage", obj("baseVersion" to 1, "instructions" to "Two\n", "files" to listOf(file("b.md", "B")), "deleteFiles" to listOf("a.md"), "note" to "moved").toString()).child("skill")
        assertEquals(2L, saved.number("version"))
        assertEquals(listOf("SKILL.md", "b.md"), saved.items("files").map { it.text("path") })
        val stale = client.json(ownerKey, "PUT", "/api/skills/triage", obj("baseVersion" to 1, "instructions" to "Mine").toString(), 409)
        assertEquals("conflict", stale.text("error"))
        assertEquals(1L, stale.number("baseVersion"))
        assertEquals("Two\n", stale.child("skill").text("instructions"))

        val versions = client.json(ownerKey, "GET", "/api/skills/triage/versions")
        assertEquals(50L, versions.number("kept"))
        assertEquals(listOf(2L, 1L), versions.items("versions").map { it.number("version") })
        assertEquals("moved", versions.items("versions").first().text("note"))
        assertEquals("Sam", versions.items("versions").first().child("savedBy").text("name"))
        val old = client.json(ownerKey, "GET", "/api/skills/triage/versions/1").child("version")
        assertEquals("One\n", old.text("instructions"))
        assertEquals(2L, old.number("fileCount"))

        client.json(samKey, "POST", "/api/skills/triage/restore", """{"version":1,"baseVersion":1}""", 409)
        val restored = client.json(samKey, "POST", "/api/skills/triage/restore", """{"version":1,"baseVersion":2}""").child("skill")
        assertEquals(3L, restored.number("version"))
        assertEquals("One\n", restored.text("instructions"))
        assertEquals(1L, client.json(ownerKey, "GET", "/api/skills/triage/versions").items("versions").first().number("restoredFrom"))

        val off = client.json(ownerKey, "POST", "/api/skills/triage/enabled", """{"enabled":false}""").child("skill")
        assertEquals("false", off.text("enabled"))
        assertEquals(3L, off.number("version"), "switching changes no version")
        assertEquals(listOf("alpha"), client.json(roverToken, "GET", "/api/agent/skills").names(), "agents don't get switched-off ones")
        client.json(roverToken, "GET", "/api/agent/skills/triage", status = 404)
        assertEquals(listOf("alpha", "triage"), client.json(ownerKey, "GET", "/api/skills").names())
        client.json(ownerKey, "POST", "/api/skills/triage/enabled", """{"enabled":true}""")
        assertEquals(listOf("alpha", "triage"), client.json(roverToken, "GET", "/api/agent/skills").names())

        val gone = client.json(samKey, "DELETE", "/api/skills/triage").child("skill")
        assertEquals(setOf("id", "name", "deleted"), gone.keys)
        client.json(ownerKey, "GET", "/api/skills/triage", status = 404)
        client.json(ownerKey, "GET", "/api/skills/triage/versions", status = 404)
        assertEquals(listOf("alpha"), client.json(roverToken, "GET", "/api/agent/skills").names())
        assertEquals(0, app.db.one("SELECT count(*) FROM skill_versions WHERE team_id = :team AND skill_id = ?", made.text("id")) { it.getInt(1) })
        // The name is free again, and its version numbers carry on.
        assertEquals(4L, create(client, "triage").child("skill").number("version"))
        stop()
        val changes = events.filter { it.type == "skill.updated" && it.payload.text("name") == "triage" }.map { it.payload.text("change") }
        assertEquals(listOf("created", "edited", "restored", "disabled", "enabled", "deleted", "created"), changes)
        assertEquals(setOf("name", "version", "change"), events.first { it.type == "skill.updated" }.payload.keys)
    }

    @Test
    fun `only the owner, an admin or the author may switch off, restore or delete`() = withTeam { client ->
        create(client, "agents-own")
        for ((method, path, body) in listOf(
            Triple("POST", "/api/skills/agents-own/enabled", """{"enabled":false}"""),
            Triple("POST", "/api/skills/agents-own/restore", """{"version":1,"baseVersion":1}"""),
            Triple("DELETE", "/api/skills/agents-own", null),
        )) {
            assertEquals("forbidden", client.json(samKey, method, path, body, 403).text("error"))
        }
        // Anyone may edit.
        client.json(samKey, "PUT", "/api/skills/agents-own", """{"baseVersion":1,"description":"Sam's words."}""")
        val (_, invite) = app.people.invite(owner, People.Role.ADMIN, "ada@example.test")
        val ada = app.people.accept(invite, "Ada", "ada@example.test", "password for Ada")
        val adaKey = app.devices.mint("Ada phone", ada.id).second
        client.json(adaKey, "DELETE", "/api/skills/agents-own")
    }

    // ---- rules --------------------------------------------------------------------------------------

    private suspend fun Team.refused(client: HttpClient, name: String, files: List<JsonObject>, vararg says: String) {
        val answer = put(client, name, null, files, 400)
        assertEquals("invalid_argument", answer.text("error"))
        for (word in says) assertContains(answer.text("message"), word)
    }

    @Test
    fun `names are lowercase words, never synced or Claude's own`() = withTeam { client ->
        for (bad in listOf("Upper", "two--dashes", "-lead", "trail-", "a_b", "a.b", "a".repeat(65), "synced", "anthropic", "anthropic-tools", "claude", "claude-helper", "claudette")) {
            val answer = client.tool(roverToken, "create_skill", obj("name" to bad, "description" to "d", "instructions" to "i"))
            assertEquals("invalid_argument", answer.error(), bad)
            assertContains(answer.message(), "name")
        }
        create(client, "a".repeat(64))
        create(client, "123")
        assertContains(client.json(roverToken, "GET", "/api/agent/skills/123").items("files").single().text("content"), "name: \"123\"")
    }

    @Test
    fun `a description is one plain line`() = withTeam { client ->
        for (bad in listOf("", "   ", "a".repeat(1025), "two\nlines", "a <tag>", "x > y", "sep\u2028arator")) {
            val answer = client.tool(roverToken, "create_skill", obj("name" to "d", "description" to bad, "instructions" to "i"))
            assertEquals("invalid_argument", answer.error(), bad)
            assertContains(answer.message(), "description")
        }
        create(client, "d", "a".repeat(1024))
    }

    @Test
    fun `paths stay inside the skill's folder`() = withTeam { client ->
        val skill = file("SKILL.md", md("p"))
        for (bad in listOf("../up.md", "a/../b.md", "/abs.md", "./a.md", ".env", "a/.hidden/b", "a\\b.md", "a//b", "a/", "sp ace.md", "é.md", "nul\u0000.md", "a".repeat(201))) {
            refused(client, "p", listOf(skill, file(bad, "x")), "path")
        }
        refused(client, "p", listOf(skill, file("Read.md", "x"), file("read.md", "y")), "read.md")
        refused(client, "p", listOf(skill, file("skill.md", "y")), "skill.md")
        refused(client, "p", listOf(skill, file("a", "x"), file("A/b", "y")), "folder")
        refused(client, "p", listOf(file("other.md", "x")), "SKILL.md")
        refused(client, "p", listOf(file("sub/SKILL.md", md("p"))), "SKILL.md")
    }

    @Test
    fun `Windows' own files are refused by name, in any case and any folder`() = withTeam { client ->
        val skill = file("SKILL.md", md("w"))
        for (bad in listOf("desktop.ini", "a/Desktop.INI", "Thumbs.db", "a/b/THUMBS.DB", "__pycache__/x.pyc", "a/__PyCache__/b.md", "a/__pycache__")) {
            refused(client, "w", listOf(skill, file(bad, "x")), bad)
        }
        put(client, "w", null, listOf(skill, file("thumbs.db.md", "x")), 201)
    }

    @Test
    fun `a home team's id is made once, kept across restarts, and differs between installs`() {
        fun teamOf(database: Database, dir: String): String {
            val app = App(config(dir), database)
            var id = ""
            try {
                testApplication {
                    application { feed(app) }
                    val token = app.agents.mint("agent-${System.nanoTime()}").second
                    id = client.json(token, "GET", "/api/agent/skills").text("team")
                }
            } finally {
                app.close()
            }
            return id
        }
        val one = Files.createTempDirectory("skills").toFile()
        val two = Files.createTempDirectory("skills").toFile()
        try {
            val first = teamOf(Database.open(one.path), one.path)
            assertEquals(first, teamOf(Database.open(one.path), one.path), "the same after a restart")
            assertNotEquals(first, teamOf(Database.open(two.path), two.path))
        } finally {
            one.deleteRecursively()
            two.deleteRecursively()
        }
    }

    @Test
    fun `the plugin's routes have their own allowance, apart from MCP's`() = withTeam { client ->
        put(client, "one", null, listOf(file("SKILL.md", md("one"))), 201)
        // A first sync: several sessions of one agent, each fetching a full library.
        repeat(600) { assertEquals(200, client.call(roverToken, "GET", "/api/agent/skills").status.value) }
        repeat(600) { assertEquals(200, client.call(roverToken, "GET", "/api/agent/skills/one").status.value) }
        val limited = client.call(roverToken, "GET", "/api/agent/skills/one")
        assertEquals(429, limited.status.value)
        assertTrue(limited.headers["Retry-After"]!!.toInt() >= 1)
        assertEquals(429, client.call(roverToken, "GET", "/api/agent/skills").status.value)
        client.tool(roverToken, "list_skills", obj()).data()
        assertEquals(200, client.call(scoutToken, "GET", "/api/agent/skills").status.value, "counted per agent")

        // Writes: the usual 120 a minute, counted apart from reads. Scout has made one already.
        put(client, "two", null, listOf(file("SKILL.md", md("two"))), 201)
        repeat(118) { client.call(scoutToken, "PUT", "/api/agent/skills/one", "{}") }
        val write = client.call(scoutToken, "PUT", "/api/agent/skills/one", "{}")
        assertEquals(429, write.status.value)
        assertTrue(write.headers["Retry-After"]!!.toInt() >= 1)
        client.tool(scoutToken, "list_skills", obj()).data()
    }

    @Test
    fun `a skill carries no settings for Codex`() = withTeam { client ->
        val skill = file("SKILL.md", md("c"))
        for (bad in listOf("agents/openai.yaml", "Agents/notes.md", "AGENTS/a/b.md")) {
            refused(client, "c", listOf(skill, file(bad, "x")), bad, "agents")
        }
        put(client, "c", null, listOf(skill, file("agents.md", "x"), file("docs/agents/a.md", "x")), 201)
    }

    @Test
    fun `only the top file may be called SKILL md`() = withTeam { client ->
        val skill = file("SKILL.md", md("nest"))
        for (bad in listOf("sub/SKILL.md", "a/b/skill.md", "a/Skill.MD")) {
            refused(client, "nest", listOf(skill, file(bad, md("other"))), bad, "SKILL.md")
        }
        put(client, "nest", null, listOf(skill, file("sub/MY-SKILL.md", "x"), file("SKILL.md.bak", "x")), 201)
    }

    @Test
    fun `three hyphens never stand inside the frontmatter or a description`() = withTeam { client ->
        for (front in listOf(
            "name: h\ndescription: before --- after\n",
            "name: h\ndescription: d\n# a --- comment\n",
            "name: h\ndescription: d\nlicense: |\n  one\n  ---two\n",
            "name: h\ndescription: d\nmetadata:\n  a: \"x---y\"\n",
        )) {
            refused(client, "h", listOf(file("SKILL.md", "---\n$front---\nBody\n")), "---", "frontmatter")
        }
        val answer = client.tool(roverToken, "create_skill", obj("name" to "h", "description" to "before --- after", "instructions" to "x"))
        assertContains(answer.message(), "description can't contain ---")
        put(client, "h", null, listOf(file("SKILL.md", md("h", "a -- b", "Body --- is fine here\n\n---\n"))), 201)
    }

    @Test
    fun `only blanks may follow the marker lines`() = withTeam { client ->
        for (odd in listOf("\u000B", "\u000C", "\u00A0", "\u2003", "x")) {
            refused(client, "m", listOf(file("SKILL.md", "---\nname: m\ndescription: d\n---$odd\nBody\n")), "---")
            refused(client, "m", listOf(file("SKILL.md", "---$odd\nname: m\ndescription: d\n---\nBody\n")), "frontmatter")
        }
        // More than one carriage return is still only blanks, on either marker.
        put(client, "cr", null, listOf(file("SKILL.md", "---\r\r\nname: cr\ndescription: d\n---\r\r\nBody\n")), 201)
        put(client, "m", null, listOf(file("SKILL.md", "--- \t\r\nname: m\r\ndescription: d\r\n--- \t\r\nBody\n")), 201)
    }

    @Test
    fun `name and description are written as the plugins read them`() = withTeam { client ->
        fun skill(front: String) = listOf(file("SKILL.md", "---\n$front---\nBody\n"))
        refused(client, "p", skill("name: >-\n  p\ndescription: d\n"), "name", "one line")
        refused(client, "p", skill("name: |-\n  p\ndescription: d\n"), "name", "one line")
        refused(client, "p", skill("name: \"p\" # c\ndescription: d\n"), "name", "comment")
        refused(client, "p", skill("name: p\ndescription: \"d\" # a <tag>\n"), "description", "comment")
        put(client, "p", null, skill("name: 'p'\ndescription: >-\n  Does a\n  thing.\nlicense: \"MIT\" # fine\n"), 201)
    }

    @Test
    fun `two first requests at once get one and the same id for the home team`() = withTeam {
        repeat(20) {
            app.db.update("DELETE FROM server_settings WHERE team_id = :team AND key = ?", "skills_library_id")
            val gate = CountDownLatch(1)
            val got = ConcurrentHashMap.newKeySet<String>()
            val failed = ConcurrentLinkedQueue<Throwable>()
            val threads = (1..8).map {
                thread {
                    gate.await()
                    runCatching { got.add(app.skills.libraryId()) }.onFailure { failed.add(it) }
                }
            }
            gate.countDown()
            threads.forEach { it.join() }
            assertEquals(emptyList(), failed.toList())
            assertEquals(1, got.size, "$got")
        }
    }

    @Test
    fun `only spaces and tabs are blanks at the ends of a value or alone on a line`() = withTeam { client ->
        fun skill(front: String) = listOf(file("SKILL.md", "---\n$front---\nBody\n"))
        for (odd in listOf('\u00a0', '\u3000', '\u2003', '\ufeff')) {
            refused(client, "p", skill("name: p$odd\ndescription: d\n"), "line 2", "blank")
            refused(client, "p", skill("name: p\ndescription: ${odd}d\n"), "line 3", "blank")
            refused(client, "p", skill("name: p\ndescription: \"d$odd\"\n"), "line 3", "blank")
            refused(client, "p", skill("name: p\ndescription: d\n$odd\n"), "line 4", "blank")
            refused(client, "p", skill("name: p\ndescription: >-\n  d$odd\n"), "line", "blank")
            refused(client, "p", skill("name: p\ndescription: d\nlicense: \"M\"$odd\n"), "line 4", "blank")
            refused(client, "p", skill("name: p\ndescription: d\nmetadata:\n  a: b$odd\n"), "line 5", "blank")
        }
        // Ordinary blanks around the odd one don't hide it, in quotes or in a block.
        for (front in listOf("description: \" \u00a0d\"", "description: \"d\u00a0 \"", "description: |\n  d\u00a0 ", "description: >-\n  d\u3000\t", "description: |\n  \t\u00a0d")) {
            refused(client, "p", skill("name: p\n$front\n"), "blank")
        }
        refused(client, "p", skill("name: p\ndescription: d\nmetadata:\n  a: \"b\u00a0 \"\n"), "line 5", "blank")
        refused(client, "p", skill("name: p\ndescription: d\nlicense: \"M\"\u00a0# c\n"), "line 4")
        put(client, "p", null, skill("name: p \t\r\ndescription: a\u00a0b\u3000c\t \r\n \t\r\n"), 201)
    }

    @Test
    fun `a skill made and deleted by another server meanwhile doesn't leave an old version number`() = withTeam {
        // As a second process on the same database would, between reading the last version and saving.
        app.sql(
            "INSERT INTO skills (team_id, id, name, description, version, enabled, digest, file_count, created_by, created_at, updated_by, updated_at, deleted_at) " +
                "VALUES ('home', 'other', NEW.name, '', 5, 1, '', 1, 'x', 1, 'x', 1, 2)",
            "AFTER",
        )
        val conflict = assertFailsWith<DomainError> { app.skills.createFolder("race", listOf(SkillFile("SKILL.md", md("race"))), null, "rover") }
        assertEquals(409, conflict.status)
        assertEquals(null, app.skills.find("race"))
    }

    @Test
    fun `two creates at once are a conflict, and other database errors stay errors`() = withTeam {
        val files = listOf(SkillFile("SKILL.md", md("race")))
        app.sql(
            "INSERT INTO skills (team_id, id, name, description, version, enabled, digest, file_count, created_by, created_at, updated_by, updated_at) " +
                "VALUES ('home', 'other', NEW.name, '', 1, 1, '', 1, 'x', 1, 'x', 1)",
            "BEFORE",
        )
        val conflict = assertFailsWith<DomainError> { app.skills.createFolder("race", files, null, "rover") }
        assertEquals(409, conflict.status)
        app.sql("INSERT INTO no_such_table VALUES (1)", "BEFORE", name = "broken")
        assertFailsWith<SQLException> { app.skills.createFolder("other-name", listOf(SkillFile("SKILL.md", md("other-name"))), null, "rover") }
    }

    /** Run [statement] [at] each new skill, inside the same transaction. */
    private fun App.sql(statement: String, at: String, name: String = "meanwhile") = db.withConnection { c ->
        c.createStatement().use { st ->
            if (name == "broken") st.execute("DROP TRIGGER meanwhile" + if (db.dialect == Dialect.SQLITE) "" else " ON skills")
            val guard = "NEW.id <> 'other'"
            if (db.dialect == Dialect.SQLITE) {
                st.execute("CREATE TRIGGER $name $at INSERT ON skills WHEN $guard BEGIN $statement; END")
            } else {
                st.execute("CREATE FUNCTION $name() RETURNS trigger LANGUAGE plpgsql AS \$\$ BEGIN $statement; RETURN NEW; END \$\$")
                st.execute("CREATE TRIGGER $name $at INSERT ON skills FOR EACH ROW WHEN ($guard) EXECUTE FUNCTION $name()")
            }
        }
    }

    @Test
    fun `a remade name carries on its versions, so an old base can't overwrite it`() = withTeam { client ->
        put(client, "again", null, listOf(file("SKILL.md", md("again"))), 201)
        client.json(ownerKey, "DELETE", "/api/skills/again")
        val remade = put(client, "again", null, listOf(file("SKILL.md", md("again", "New text."))), 201)
        assertEquals(2L, remade.number("version"))
        assertEquals(2L, put(client, "again", 1, listOf(file("SKILL.md", md("again", "Old."))), 409).number("version"))
        client.json(ownerKey, "DELETE", "/api/skills/again")
        assertEquals(3L, create(client, "again").child("skill").number("version"))
        assertEquals(1L, create(client, "fresh").child("skill").number("version"))
    }

    @Test
    fun `switching off, restoring and deleting act only on the skill whose rights were checked`() = withTeam { client ->
        create(client, "mine")
        val checked = app.skills.get("mine")
        app.skills.delete(checked)
        create(client, "mine", instructions = "Someone else's.\n")
        val remade = app.skills.get("mine")
        val events = mutableListOf<AppEvent>()
        val stop = app.bus.subscribe { events.add(it) }
        for (act in listOf<() -> Any>(
            { app.skills.setEnabled(checked, false) },
            { app.skills.delete(checked) },
            { app.skills.restore(checked, 1, remade.version, "member:${owner.id}") },
        )) {
            assertEquals("not_found", assertFailsWith<DomainError> { act() }.code)
        }
        stop()
        assertEquals(remade, app.skills.get("mine"))
        assertEquals(1, app.skills.versions(remade).size)
        assertEquals(emptyList(), events.filter { it.type == "skill.updated" })
    }

    @Test
    fun `files are text, few and small`() = withTeam { client ->
        val skill = file("SKILL.md", md("s"))
        refused(client, "s", listOf(skill, file("bin.dat", "a\u0000b")), "bin.dat", "text")
        refused(client, "s", listOf(skill) + (1..50).map { file("f$it.md", "x") }, "50 files")
        refused(client, "s", listOf(skill, file("big.md", "é".repeat(262_144))), "512 KB")
        put(client, "s", null, listOf(skill) + (1..49).map { file("f$it.md", "x") }, 201)
    }

    @Test
    fun `frontmatter holds only the allowed fields, read strictly`() = withTeam { client ->
        fun skill(front: String) = listOf(file("SKILL.md", "---\n$front---\nBody\n"))
        for (field in listOf("allowed-tools", "hooks", "model", "context", "disable-model-invocation")) {
            refused(client, "f", skill("name: f\ndescription: d\n$field: x\n"), field)
        }
        refused(client, "f", listOf(file("SKILL.md", "no frontmatter\n")), "frontmatter")
        refused(client, "f", listOf(file("SKILL.md", "---\nname: f\ndescription: d\n")), "---")
        refused(client, "f", skill("description: d\n"), "name")
        refused(client, "f", skill("name: f\n"), "description")
        refused(client, "f", skill("name: other\ndescription: d\n"), "name", "other")
        refused(client, "f", skill("name: f\ndescription: d\ndescription: e\n"), "twice")
        refused(client, "f", skill("name: f\ndescription: a: b\n"), "description", "quote")
        refused(client, "f", skill("name: f\ndescription: d # note\n"), "description", "quote")
        refused(client, "f", skill("name: f\ndescription: [a]\n"), "description")
        refused(client, "f", skill("name: f\ndescription: true\n"), "description", "quote")
        refused(client, "f", skill("name: f\ndescription: \"open\n"), "description")
        refused(client, "f", skill("name: f\ndescription: first\n  second\n"), "line 3")
        refused(client, "f", skill("name: f\ndescription: d\nlicense:\n  - a\n"), "license")
        refused(client, "f", skill("name: f\ndescription: d\nmetadata:\n  a:\n    b: c\n"), "metadata")
        refused(client, "f", skill("name: f\ndescription: d\nmetadata: flat\n"), "metadata")
        refused(client, "f", skill("name: f\ndescription: |\n  one\n  two\n"), "description")
        refused(client, "f", skill("name: f\ndescription: &a d\n"), "description")
        refused(client, "f", skill("name: f\ndescription: d\r hooks: x\n"), "frontmatter")
        // Allowed: every field, CRLF line ends.
        put(client, "f", null, listOf(file("SKILL.md", "---\r\nname: 'f'\r\ndescription: It''s \r\nlicense: MIT\r\ncompatibility: any\r\nmetadata:\r\n  k: v\r\n---\r\nBody\r\n")), 201)
    }

    @Test
    fun `nothing may run when a skill loads`() = withTeam { client ->
        val skill = file("SKILL.md", md("r"))
        refused(client, "r", listOf(file("SKILL.md", md("r", body = "Now: !`rm -rf x`\n"))), "SKILL.md", "!`")
        refused(client, "r", listOf(file("SKILL.md", md("r", body = "!`id`\n"))), "!`")
        refused(client, "r", listOf(skill, file("a.md", "```!\nls\n```\n")), "a.md", "```!")
        refused(client, "r", listOf(skill, file("a.md", "  ~~~ !\nls\n~~~\n")), "a.md")
        refused(client, "r", listOf(file("SKILL.md", md("r", description = "Run !`id` now"))), "!`")
        put(client, "r", null, listOf(file("SKILL.md", md("r", body = "Write `!` to negate, or `a != b`.\n```sh\n! grep x\n```\n"))), 201)
    }

    @Test
    fun `a team keeps 200 skills and the newest 50 versions of each`() = withTeam { client ->
        val skills = app.skills
        repeat(Skills.MAX_SKILLS) { skills.create("s$it", "d", "body", emptyList(), null, "agent:${rover.id}") }
        val full = client.tool(roverToken, "create_skill", obj("name" to "one-more", "description" to "d", "instructions" to "i"))
        assertEquals("invalid_argument", full.error())
        assertContains(full.message(), "200")
        for (v in 1..60) client.tool(roverToken, "edit_skill", obj("name" to "s0", "base_version" to v, "instructions" to "v$v")).data()
        val versions = client.json(ownerKey, "GET", "/api/skills/s0/versions").items("versions")
        assertEquals((61L downTo 12L).toList(), versions.map { it.number("version") })
        client.json(ownerKey, "GET", "/api/skills/s0/versions/11", status = 404)
        client.json(ownerKey, "DELETE", "/api/skills/s0")
        create(client, "one-more")
    }

    @Test
    fun `two saves at once - one wins, the other gets the conflict, and a name is taken once`() = withTeam { client ->
        val skills = app.skills
        fun race(times: Int, block: (Int) -> Unit): List<Throwable?> {
            val gate = java.util.concurrent.CyclicBarrier(times)
            val results = arrayOfNulls<Throwable>(times)
            (0 until times).map { i -> kotlin.concurrent.thread { gate.await(); results[i] = runCatching { block(i) }.exceptionOrNull() } }.forEach { it.join() }
            return results.toList()
        }
        val made = race(8) { skills.create("same", "d", "body $it", emptyList(), null, "agent:${rover.id}") }
        assertEquals(1, made.count { it == null })
        assertTrue(made.filterNotNull().all { it is DomainError && it.code == "conflict" }, "$made")
        val saved = race(8) { skills.edit("same", 1, Skills.Change(instructions = "text $it"), "agent:${rover.id}") }
        assertEquals(1, saved.count { it == null })
        assertTrue(saved.filterNotNull().all { it is DomainError && it.code == "conflict" }, "$saved")
    }

    // ---- the event ----------------------------------------------------------------------------------

    /** The frames of a stream as they arrive: event name and data. A real server: the test client can't stream. */
    private class Frames(lines: Iterator<String>) {
        private val frames = LinkedBlockingQueue<Pair<String, String>>()

        init {
            Thread {
                var event = ""
                var data = ""
                runCatching {
                    while (lines.hasNext()) {
                        val line = lines.next()
                        when {
                            line.startsWith("event: ") -> event = line.removePrefix("event: ")
                            line.startsWith("data: ") -> data = line.removePrefix("data: ")
                            line.isEmpty() -> {
                                if (data.isNotEmpty()) frames += event to data
                                event = ""
                                data = ""
                            }
                        }
                    }
                }
            }.apply { isDaemon = true }.start()
        }

        fun next(): Pair<String, String> = frames.poll(10, TimeUnit.SECONDS) ?: error("no frame")
    }

    private fun open(server: FeedServer, path: String, token: String): Frames = Frames(
        java.net.http.HttpClient.newHttpClient().sendAsync(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:${server.port}$path")).header("Authorization", "Bearer $token").build(),
            java.net.http.HttpResponse.BodyHandlers.ofLines(),
        ).get(5, TimeUnit.SECONDS).also { assertEquals(200, it.statusCode()) }.body().iterator(),
    ).also { Thread.sleep(300) }

    @Test
    fun `every agent's stream hears skill updated, which counts as nothing`() = withTeam { client ->
        val server = FeedServer(app).start()
        try {
            for (token in listOf(roverToken, scoutToken)) {
                val stream = open(server, "/api/agent/stream", token)
                assertEquals("work", stream.next().first)
                val name = "heard-" + token.takeLast(6).lowercase().filter { it.isLetterOrDigit() }
                create(client, name)
                val (event, data) = stream.next()
                assertEquals("skill.updated", event, "the next frame: no work or message frame comes first")
                val body = Wire.json.parseToJsonElement(data).jsonObject
                assertEquals(name, body.text("name"))
                assertEquals(1L, body.number("version"))
                assertEquals("created", body.text("change"))
            }
            val unread = client.tool(scoutToken, "get_messages", obj()).data()
            assertEquals(0, unread["messages"]!!.jsonArray.size)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `the owner stream hears it too`() = withTeam { client ->
        val server = FeedServer(app).start()
        try {
            val stream = open(server, "/api/stream", ownerKey)
            create(client, "seen")
            while (true) {
                val (event, data) = stream.next()
                if (event == "skill.updated" || "\"skill.updated\"" in data) {
                    assertContains(data, "\"seen\"")
                    break
                }
            }
        } finally {
            server.stop()
        }
    }
}
