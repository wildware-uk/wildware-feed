package dev.wildware.agents

import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Big files go straight to the bucket in parts, carry on after a failure or a restart, and never go twice. */
class BigUploadTest {
    private var ids = 0

    /** 30 bytes: over the test's 8-byte line, so it goes straight to the bucket, in 8 parts of 4. */
    private val film = ByteArray(30) { it.toByte() }

    private class Rig(val server: FakeDashboard, val bucket: FakeBucket, val storage: MemoryOutboxStorage, val queue: OutboxQueue, val actions: OwnerActions)

    private fun TestScope.rig(bucket: FakeBucket? = FakeBucket(), storage: MemoryOutboxStorage = MemoryOutboxStorage()): Rig {
        val server = FakeDashboard(testScheduler).apply { this.bucket = bucket }
        val client = server.client().apply { directThreshold = 8 }
        val queue = OutboxQueue(client, storage, backgroundScope, clock = { testScheduler.currentTime })
        queue.start()
        return Rig(server, bucket ?: FakeBucket(), storage, queue, OwnerActions(queue, clock = { testScheduler.currentTime }, newId = { "id${++ids}" }))
    }

    private fun Rig.send() = actions.post(ProjectRef("mega", "Mega"), "Look", listOf(Attachment("film.mp4", "video/mp4", film)))

    /** How long a part that keeps failing takes to be given up on: before the item's own wait runs out. */
    private val partGivesUp = (0 until DirectUpload.PartTries - 1).sumOf { minOf(DirectUpload.FirstPartWaitMillis shl it, DirectUpload.MaxPartWaitMillis) } + 1

    private fun FakeDashboard.posts() = writes.filter { it.first == "POST /api/messages" }.map { it.second }

    // --- The part planner -------------------------------------------------------------------

    @Test
    fun `a file splits into equal parts and a shorter last one`() {
        val plan = PartPlan(bytes = 10, partSize = 4, partCount = 3)
        assertTrue(plan.isSound)
        assertEquals(listOf(0L, 4L, 8L), plan.parts.map(plan::offset))
        assertEquals(listOf(4, 4, 2), plan.parts.map(plan::length))
    }

    @Test
    fun `numbers that don't add up are not trusted`() {
        assertFalse(PartPlan(10, 4, 2).isSound, "too few parts for the bytes")
        assertFalse(PartPlan(10, 4, 4).isSound, "a part with nothing in it")
        assertFalse(PartPlan(0, 4, 1).isSound)
        assertFalse(PartPlan(10, 0, 3).isSound)
        assertTrue(PartPlan(8, 4, 2).isSound)
    }

    @Test
    fun `only parts the bucket holds whole count as sent`() {
        val plan = PartPlan(10, 4, 3)
        val uploaded = listOf(UploadedPart(1, 4), UploadedPart(3, 1), UploadedPart(9, 4))
        assertEquals(listOf(2, 3), plan.toSend(uploaded), "part 3 is short and part 9 is no part of it")
        assertEquals(4L, plan.sentBytes(uploaded))
        assertEquals(listOf(1, 2, 3), plan.toSend(emptyList()))
        assertEquals(10L, plan.sentBytes((1..3).map { UploadedPart(it, plan.length(it).toLong()) }))
    }

    @Test
    fun `addresses are asked for from the part that needs one and never past the last`() {
        val plan = PartPlan(1_000, 4, 250)
        assertEquals(1 to 100, plan.batchFor(1))
        assertEquals(101 to 100, plan.batchFor(101))
        assertEquals(201 to 50, plan.batchFor(201))
        assertEquals(250 to 1, plan.batchFor(250))
    }

    // --- Sending --------------------------------------------------------------------------

    @Test
    fun `a big file goes straight to the bucket in parts and its message carries the media`() = runTest {
        val bucket = FakeBucket().apply { batch = 3 }
        val rig = rig(bucket)
        val seen = mutableListOf<Float>()
        bucket.onPut = { _ -> rig.queue.uploads.value.values.singleOrNull()?.let { seen += it }; null }

        rig.send()
        runCurrent()

        val session = bucket.sessions.single()
        assertEquals("film.mp4", session.filename)
        assertEquals(film.toList(), session.file().toList(), "every byte, in order")
        assertEquals(8, bucket.puts.size, "each part once")
        assertEquals(0, bucket.putsWithAuthorization, "the owner's key never goes to the bucket")
        assertTrue(rig.server.calls.any { it.startsWith("/api/upload/t1/parts") }, "more addresses were asked for past the first three")
        assertFalse(rig.server.writes.any { it.first == "POST /api/media" }, "it never went up whole")
        assertEquals(listOf("""{"project":"mega","body":"Look","mediaIds":["big1"],"sendKey":"id1"}"""), rig.server.posts())
        assertEquals(seen.sorted(), seen, "progress never goes backwards")
        assertTrue(rig.queue.items.value.isEmpty())
    }

