package dev.wildware.agents.app

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import dev.wildware.agents.FileTransfer
import dev.wildware.agents.TransferState
import dev.wildware.agents.Uploads
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.feed.Attachment
import dev.wildware.agents.app.feed.AttachmentImage
import dev.wildware.agents.app.feed.FileAttachment
import dev.wildware.agents.app.feed.Files
import dev.wildware.agents.app.feed.LocalUploads
import dev.wildware.agents.app.feed.NotReady
import dev.wildware.agents.app.feed.pendingLabel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals

/** A file still going up shows how far it has got on its own chip, with Cancel, and Retry once it fails. */
@OptIn(ExperimentalTestApi::class)
class UploadChipTest {
    private class FakeUploads : Uploads {
        override val transfers = MutableStateFlow(emptyList<FileTransfer>())
        val done = mutableListOf<String>()
        override fun cancelUpload(id: String) { done += "cancel $id" }
        override fun retryUpload(id: String) { done += "retry $id" }
        override fun clearFailed() {}
    }

    private val uploads = FakeUploads()
    private val going = FileTransfer("outbox:a/0", "a", 0, "film.mkv", 45L shl 20, 100L shl 20, 5L shl 20, 11, TransferState.Running)
    private val file = FileAttachment("outbox:a/0", "", "film.mkv", "100 MB", "video/x-matroska", notReady = NotReady.Uploading)

    private fun ComposeUiTest.shows(text: String) = waitUntil(timeoutMillis = 5_000) {
        onAllNodes(hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()
    }

    private fun ComposeUiTest.press(label: String) =
        onAllNodes(hasContentDescription(label)).onFirst().performSemanticsAction(SemanticsActions.OnClick)

    @Test
    fun theChipShowsPercentSpeedAndTimeLeftThenRetryOnceFailed() = runDesktopComposeUiTest(500, 300) {
        uploads.transfers.value = listOf(going)
        val onScreen = mutableStateOf(true)
        setContent {
            CompositionLocalProvider(LocalUploads provides uploads) {
                AgentTheme(dark = false) {
                    if (onScreen.value) {
                        Files(listOf(file))
                    }
                    androidx.compose.material3.Text(pendingLabel("outbox:a", 0.45f))
                }
            }
        }
        shows("45% · 45 MB of 100 MB · 5 MB/s · 11 s left")
        press("Cancel uploading film.mkv")
        assertEquals(listOf("cancel outbox:a/0"), uploads.done)

        // Gone from the screen and back: what the app holds is still shown.
        onScreen.value = false
        waitForIdle()
        uploads.transfers.value = listOf(going.copy(done = 90L shl 20))
        onScreen.value = true
        shows("90% · 90 MB of 100 MB")

        uploads.transfers.value = listOf(going.copy(state = TransferState.Failed("Didn't go up")))
        shows("Didn't go up")
        shows("Not sent")
        press("Upload film.mkv again")
        assertEquals("retry outbox:a/0", uploads.done.last())

        // A file that is gone can't be tried again, only taken off.
        uploads.transfers.value = listOf(going.copy(state = TransferState.Failed("File missing", canRetry = false)))
        shows("File missing")
        shows("Remove")
        onAllNodes(hasContentDescription("Upload film.mkv again")).assertCountEquals(0)
        press("Cancel uploading film.mkv")
        assertEquals("cancel outbox:a/0", uploads.done.last())
    }

    @Test
    fun aPictureGoingUpShowsItsProgressInItsPlace() = runDesktopComposeUiTest(500, 400) {
        uploads.transfers.value = listOf(going)
        val picture = Attachment("film.mkv", "Uploading…", 16f / 9f, notReady = NotReady.Uploading, uploadId = "outbox:a/0")
        setContent {
            CompositionLocalProvider(LocalUploads provides uploads) {
                AgentTheme(dark = false) { AttachmentImage(picture, Modifier.size(400.dp, 225.dp)) }
            }
        }
        shows("45% · 45 MB of 100 MB")
        press("Cancel uploading film.mkv")
        assertEquals(listOf("cancel outbox:a/0"), uploads.done)
    }
}
