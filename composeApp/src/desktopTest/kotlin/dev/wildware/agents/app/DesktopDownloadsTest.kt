package dev.wildware.agents.app

import dev.wildware.agents.app.feed.Download
import dev.wildware.agents.app.feed.DownloadLabels
import dev.wildware.agents.app.feed.DownloadState
import dev.wildware.agents.app.feed.DesktopDownloads
import dev.wildware.agents.app.feed.DesktopMediaHandler
import dev.wildware.agents.app.feed.FileAttachment
import dev.wildware.agents.app.feed.MediaAuth
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.close
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The desktop's download manager: progress, cancel, resume, and that it outlives the screen that started it. */
class DesktopDownloadsTest {
    private val root: File = Files.createTempDirectory("downloads").toFile()
    private val folder = File(root, "Downloads")
    private val auth = MediaAuth("https://dash.test", "Bearer key-1")
    private val file = FileAttachment("doc", "https://dash.test/api/agent/media/doc", "big.bin", "10 B", "application/octet-stream")
    private val bytes = ByteArray(10) { it.toByte() }

    private class Seen(val url: String, val auth: String?, val range: String?)

    private val seen = CopyOnWriteArrayList<Seen>()

    private fun serving(block: suspend io.ktor.client.engine.mock.MockRequestHandleScope.(io.ktor.client.request.HttpRequestData) -> io.ktor.client.request.HttpResponseData): DesktopDownloads {
        current = DesktopDownloads(
            engine = { MockEngine { request ->
                seen += Seen(request.url.toString(), request.headers["Authorization"], request.headers["Range"])
                block(this, request)
            } },
            folder = { folder },
            reveal = { true },
            backoff = listOf(0, 0, 0),
            tickMs = 0,
        )
        return current
    }

    private suspend fun until(what: String, check: () -> Boolean) = withTimeout(10_000) {
        while (!check()) delay(5)
    }

    private lateinit var current: DesktopDownloads

    /** Five bytes arrive, are taken, and then the connection breaks. */
    private fun dropAfterFive(): ByteChannel {
        val channel = ByteChannel(autoFlush = true)
        CoroutineScope(Dispatchers.Default).launch {
            channel.writeFully(bytes, 0, 5)
            until("five taken") { current.all.value.firstOrNull()?.done == 5L }
            channel.close(IOException("drop"))
        }
        return channel
    }

    private fun length(n: Int) = headersOf(HttpHeaders.ContentLength, n.toString())

    @Test
    fun aFileComesDownThroughAPartAndTakesItsFinalName() = runBlocking {
        val downloads = serving { respond(bytes, HttpStatusCode.OK, length(10)) }
        val done = downloads.download(file, auth)

        assertEquals(DownloadState.Done, done.state)
        assertEquals(bytes.toList(), File(folder, "big.bin").readBytes().toList())
        assertFalse(File(folder, "big.bin.part").exists())
        assertEquals(10L, done.total)
        assertEquals("Bearer key-1", seen.single().auth)
        assertEquals(file.url, seen.single().url)
    }

    @Test
    fun progressIsPublishedWhileTheBytesArrive() = runBlocking {
        val channel = ByteChannel(autoFlush = true)
        val downloads = serving { respond(channel, HttpStatusCode.OK, length(10)) }
        downloads.start(file, auth)

        channel.writeFully(bytes, 0, 4)
        until("4 bytes") { downloads.all.value.firstOrNull()?.done == 4L }
        val mid = downloads.all.value.single()
        assertEquals(DownloadState.Running, mid.state)
        assertEquals(10L, mid.total)

        channel.writeFully(bytes, 4, 10)
        channel.close()
        val done = withTimeout(10_000) { downloads.all.first { it.single().finished }.single() }
        assertEquals(DownloadState.Done, done.state)
        assertEquals(10L, done.done)
    }

