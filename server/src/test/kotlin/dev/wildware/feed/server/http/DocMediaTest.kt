package dev.wildware.feed.server.http

import dev.wildware.feed.server.App
import dev.wildware.feed.server.Config
import dev.wildware.feed.server.auth.Passwords
import dev.wildware.feed.server.db.Database
import dev.wildware.feed.server.db.Tenant
import dev.wildware.feed.server.db.Ulid
import dev.wildware.feed.server.domain.Agents
import dev.wildware.feed.server.domain.DocMediaRefs
import dev.wildware.feed.server.domain.People
import dev.wildware.feed.server.domain.feed
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Media in docs (migration 088, docs/DOC_MEDIA.md): `media:<id>` refs are checked and linked on
 * create, save and restore; unknown and other teams' media is refused; whoever reads the doc's
 * channel fetches its media; linked media outlives the sweeper until the doc is deleted; read_doc
 * lists it.
 *
 * Runs on SQLite, and on Postgres when PG_TEST_URL names one ([Database.memory]).
 */
class DocMediaTest {
    private var now = 1_800_000_000_000L

    private fun config(dir: String) = Config(
        dataDir = dir, adminPasswordHash = Passwords.hash("owner password"), sessionSecret = "s".repeat(32), tokenSecret = "t".repeat(32),
        publicBaseUrl = "http://127.0.0.1", maxImageBytes = 1_000_000, maxVideoBytes = 1_000_000, maxFileBytes = 1_000_000, holdSeconds = 1,
        apns = null, port = 0, host = "127.0.0.1", origin = "http://127.0.0.1",
    )

