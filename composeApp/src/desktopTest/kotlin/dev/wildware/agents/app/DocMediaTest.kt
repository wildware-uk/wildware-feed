package dev.wildware.agents.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isNotEnabled
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import dev.wildware.agents.app.design.AccessibilityPrefs
import dev.wildware.agents.app.feed.FilePicker
import dev.wildware.agents.app.feed.PendingFile
import dev.wildware.agents.app.session.AppPlatform
import dev.wildware.agents.app.session.MemorySessionStore
import dev.wildware.agents.app.session.SavedSession
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Uploaded files in a doc (server migration 088, docs/DOC_MEDIA.md): shown in place, and attached from the editor. */
@OptIn(ExperimentalTestApi::class)
class DocMediaTest {
    private val server = FakeServer()

    @AfterTest
    fun closeStreams() = server.close()

    private val sam = """{"principal":"member:s1","kind":"person","name":"Sam"}"""

    private fun doc(body: String) =
        """{"id":"d1","projectId":"p1","title":"Runbook","body":"$body","version":1,"size":10,""" +
            """"createdAt":"2026-11-20T10:00:00Z","createdBy":$sam,"updatedAt":"2026-11-20T10:00:00Z","updatedBy":$sam}"""

    private val picture = """{"id":"img1","kind":"image","mime":"image/png","status":"ready","width":800,"height":400,"bytes":2000,"filename":"board.png","variants":["original","thumb-640","thumb-1600"]}"""
    private val video = """{"id":"vid1","kind":"video","mime":"video/mp4","status":"ready","width":1280,"height":720,"durationMs":42000,"bytes":900000,"filename":"demo.mp4","variants":["original","poster","video"]}"""
    private val report = """{"id":"file1","kind":"file","mime":"application/pdf","status":"ready","bytes":1400000,"filename":"report.pdf","variants":["original"]}"""

    private fun ComposeUiTest.app(body: String, media: String, filePicker: FilePicker? = null) {
        server.docAnswers["GET /api/projects/mega/docs"] = 200 to """{"projectId":"p1","docs":[${doc("")}],"canEdit":true}"""
        server.docAnswers["GET /api/docs/d1"] = 200 to """{"doc":${doc(body)},"backlinks":[],"canEdit":true,"media":[$media]}"""
        val sessions = MemorySessionStore(SavedSession("https://dash.test", "key-1", "Test device"))
        val platform = if (filePicker == null) AppPlatform.inMemory(engine = { server.engine() }, sessions = sessions)
        else AppPlatform.inMemory(engine = { server.engine() }, sessions = sessions, filePicker = filePicker)
        setContent { Box(Modifier.size(1440.dp, 2400.dp)) { AgentsApp(platform, dark = true, accessibility = AccessibilityPrefs()) } }
        waitForNode(hasText("Fixed the unread counts"))
        waitForNode(hasText("Mega") and hasClickAction()).performClick()
        waitForNode(hasText("Docs") and hasClickAction()).performClick()
        waitForNode(hasText("Runbook") and hasClickAction()).performClick()
        waitForNode(hasText("Version 1 · saved by Sam", substring = true))
    }

    private fun ComposeUiTest.waitForNode(matcher: SemanticsMatcher): SemanticsNodeInteraction {
        try {
            waitUntil(timeoutMillis = 10_000) { onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        } catch (timeout: Throwable) {
            throw AssertionError("never saw ${matcher.description}; the screen had:\n" + onRoot().printToString(), timeout)
        }
        return onAllNodes(matcher).onFirst()
    }

    private fun waitForWrite(method: String, path: String): String {
        val until = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < until) {
            server.wrote(method, path)?.let { return it }
            Thread.sleep(25)
        }
        error("no $method $path; writes were ${server.writes}")
    }

    @Test
    fun aDocShowsItsPictureVideoAndFileInPlaceAndAWebPictureAsBefore() = runDesktopComposeUiTest(width = 1440, height = 2400) {
        val body = "Intro words.\\n\\n![The board](media:img1)\\n\\n![Demo](media:vid1)\\n\\n[The report](media:file1)\\n\\n" +
            "![Gone](media:nope1)\\n\\nLast words ![Logo](https://example.com/logo.png)"
        app(body, "$picture,$video,$report")
        waitForNode(hasText("Intro words.", substring = true))
        // The picture opens full size; its caption shows under it.
        waitForNode(hasContentDescription("Image: The board. Open full size") and hasClickAction())
        waitForNode(hasText("The board"))
        waitForNode(hasContentDescription("Play video 1 of 1", substring = true))
        waitForNode(hasText("report.pdf", substring = true))
        // A ref to media the doc can't find says so; the web picture stays markdown, not a media block.
        waitForNode(hasContentDescription("Gone, Media unavailable"))
        assertEquals(1, onAllNodes(hasContentDescription("Media unavailable", substring = true)).fetchSemanticsNodes().size)
        waitForNode(hasText("Last words", substring = true))
    }