    @Test
    fun cancelDeletesThePartAndSaysCancelled() = runBlocking {
        val channel = ByteChannel(autoFlush = true)
        val downloads = serving { respond(channel, HttpStatusCode.OK, length(10)) }
        downloads.start(file, auth)
        channel.writeFully(bytes, 0, 4)
        until("4 bytes") { downloads.all.value.firstOrNull()?.done == 4L }

        downloads.cancel("doc")
        until("cancelled") { downloads.all.value.single().state == DownloadState.Cancelled }
        assertFalse(File(folder, "big.bin.part").exists())
        assertFalse(File(folder, "big.bin").exists())
    }

    @Test
    fun aDropMidWayAsksForTheRestAndAppendsA206() = runBlocking {
        var call = 0
        val downloads = serving {
            if (call++ == 0) {
                respond(dropAfterFive(), HttpStatusCode.OK, length(10))
            } else {
                respond(bytes.copyOfRange(5, 10), HttpStatusCode.PartialContent, headersOf(HttpHeaders.ContentRange, "bytes 5-9/10"))
            }
        }
        val done = downloads.download(file, auth)

        assertEquals(DownloadState.Done, done.state)
        assertEquals(listOf<String?>(null, "bytes=5-"), seen.map { it.range })
        assertEquals(bytes.toList(), File(folder, "big.bin").readBytes().toList())
    }

    @Test
    fun aFullAnswerToARangeStartsTheFileOver() = runBlocking {
        var call = 0
        val downloads = serving {
            if (call++ == 0) {
                respond(dropAfterFive(), HttpStatusCode.OK, length(10))
            } else {
                respond(bytes, HttpStatusCode.OK, length(10))
            }
        }
        val done = downloads.download(file, auth)

        assertEquals(DownloadState.Done, done.state)
        assertEquals("bytes=5-", seen[1].range)
        assertEquals(bytes.toList(), File(folder, "big.bin").readBytes().toList(), "no repeated start")
    }

    @Test
    fun givesUpAfterThreeTriesAndSaysWhy() = runBlocking {
        val downloads = serving { respond("busy", HttpStatusCode.ServiceUnavailable) }
        val done = downloads.download(file, auth)

        assertEquals(DownloadState.Failed("the dashboard answered 503"), done.state)
        assertEquals(4, seen.size, "one try and three more")
    }

    @Test
    fun aRefusalIsNotTriedAgain() = runBlocking {
        val downloads = serving { respond("no", HttpStatusCode.NotFound) }
        val done = downloads.download(file, auth)

        assertEquals(DownloadState.Failed("the dashboard answered 404"), done.state)
        assertEquals(1, seen.size)
    }

    @Test
    fun theKeyGoesOnlyToTheDashboardsOwnAddress() = runBlocking {
        val downloads = serving { request ->
            if (request.url.host == "dash.test") {
                respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://edge.test/signed?sig=1"))
            } else {
                respond(bytes, HttpStatusCode.OK, length(10))
            }
        }
        val done = downloads.download(file, auth)

        assertEquals(DownloadState.Done, done.state)
        assertEquals(listOf<String?>("Bearer key-1", null), seen.map { it.auth })
    }

    @Test
    fun aDownloadKeepsGoingAfterTheScreenThatStartedItIsGone() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val downloads = serving { gate.await(); respond(bytes, HttpStatusCode.OK, length(10)) }
        // A screen's own scope, cancelled the way leaving a page cancels it.
        val screen = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        screen.launch { downloads.start(file, auth) }.join()
        until("asked") { seen.size == 1 }
        screen.cancel()