    @Test
    fun `a small file still goes up whole`() = runTest {
        val rig = rig()
        rig.actions.post(ProjectRef("mega", "Mega"), "Look", listOf(Attachment("shot.png", "image/png", ByteArray(8))))
        runCurrent()

        assertEquals(0, rig.bucket.starts)
        assertEquals(listOf("POST /api/media", "POST /api/messages"), rig.server.writes.map { it.first })
    }

    @Test
    fun `a send cut off part way carries on from the parts already up`() = runTest {
        val bucket = FakeBucket()
        val rig = rig(bucket)
        var online = true
        bucket.onPut = { part -> if (part >= 5) online = false; if (online) null else HttpStatusCode.ServiceUnavailable }

        rig.send()
        runCurrent()
        advanceTimeBy(partGivesUp)
        runCurrent()

        val waiting = rig.queue.items.value.single()
        assertFalse(waiting.gaveUp)
        val upload = assertNotNull(waiting.files.single().upload, "where it got to is kept in the item")
        assertEquals("https://dash.test/api/upload/t1", upload.uploadUrl)
        assertTrue(rig.storage.text.contains("api/upload/t1"), "and on disk, for after a restart")
        val upBefore = bucket.sessions.single().parts.keys.toSet()
        assertTrue(upBefore.isNotEmpty() && upBefore.size < 8)

        online = true
        bucket.onPut = null
        bucket.puts.clear()
        rig.queue.retryNow(waiting.id)
        runCurrent()

        assertEquals(1, bucket.starts, "the same upload carried on")
        assertEquals((1..8).filter { it !in upBefore }, bucket.puts.sorted(), "only the parts not yet up went")
        assertEquals(film.toList(), bucket.sessions.single().file().toList())
        assertEquals(1, rig.server.posts().size)
        assertTrue(rig.queue.items.value.isEmpty())
    }

    @Test
    fun `a restart carries on from what the outbox kept`() = runTest {
        val storage = MemoryOutboxStorage()
        val bucket = FakeBucket()
        val first = rig(bucket, storage)
        bucket.onPut = { part -> if (part > 2) HttpStatusCode.ServiceUnavailable else null }
        first.send()
        runCurrent()
        advanceTimeBy(partGivesUp)
        runCurrent()
        first.queue.stopAndSettle()
        assertNotNull(Outbox.decode(storage.text).single().files.single().upload)

        // The app opens again on the same outbox.
        bucket.onPut = null
        bucket.puts.clear()
        val second = rig(bucket, storage)
        second.queue.retryNow(Outbox.decode(storage.text).single().id)
        runCurrent()

        assertEquals(1, bucket.starts)
        assertFalse(1 in bucket.puts || 2 in bucket.puts, "parts already up don't go again")
        assertEquals(film.toList(), bucket.sessions.single().file().toList())
        assertTrue(second.queue.items.value.isEmpty())
    }

    @Test
    fun `an upload the dashboard has forgotten starts over`() = runTest {
        val bucket = FakeBucket()
        val rig = rig(bucket)
        bucket.onPut = { part -> if (part > 2) HttpStatusCode.ServiceUnavailable else null }
        rig.send()
        runCurrent()
        advanceTimeBy(partGivesUp)
        runCurrent()

        bucket.sessions.single().forgotten = true
        bucket.onPut = null
        rig.queue.retryNow(rig.queue.items.value.single().id)
        runCurrent()

        assertEquals(2, bucket.starts)
        assertEquals(film.toList(), bucket.sessions.last().file().toList())
        assertEquals(listOf("""{"project":"mega","body":"Look","mediaIds":["big2"],"sendKey":"id1"}"""), rig.server.posts())
    }