    @Test
    fun attachPutsTheRefAtTheCursorOnceTheFileIsUp() = runDesktopComposeUiTest(width = 1440, height = 2400) {
        val shot = PendingFile("shot.png", "image/png", byteArrayOf(1, 2, 3))
        server.docAnswers["POST /api/media"] = 201 to
            """{"media":{"id":"up1","kind":"image","mime":"image/png","status":"ready","width":10,"height":10,"bytes":3,"filename":"shot.png","variants":["original"]}}"""
        server.docAnswers["PUT /api/docs/d1"] = 200 to """{"doc":${doc("saved")},"backlinks":[],"canEdit":true}"""
        app("Steps. See the list.", "", filePicker = FilePicker { picked -> picked(listOf(shot)) })
        waitForNode(hasText("Edit") and hasClickAction()).performClick()
        // The cursor goes after "Steps.".
        waitForNode(hasSetTextAction() and hasText("Steps.", substring = true)).performTextInputSelection(TextRange(6))
        waitForNode(hasContentDescription("Attach files") and hasClickAction()).performClick()
        waitForNode(hasSetTextAction() and hasText("![shot.png](media:up1)", substring = true))
        // The preview shows the picture straight away.
        waitForNode(hasContentDescription("Image: shot.png. Open full size"))
        waitForNode(hasText("Save") and hasClickAction()).performClick()
        val sent = waitForWrite("PUT", "/api/docs/d1")
        assertTrue(sent.contains("Steps.\\n![shot.png](media:up1)\\n See the list."), sent)
    }

    @Test
    fun saveWaitsForAFileStillGoingUpThenSavesItsRef() = runDesktopComposeUiTest(width = 1440, height = 2400) {
        val shot = PendingFile("shot.png", "image/png", byteArrayOf(1, 2, 3))
        val landed = CompletableDeferred<Unit>()
        server.docGates["POST /api/media"] = landed
        server.docAnswers["POST /api/media"] = 201 to
            """{"media":{"id":"up1","kind":"image","mime":"image/png","status":"ready","width":10,"height":10,"bytes":3,"filename":"shot.png","variants":["original"]}}"""
        server.docAnswers["PUT /api/docs/d1"] = 200 to """{"doc":${doc("saved")},"backlinks":[],"canEdit":true}"""
        app("Steps.", "", filePicker = FilePicker { picked -> picked(listOf(shot)) })
        waitForNode(hasText("Edit") and hasClickAction()).performClick()
        waitForNode(hasContentDescription("Attach files") and hasClickAction()).performClick()
        // Still going up: Save is off, and says why.
        waitForNode(hasText("Waiting for 1 upload"))
        waitForNode(hasText("Save") and isNotEnabled())
        landed.complete(Unit)
        waitForNode(hasSetTextAction() and hasText("![shot.png](media:up1)", substring = true))
        waitForNode(hasText("Save") and hasClickAction() and isEnabled()).performClick()
        val sent = waitForWrite("PUT", "/api/docs/d1")
        assertTrue(sent.contains("![shot.png](media:up1)"), sent)
    }

    @Test
    fun aSaveRefusedForAGoneFileSaysSoAndTakesItsRefOut() = runDesktopComposeUiTest(width = 1440, height = 2400) {
        server.docAnswers["PUT /api/docs/d1"] = 404 to
            """{"error":"not_found","message":"no such media: old1. Upload it first (create_upload), then put media:<id> in the doc"}"""
        app("Steps.\\n![Old](media:old1)\\nEnd.", "")
        waitForNode(hasText("Edit") and hasClickAction()).performClick()
        waitForNode(hasSetTextAction() and hasText("media:old1", substring = true))
        waitForNode(hasText("Save") and hasClickAction()).performClick()
        waitForNode(hasText("That file is gone. Attach it again."))
        waitUntil(timeoutMillis = 10_000) { onAllNodes(hasSetTextAction() and hasText("media:old1", substring = true)).fetchSemanticsNodes().isEmpty() }
        waitForNode(hasSetTextAction() and hasText("End.", substring = true))
    }
}
