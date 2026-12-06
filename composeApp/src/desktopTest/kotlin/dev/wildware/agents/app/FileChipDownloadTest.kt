package dev.wildware.agents.app

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.feed.DesktopDownloads
import dev.wildware.agents.app.feed.DesktopMediaHandler
import dev.wildware.agents.app.feed.FileAttachment
import dev.wildware.agents.app.feed.FileChip
import dev.wildware.agents.app.feed.LocalMediaAuth
import dev.wildware.agents.app.feed.LocalMediaHandler
import dev.wildware.agents.app.feed.MediaAuth
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A file chip on a desktop shows how far its download is, and can stop it. */
@OptIn(ExperimentalTestApi::class)
class FileChipDownloadTest {
    private val folder = File(Files.createTempDirectory("chip").toFile(), "Downloads")
    private val channel = ByteChannel(autoFlush = true)
    private val file = FileAttachment("doc", "https://dash.test/media/doc", "big.bin", "10 B", "application/octet-stream")

    private val manager = DesktopDownloads(
        engine = { MockEngine { respond(channel, HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, "10")) } },
        folder = { folder },
        reveal = { true },
        tickMs = 0,
    )
    private val handler = DesktopMediaHandler(engine = { MockEngine { error("unused") } }, downloads = folder, manager = manager)

    @Test
    fun theChipShowsTheProgressLineAndCancelStopsIt() = runDesktopComposeUiTest(400, 200) {
        setContent {
            CompositionLocalProvider(LocalMediaHandler provides handler, LocalMediaAuth provides MediaAuth("https://dash.test", "Bearer k")) {
                AgentTheme(dark = false) { FileChip(file) }
            }
        }
        onAllNodes(hasContentDescription("Download big.bin, 10 B")).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        runBlocking { channel.writeFully(ByteArray(4), 0, 4) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("4 B of 10 B", substring = true)).fetchSemanticsNodes().isNotEmpty() }

        onAllNodes(hasContentDescription("Cancel downloading big.bin")).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Cancelled")).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(folder.listFiles().orEmpty().none { it.name.startsWith("big.bin") }, "no half file left")
        assertEquals(1, manager.all.value.size)
    }
}