    @Test
    fun `a file that is up is not sent again when only its message failed`() = runTest {
        val bucket = FakeBucket()
        val rig = rig(bucket)
        var refuse = true
        rig.server.onWrite = { request, _ ->
            if (request.url.encodedPath == "/api/messages" && refuse) respond("", HttpStatusCode.ServiceUnavailable) else null
        }
        rig.send()
        runCurrent()
        val waiting = rig.queue.items.value.single()
        assertEquals("big1", waiting.files.single().mediaId)
        assertNull(waiting.files.single().upload)

        refuse = false
        rig.queue.retryNow(waiting.id)
        runCurrent()

        assertEquals(1, bucket.starts)
        assertEquals(8, bucket.puts.size)
        assertEquals(2, rig.server.writes.count { it.first == "POST /api/messages" })
        assertTrue(rig.queue.items.value.isEmpty())
    }

    @Test
    fun `an expired part address is asked for again`() = runTest {
        val bucket = FakeBucket()
        val rig = rig(bucket)
        var expired = false
        bucket.onPut = { _ -> if (!expired) { expired = true; bucket.signature++ }; null }

        rig.send()
        runCurrent()
        advanceTimeBy(DirectUpload.MaxPartWaitMillis)
        runCurrent()

        assertTrue(rig.server.calls.any { it.startsWith("/api/upload/t1/parts") })
        assertEquals(film.toList(), bucket.sessions.single().file().toList())
        assertTrue(rig.queue.items.value.isEmpty())
    }

    @Test
    fun `parts the bucket lost by the end go again`() = runTest {
        val bucket = FakeBucket().apply { dropOnComplete = listOf(3) }
        val rig = rig(bucket)
        rig.send()
        runCurrent()

        assertEquals(listOf(3), bucket.puts.drop(8))
        assertEquals(film.toList(), bucket.sessions.single().file().toList())
        assertTrue(rig.queue.items.value.isEmpty())
    }

    @Test
    fun `a full team gives up with the dashboard's own words`() = runTest {
        val bucket = FakeBucket().apply {
            refuseStart = HttpStatusCode.PayloadTooLarge to """{"error":"storage_full","message":"This team's storage is full. Delete some files to make room."}"""
        }
        val rig = rig(bucket)
        rig.send()
        runCurrent()

        val refused = rig.queue.items.value.single()
        assertTrue(refused.gaveUp)
        assertEquals("This team's storage is full. Delete some files to make room.", refused.lastError)
        assertTrue(rig.server.posts().isEmpty())
    }

    @Test
    fun `a dashboard without a bucket takes a big file whole`() = runTest {
        val rig = rig(bucket = null)
        rig.send()
        runCurrent()

        assertTrue("/api/media/uploads" in rig.server.calls, "it asked first")
        assertEquals(listOf("POST /api/media", "POST /api/messages"), rig.server.writes.map { it.first })
        assertTrue(rig.queue.items.value.isEmpty())
    }

    @Test
    fun `taking an item out mid upload stops it and lets the bucket drop it`() = runTest {
        val bucket = FakeBucket()
        val rig = rig(bucket)
        bucket.onPut = { part -> if (part > 2) HttpStatusCode.ServiceUnavailable else null }
        rig.send()
        runCurrent()
        val id = rig.queue.items.value.single().id

        rig.queue.remove(id)
        runCurrent()
        advanceTimeBy(partGivesUp)
        runCurrent()

        assertTrue(bucket.sessions.single().aborted)
        assertTrue(rig.queue.items.value.isEmpty())
        assertTrue(rig.server.posts().isEmpty(), "nothing was posted")
    }

    @Test
    fun `a long upload keeps its claim so no other process takes it over`() = runTest {
        val bucket = FakeBucket()
        val rig = rig(bucket)
        // A slow link: the second part takes minutes.
        bucket.onPut = { part -> if (part == 2) kotlinx.coroutines.delay(5 * 60_000); null }
        rig.send()
        runCurrent()
        val start = testScheduler.currentTime

        advanceTimeBy(DirectUpload.KeepMillis + 1)
        runCurrent()

        val claimed = Outbox.decode(rig.storage.text).single().claimedUntilMillis
        assertTrue(claimed > start + Outbox.ClaimMillis, "the claim moved on as it kept going")

        advanceTimeBy(5 * 60_000)
        runCurrent()
        assertTrue(rig.queue.items.value.isEmpty(), "and it finished")
    }
}