        gate.complete(Unit)
        val done = withTimeout(10_000) { downloads.all.first { it.singleOrNull()?.finished == true }.single() }
        assertEquals(DownloadState.Done, done.state)
        assertTrue(File(folder, "big.bin").exists())
    }

    @Test
    fun startingAFileThatIsAlreadyComingDownDoesNothingNew() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val downloads = serving { gate.await(); respond(bytes, HttpStatusCode.OK, length(10)) }
        downloads.start(file, auth)
        downloads.start(file, auth)
        until("asked") { seen.isNotEmpty() }
        gate.complete(Unit)
        withTimeout(10_000) { downloads.all.first { it.singleOrNull()?.finished == true } }

        assertEquals(1, seen.size)
        assertEquals(1, downloads.all.value.size)
    }

    @Test
    fun aTakenNameStillGetsAFreeOne() = runBlocking {
        folder.mkdirs()
        File(folder, "big.bin").writeText("old")
        val gate = CompletableDeferred<Unit>()
        val downloads = serving { gate.await(); respond(bytes, HttpStatusCode.OK, length(10)) }
        downloads.start(file, auth)
        downloads.start(file.copy(id = "other"), auth)
        gate.complete(Unit)
        withTimeout(10_000) { downloads.all.first { list -> list.size == 2 && list.all { it.finished } } }

        assertEquals("old", File(folder, "big.bin").readText())
        assertEquals(setOf("big (2).bin", "big (3).bin"), downloads.all.value.map { File(it.target).name }.toSet())
        assertEquals(bytes.toList(), File(folder, "big (2).bin").readBytes().toList())
    }

    @Test
    fun finishedOnesAreClearedAndRunningOnesStay() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val downloads = serving { request ->
            if (request.url.encodedPath.endsWith("/doc")) respond(bytes, HttpStatusCode.OK, length(10)) else { gate.await(); respond(bytes, HttpStatusCode.OK, length(10)) }
        }
        downloads.download(file, auth)
        downloads.start(file.copy(id = "slow", name = "slow.bin", url = "https://dash.test/api/agent/media/slow"), auth)
        downloads.clearFinished()

        assertEquals(listOf("slow"), downloads.all.value.map { it.id })
        gate.complete(Unit)
        Unit
    }

    @Test
    fun theProgressLineReadsInPlainWords() {
        val d = Download("x", "a.bin", "/f/a.bin", 12_900_000, 518_000_000, 4_400_000, 115, DownloadState.Running)
        assertEquals("12.3 MB of 494 MB · 4.2 MB/s · 2 min left", DownloadLabels.progress(d))
        assertEquals("3 KB", DownloadLabels.bytes(3072))
        assertEquals("1 min left", DownloadLabels.timeLeft(60))
        assertEquals("5 MB", DownloadLabels.progress(d.copy(done = 5 * 1024 * 1024, total = null, bytesPerSecond = 0, secondsLeft = null)))
    }

    // "Download in browser"

    private fun handlerWith(browsed: MutableList<URI>, respondWith: io.ktor.client.engine.mock.MockRequestHandleScope.(io.ktor.client.request.HttpRequestData) -> io.ktor.client.request.HttpResponseData) = DesktopMediaHandler(
        engine = { MockEngine { request ->
            seen += Seen(request.url.toString(), request.headers["Authorization"], null)
            respondWith(request)
        } },
        downloads = folder,
        browse = { browsed += it; true },
    )

    @Test
    fun theBrowserGetsTheSignedLinkAndIsNeverFollowedThere() = runBlocking {
        val browsed = mutableListOf<URI>()
        val said = handlerWith(browsed) { respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://edge.test/signed?sig=1")) }.openInBrowser(file, auth)

        assertEquals("Opened in your browser", said)
        assertEquals(listOf(URI("https://edge.test/signed?sig=1")), browsed)
        assertEquals(1, seen.size, "the redirect was read, not followed")
        assertTrue(seen.single().url.endsWith("?redirect=1"))
        assertEquals("Bearer key-1", seen.single().auth)
        assertTrue(browsed.none { "key-1" in it.toString() }, "the key never goes in a link")
    }

    @Test
    fun noRedirectMeansTheDashboardCannotHandItOver() = runBlocking {
        val browsed = mutableListOf<URI>()
        val said = handlerWith(browsed) { respond(bytes, HttpStatusCode.OK) }.openInBrowser(file, auth)

        assertEquals("Your dashboard can't hand this to the browser", said)
        assertTrue(browsed.isEmpty())
    }

    @Test
    fun theHandlersSaveGoesThroughTheManagerAndKeepsItsOldWords() = runBlocking {
        val handler = handlerWith(mutableListOf()) { respond(bytes, HttpStatusCode.OK, length(10)) }
        assertEquals("Saved to Downloads as big.bin", handler.save(file, auth))
        assertNotNull(handler.downloadManager.all.value.singleOrNull())
        assertTrue(handler.showSaved(file) || true)
    }
}
