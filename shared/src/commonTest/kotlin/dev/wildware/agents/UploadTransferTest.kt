package dev.wildware.agents

import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Each waiting file says how far it has got, and can be cancelled or tried again. */
class UploadTransferTest {
    /** A big file that fails the test if anyone asks for all of it at once. */
    private class Film(override val size: Long) : FileSource {
        var biggestRead = 0
        override suspend fun read(offset: Long, length: Int): ByteArray {
            biggestRead = maxOf(biggestRead, length)
            return ByteArray(length)
        }
    }

    private fun post(actions: OwnerActions, text: String?, vararg files: Attachment) =
        actions.post(ProjectRef("mega", "Mega"), text, files.toList())

    @Test
    fun `a big file is read a part at a time and says how far it has got and how fast`() = runTest {
        val bucket = FakeBucket(partSize = 100)
        val third = CompletableDeferred<Unit>()
        bucket.onPut = { part ->
            kotlinx.coroutines.delay(1_000)
            if (part > 3) third.await()
            null
        }
        val server = FakeDashboard(testScheduler).apply { this.bucket = bucket }
        val queue = OutboxQueue(server.client().apply { directThreshold = 8 }, MemoryOutboxStorage(), backgroundScope, clock = { testScheduler.currentTime })
        queue.start()
        val film = Film(1_200)

        post(OwnerActions(queue, clock = { testScheduler.currentTime }), "Look", Attachment("film.mp4", "video/mp4", film))
        advanceTimeBy(1_100)

        val going = queue.transfers.value.single()
        assertEquals(TransferState.Running, going.state)
        assertEquals(300L, going.done)
        assertEquals(1_200L, going.total)
        assertTrue(going.bytesPerSecond > 0, "it has a speed")
        assertTrue(going.secondsLeft!! > 0)
        assertEquals(100, film.biggestRead, "never more than a part in memory")

        third.complete(Unit)
        advanceTimeBy(10_000)
        runCurrent()
        assertTrue(queue.transfers.value.isEmpty())
    }

    @Test
    fun `cancelling one file stops it and sends the words and the other file`() = runTest {
        val bucket = FakeBucket()
        bucket.onPut = { CompletableDeferred<Unit>().await(); null }
        val server = FakeDashboard(testScheduler).apply { this.bucket = bucket }
        val queue = OutboxQueue(server.client().apply { directThreshold = 8 }, MemoryOutboxStorage(), backgroundScope, clock = { testScheduler.currentTime })
        queue.start()
        post(
            OwnerActions(queue, clock = { testScheduler.currentTime }), "Look",
            Attachment("film.mp4", "video/mp4", ByteArray(30)), Attachment("a.txt", "text/plain", ByteArray(4)),
        )
        runCurrent()

        queue.cancelUpload(queue.transfers.value.first().id)
        runCurrent()

        assertTrue(queue.items.value.isEmpty(), "sent without it")
        assertTrue(bucket.sessions.single().aborted, "the bucket lets the half file go")
        assertEquals(listOf("POST /api/media", "POST /api/messages"), server.writes.map { it.first }.filter { it != "POST /api/media/uploads" })
    }

    @Test
    fun `cancelling the only file of a message with no words drops it`() = runTest {
        val server = FakeDashboard(testScheduler).apply { onWrite = { _, _ -> respond("", HttpStatusCode.ServiceUnavailable) } }
        val queue = OutboxQueue(server.client(), MemoryOutboxStorage(), backgroundScope, clock = { testScheduler.currentTime })
        queue.start()
        post(OwnerActions(queue, clock = { testScheduler.currentTime }), null, Attachment("a.txt", "text/plain", ByteArray(4)))
        runCurrent()

        queue.cancelUpload(queue.transfers.value.single().id)
        runCurrent()

        assertTrue(queue.items.value.isEmpty())
        assertTrue(queue.transfers.value.isEmpty())
    }

    @Test
    fun `a failed file says so and clears from the list and goes again on retry`() = runTest {
        var down = true
        val server = FakeDashboard(testScheduler).apply { onWrite = { _, _ -> if (down) respond("", HttpStatusCode.ServiceUnavailable) else null } }
        val queue = OutboxQueue(server.client(), MemoryOutboxStorage(), backgroundScope, clock = { testScheduler.currentTime })
        queue.start()
        post(OwnerActions(queue, clock = { testScheduler.currentTime }), null, Attachment("a.txt", "text/plain", ByteArray(4)))
        runCurrent()

        val failed = queue.transfers.value.single()
        assertIs<TransferState.Failed>(failed.state)
        assertFalse(failed.dismissed)

        queue.clearFailed()
        runCurrent()
        assertTrue(queue.transfers.value.single().dismissed, "off the list, still there to retry")

        down = false
        queue.retryUpload(failed.id)
        runCurrent()
        assertTrue(queue.transfers.value.isEmpty())
    }

    @Test
    fun `a file is listed while it is still being copied in and nothing is sent until it is`() = runTest {
        val copied = CompletableDeferred<Unit>()
        val kept = MemoryOutboxStorage()
        val slow = object : OutboxStorage by kept {
            override suspend fun copyIn(name: String, source: FileSource) {
                copied.await()
                kept.copyIn(name, source)
            }
            override fun source(name: String) = kept.source(name)
            override fun update(change: (String) -> String) = kept.update(change)
        }
        val server = FakeDashboard(testScheduler)
        val queue = OutboxQueue(server.client(), slow, backgroundScope, clock = { testScheduler.currentTime })
        queue.start()
        post(OwnerActions(queue, clock = { testScheduler.currentTime }), null, Attachment("a.txt", "text/plain", ByteArray(4)))
        advanceTimeBy(5 * 60_000)

        assertEquals(TransferState.Preparing, queue.transfers.value.single().state)
        assertTrue(server.writes.isEmpty())

        copied.complete(Unit)
        runCurrent()
        assertTrue(queue.items.value.isEmpty())
        assertEquals(listOf("POST /api/media", "POST /api/messages"), server.writes.map { it.first })
    }
}