    /** The founder, a member (Sam), and two agents: rover and scout. Channel `ops`. */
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
            app.feed.projects.create("Ops", null, null)
        }

        /** A ready file row, uploaded by [agentId] (or a person) and on nothing, in [team] or this one. */
        fun row(kind: String = "image", agentId: String? = null, team: String? = null): String {
            val id = Ulid.next()
            val sql = "INSERT INTO media (team_id, id, agent_id, author, kind, mime, bytes, sha256, filename, status, created_at) " +
                "VALUES (:team, ?, ?, ?, ?, ?, ?, ?, ?, 'ready', ?)"
            val args = arrayOf<Any?>(id, agentId, if (agentId != null) "agent:$agentId" else "human", kind, if (kind == "image") "image/png" else "application/pdf", 2048L, "f".repeat(64), "f.bin", app.clock())
            if (team == null) app.db.update(sql, *args) else Tenant.with(team) { app.db.update(sql, *args) }
            return id
        }

        fun links(docId: String): List<Pair<Long, String>> = app.db.query(
            "SELECT version, media_id FROM doc_media WHERE team_id = :team AND doc_id = ? ORDER BY version, media_id", docId,
        ) { it.getLong(1) to it.getString(2) }
    }

    private fun withTeam(block: suspend Team.(HttpClient) -> Unit) {
        val dir = Files.createTempDirectory("doc-media").toFile()
        val app = App(config(dir.path), Database.memory()) { now }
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

    private suspend fun HttpClient.call(key: String, method: String, path: String, body: String? = null): HttpResponse = request(path) {
        this.method = HttpMethod.parse(method)
        header("Authorization", "Bearer $key")
        header("Accept", "application/json, text/event-stream")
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
        return Wire.json.parseToJsonElement(r.bodyAsText()).jsonObject["result"]!!.jsonObject["structuredContent"]!!.jsonObject
    }

    private fun args(vararg pairs: Pair<String, Any>) = buildJsonObject {
        for ((k, v) in pairs) when (v) {
            is String -> put(k, v)
            is Int -> put(k, v)
            is JsonElement -> put(k, v)
        }
    }

    /** A real picture, uploaded by the person with [key]: on nothing yet. */
    private suspend fun HttpClient.upload(key: String): String {
        val image = BufferedImage(3, 3, BufferedImage.TYPE_INT_RGB).apply { setRGB(1, 1, (Math.random() * 0xFFFFFF).toInt()) }
        val bytes = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
        val r = request("/api/media?filename=p.png") {
            method = HttpMethod.Post
            header("Authorization", "Bearer $key")
            header("Content-Type", "image/png")
            setBody(bytes)
        }
        assertEquals(201, r.status.value, r.bodyAsText())
        return Wire.json.parseToJsonElement(r.bodyAsText()).jsonObject["media"]!!.jsonObject["id"]!!.jsonPrimitive.content
    }

    private fun body(text: String) = Wire.json.encodeToString(JsonElement.serializer(), kotlinx.serialization.json.JsonPrimitive(text))
    private fun JsonObject.text(key: String) = this[key]!!.jsonPrimitive.content
    private fun JsonObject.doc() = this["doc"]!!.jsonObject
    private fun JsonObject.mediaIds() = this["media"]!!.jsonArray.map { it.jsonObject.text("id") }

    @Test
    fun `refs are linked on create, save and restore, and the page and versions list the media`() = withTeam { client ->
        val pic = client.upload(ownerKey)
        val file = row(kind = "file")
        val made = client.json(ownerKey, "POST", "/api/projects/ops/docs", """{"title":"Runbook","body":${body("# Runbook\n![the rack](media:$pic)")}}""", status = 201)
        val id = made.doc().text("id")
        assertEquals(listOf(pic), made.mediaIds(), "the page lists the media its text shows")
        assertEquals("image", made["media"]!!.jsonArray.single().jsonObject.text("kind"))
        assertEquals(listOf(1L to pic), links(id))

        client.json(ownerKey, "PUT", "/api/docs/$id", """{"baseVersion":1,"body":${body("See [the spec](media:$file).")}}""")
        assertEquals(listOf(1L to pic, 2L to file), links(id), "each kept version keeps its own")

        // Sam restores version 1: its picture is already the doc's, so it passes though Sam didn't upload it.
        val restored = client.json(samKey, "POST", "/api/docs/$id/restore", """{"version":1,"baseVersion":2}""")
        assertEquals(listOf(pic), restored.mediaIds())
        assertEquals(listOf(1L to pic, 2L to file, 3L to pic), links(id))
        assertEquals(listOf(file), client.json(ownerKey, "GET", "/api/docs/$id/versions/2").mediaIds())

        // An agent's edit_doc links too, and refs inside code are only text.
        val edited = client.tool(roverToken, "edit_doc", args("doc_id" to id, "base_version" to 3, "body" to "`![x](media:$file)` and ![again](media:$pic)"))
        assertNull(edited["error"], edited.toString())
        assertEquals(listOf(1L to pic, 2L to file, 3L to pic, 4L to pic), links(id))
    }

    @Test
    fun `unknown media and another team's media are refused, naming the id`() = withTeam { client ->
        val unknown = Ulid.next()
        val refused = client.json(ownerKey, "POST", "/api/projects/ops/docs", """{"title":"A","body":${body("![x](media:$unknown)")}}""", status = 404)
        assertContains(refused.text("message"), unknown)
        val theirs = row(team = "bravo")
        val foreign = client.json(ownerKey, "POST", "/api/projects/ops/docs", """{"title":"B","body":${body("[f](media:$theirs)")}}""", status = 404)
        assertContains(foreign.text("message"), theirs)
        assertEquals(0L, app.db.one("SELECT count(*) FROM docs WHERE team_id = :team") { it.getLong(1) }, "nothing was saved")

        // An agent can't put another agent's upload in a doc, nor a person's; its own is fine.
        val scouts = row(agentId = scout.id)
        val byRover = client.tool(roverToken, "create_doc", args("channel" to "ops", "title" to "C", "body" to "![x](media:$scouts)"))
        assertEquals("not_found", byRover.text("error"))
        assertContains(byRover.text("message"), scouts)
        val own = row(agentId = rover.id)
        val ok = client.tool(roverToken, "create_doc", args("channel" to "ops", "title" to "C", "body" to "![x](media:$own)"))
        assertNull(ok["error"], ok.toString())

        // Bytes not there yet: refused, saying so.
        val pending = row()
        app.db.update("UPDATE media SET sha256 = '', status = 'pending' WHERE team_id = :team AND id = ?", pending)
        val early = client.json(ownerKey, "POST", "/api/projects/ops/docs", """{"title":"D","body":${body("![x](media:$pending)")}}""", status = 400)
        assertContains(early.text("message"), "no bytes yet")
    }

    @Test
    fun `whoever reads the doc's channel fetches its media, and nobody else`() = withTeam { client ->
        val pic = client.upload(ownerKey)
        // The owner posts it on a message in ops, then shows it in a doc there.
        client.json(ownerKey, "POST", "/api/messages", """{"project":"ops","body":"a picture","mediaIds":["$pic"]}""", status = 201)
        client.json(ownerKey, "POST", "/api/projects/ops/docs", """{"title":"Pics","body":${body("![p](media:$pic)")}}""", status = 201)
        val loose = client.upload(ownerKey)
        client.json(ownerKey, "POST", "/api/projects/ops/docs", """{"title":"Loose","body":${body("![p](media:$loose)")}}""", status = 201)

        // scout reads ops, so it fetches what the docs there show.
        assertEquals(200, client.call(scoutToken, "GET", "/api/agent/media/$pic").status.value, "a doc reader fetches it")
        assertEquals(200, client.call(scoutToken, "GET", "/api/agent/media/$loose").status.value, "even media on no card")
        assertEquals(200, client.call(samKey, "GET", "/media/$loose/original").status.value)

        client.json(ownerKey, "PUT", "/api/projects/ops/access/member/${sam.id}", """{"level":"none"}""")
        client.json(ownerKey, "PUT", "/api/projects/ops/access/agent/${rover.id}", """{"level":"none"}""")
        assertEquals(404, client.call(samKey, "GET", "/media/$pic/original").status.value, "no access to the channel, no file")
        assertEquals(404, client.call(roverToken, "GET", "/api/agent/media/$pic").status.value)
        assertEquals(404, client.call(roverToken, "GET", "/api/agent/media/$loose").status.value)
        assertEquals(200, client.call(scoutToken, "GET", "/api/agent/media/$loose").status.value)
    }

    @Test
    fun `a member or agent who can't read the card's channel can't put its media in a doc`() = withTeam { client ->
        app.feed.projects.create("Dev", null, null)
        suspend fun onOps(): String = client.upload(ownerKey).also {
            client.json(ownerKey, "POST", "/api/messages", """{"project":"ops","body":"a picture","mediaIds":["$it"]}""", status = 201)
        }
        val before = onOps()
        val after = onOps()

        // While they read ops, both may show its pictures in a doc in dev.
        client.json(samKey, "POST", "/api/projects/dev/docs", """{"title":"Sam's","body":${body("![p](media:$before)")}}""", status = 201)
        val ok = client.tool(roverToken, "create_doc", args("channel" to "dev", "title" to "Rover's", "body" to "![p](media:$before)"))
        assertNull(ok["error"], ok.toString())

        // Sam is cut off from ops, and so is rover (its threads.mayFetch is now false).
        client.json(ownerKey, "PUT", "/api/projects/ops/access/member/${sam.id}", """{"level":"none"}""")
        client.json(ownerKey, "PUT", "/api/projects/ops/access/agent/${rover.id}", """{"level":"none"}""")
        val bySam = client.json(samKey, "POST", "/api/projects/dev/docs", """{"title":"Sam 2","body":${body("![p](media:$after)")}}""", status = 404)
        assertEquals("not_found", bySam.text("error"))
        assertContains(bySam.text("message"), after)
        val byRover = client.tool(roverToken, "create_doc", args("channel" to "dev", "title" to "Rover 2", "body" to "[f](media:$after)"))
        assertEquals("not_found", byRover.text("error"))
        assertContains(byRover.text("message"), after)
    }

    @Test
    fun `media on a deleted card is listed missing, with no download`() = withTeam { client ->
        val pic = client.upload(ownerKey)
        val msg = client.json(ownerKey, "POST", "/api/messages", """{"project":"ops","body":"a picture","mediaIds":["$pic"]}""", status = 201)
        val msgId = (msg["message"]?.jsonObject ?: msg).text("id")
        val id = client.json(ownerKey, "POST", "/api/projects/ops/docs", """{"title":"Pics","body":${body("![p](media:$pic)")}}""", status = 201).doc().text("id")
        client.json(ownerKey, "DELETE", "/api/messages/$msgId")

        val page = client.json(ownerKey, "GET", "/api/docs/$id")["media"]!!.jsonArray.single().jsonObject
        assertEquals(pic, page.text("id"))
        assertEquals("true", page.text("missing"))
        val read = client.tool(roverToken, "read_doc", args("doc_id" to id))["media"]!!.jsonArray.single().jsonObject
        assertEquals(pic, read.text("media_id"))
        assertEquals("true", read.text("missing"))
        assertFalse("download_url" in read, "the file went with its card")
    }

    @Test
    fun `the sweeper keeps media an old version shows, and takes it once the doc is deleted`() = withTeam { client ->
        val pic = client.upload(ownerKey)
        val id = client.json(ownerKey, "POST", "/api/projects/ops/docs", """{"title":"Old","body":${body("![p](media:$pic)")}}""", status = 201).doc().text("id")
        client.json(ownerKey, "PUT", "/api/docs/$id", """{"baseVersion":1,"body":"no picture now"}""")
        fun exists() = app.db.one("SELECT 1 FROM media WHERE team_id = :team AND id = ?", pic) { it.getInt(1) } != null

        now += 25 * 3_600_000L
        app.uploads.sweep()
        assertTrue(exists(), "version 1 still shows it, past the day an upload on nothing is kept")
        val restored = client.json(ownerKey, "POST", "/api/docs/$id/restore", """{"version":1,"baseVersion":2}""")
        assertEquals(listOf(pic), restored.mediaIds(), "restoring the old version shows it again")
        assertEquals(200, client.call(ownerKey, "GET", "/media/$pic/original").status.value)

        client.json(ownerKey, "DELETE", "/api/docs/$id")
        assertTrue(links(id).isEmpty(), "deleting the doc drops its links")
        app.uploads.sweep()
        assertFalse(exists(), "then the sweeper takes it")
    }

    @Test
    fun `read_doc lists the media, with where to fetch it and never the bytes`() = withTeam { client ->
        val pic = client.upload(ownerKey)
        val gone = row(kind = "file")
        val id = client.json(ownerKey, "POST", "/api/projects/ops/docs", """{"title":"Spec","body":${body("![The rack](media:$pic)\n\n[spec.pdf](media:$gone)")}}""", status = 201).doc().text("id")
        app.db.update("DELETE FROM media WHERE team_id = :team AND id = ?", gone)

        val read = client.tool(roverToken, "read_doc", args("doc_id" to id))
        assertNull(read["error"], read.toString())
        assertContains(read.doc().text("body"), "media:$pic", message = "the text comes back as written")
        val media = read["media"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf(pic, gone), media.map { it.text("media_id") })
        val first = media[0]
        assertEquals("embed", first.text("shown_as"))
        assertEquals("The rack", first.text("caption"))
        assertEquals("image", first.text("kind"))
        assertEquals("http://127.0.0.1/api/agent/media/$pic", first.text("download_url"))
        assertFalse("data" in first, "no bytes")
        assertEquals("file", media[1].text("shown_as"))
        assertEquals("true", media[1].text("missing"))
        assertNotNull(client.tool(roverToken, "read_doc", args("doc_id" to id, "outline" to kotlinx.serialization.json.JsonPrimitive(true))).let { it["doc"] })
        assertFalse("media" in client.tool(roverToken, "read_doc", args("doc_id" to id, "outline" to kotlinx.serialization.json.JsonPrimitive(true))))
    }

    @Test
    fun `refs are read outside code only`() {
        val text = "![a](media:AAA)\n```\n![b](media:BBB)\n```\n`[c](media:CCC)` [d](media:DDD \"title\") ![e](https://x.test/e.png)"
        assertEquals(listOf("AAA" to true, "DDD" to false), DocMediaRefs.parse(text).map { it.id to it.embed })
    }
}
