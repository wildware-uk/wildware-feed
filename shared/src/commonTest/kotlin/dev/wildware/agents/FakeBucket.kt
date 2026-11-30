package dev.wildware.agents

import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

/**
 * A dashboard with a bucket behind it: big files go straight there in parts ([DirectUpload]).
 * `POST /api/media/uploads` starts one, `/api/upload/<token>` answers for it, and each part is put
 * at `https://bucket.test/<token>/<part>?sig=<n>`. Bumping [signature] makes older addresses expire.
 */
class FakeBucket(var partSize: Long = 4) {
    class Session(val token: String, val mediaId: String, val filename: String, val bytes: Long, val partSize: Long) {
        val partCount = ((bytes + partSize - 1) / partSize).toInt()
        val parts = mutableMapOf<Int, ByteArray>()
        var complete = false
        var aborted = false
        var forgotten = false

        /** The file as the bucket holds it, once whole. */
        fun file(): ByteArray = (1..partCount).fold(ByteArray(0)) { all, n -> all + (parts[n] ?: ByteArray(0)) }
    }

    val sessions = mutableListOf<Session>()

    /** How many addresses each ask (and the start) hands out. */
    var batch = DirectUpload.MaxBatch

    /** Addresses signed before this answer 403, as expired ones do. */
    var signature = 1

    /** Set to refuse the start: a status and the body to answer with. */
    var refuseStart: Pair<HttpStatusCode, String>? = null

    /** Called for each part put; answer a status to fail it, or null to take it. */
    var onPut: (suspend (part: Int) -> HttpStatusCode?)? = null

    /** Parts the next completion says are missing, after dropping them. */
    var dropOnComplete = emptyList<Int>()

    /** Each part put that the bucket took, in order. */
    val puts = mutableListOf<Int>()

    /** Puts that carried an Authorization header: there must be none. */
    var putsWithAuthorization = 0

    var starts = 0

    private val json = Json { ignoreUnknownKeys = true }

    private fun session(token: String) = sessions.firstOrNull { it.token == token && !it.aborted && !it.forgotten }

    private fun url(session: Session, part: Int) = "https://bucket.test/${session.token}/$part?sig=$signature"

    private fun parts(session: Session, from: Int, count: Int): String =
        (from until minOf(session.partCount + 1, from + count)).joinToString(",", "[", "]") { """{"part_number":$it,"url":"${url(session, it)}"}""" }

    /** Answers [request] when it is about direct uploads, else null. */
    suspend fun MockRequestHandleScope.answer(request: HttpRequestData): HttpResponseData? {
        val path = request.url.encodedPath
        if (request.url.host == "bucket.test") return put(request)
        if (path == "/api/media/uploads" && request.method == HttpMethod.Post) {
            starts++
            refuseStart?.let { (status, body) -> return ok(body, status) }
            val body = json.parseToJsonElement(request.textOf()) as JsonObject
            val n = sessions.size + 1
            val session = Session("t$n", "big$n", body["filename"]!!.jsonPrimitive.content, body["bytes"]!!.jsonPrimitive.long, partSize)
            sessions += session
            return ok(
                """{"media_id":"${session.mediaId}","upload_url":"https://dash.test/api/upload/${session.token}","part_size":${session.partSize},""" +
                    """"part_count":${session.partCount},"bytes":${session.bytes},"expires_at":"2026-12-01T00:00:00Z","parts":${parts(session, 1, batch)}}""",
                HttpStatusCode.Created,
            )
        }
        if (!path.startsWith("/api/upload/")) return null
        val rest = path.removePrefix("/api/upload/")
        val token = rest.substringBefore('/')
        val session = session(token) ?: return ok("""{"error":"token_rejected"}""", HttpStatusCode.Forbidden)
        return when {
            rest == token && request.method == HttpMethod.Get -> {
                val uploaded = session.parts.entries.joinToString(",", "[", "]") { """{"part_number":${it.key},"bytes":${it.value.size}}""" }
                ok(
                    """{"media_id":"${session.mediaId}","state":"${if (session.complete) "complete" else "open"}","part_size":${session.partSize},""" +
                        """"part_count":${session.partCount},"bytes":${session.bytes},"expires_at":"2026-12-01T00:00:00Z","uploaded":$uploaded}""",
                )
            }
            rest == token && request.method == HttpMethod.Delete -> {
                session.aborted = true
                respond("", HttpStatusCode.NoContent)
            }
            rest == "$token/parts" -> {
                val from = request.url.parameters["from"]!!.toInt()
                val count = request.url.parameters["count"]!!.toInt()
                ok("""{"parts":${parts(session, from, minOf(count, batch))},"expires_at":"2026-12-01T00:00:00Z"}""")
            }
            rest == "$token/complete" -> {
                dropOnComplete.forEach { session.parts.remove(it) }
                dropOnComplete = emptyList()
                val missing = (1..session.partCount).filter { it !in session.parts }
                if (missing.isNotEmpty()) {
                    ok("""{"error":"parts_missing","missing":${missing.joinToString(",", "[", "]")}}""", HttpStatusCode.Conflict)
                } else {
                    session.complete = true
                    ok("""{"media_id":"${session.mediaId}","kind":"file","mime":"video/mp4","bytes":${session.bytes},"sha256":"x","status":"ready","deduped":false}""", HttpStatusCode.Created)
                }
            }
            else -> ok("""{"error":"not_found"}""", HttpStatusCode.NotFound)
        }
    }

    private suspend fun MockRequestHandleScope.put(request: HttpRequestData): HttpResponseData {
        if (request.headers[HttpHeaders.Authorization] != null) putsWithAuthorization++
        val token = request.url.encodedPath.removePrefix("/").substringBefore('/')
        val part = request.url.encodedPath.substringAfterLast('/').toInt()
        val session = session(token) ?: return respond("NoSuchUpload", HttpStatusCode.NotFound)
        if ((request.url.parameters["sig"]?.toInt() ?: 0) < signature) return respond("expired", HttpStatusCode.Forbidden)
        onPut?.invoke(part)?.let { return respond("", it) }
        session.parts[part] = (request.body as OutgoingContent.ByteArrayContent).bytes()
        puts += part
        return respond("", HttpStatusCode.OK, headersOf("ETag", "\"e$part\""))
    }

    private fun MockRequestHandleScope.ok(body: String, status: HttpStatusCode = HttpStatusCode.OK) =
        respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
}
