package dev.wildware.agents.app.model3d

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.v2.runComposeUiTest
import dev.wildware.agents.app.feed.FakeFeed
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.feed.FeedUi
import dev.wildware.agents.app.feed.FileAttachment
import dev.wildware.agents.app.feed.LocalFeedUi
import dev.wildware.agents.app.feed.LocalHttpEngine
import dev.wildware.agents.app.feed.LocalMediaAuth
import dev.wildware.agents.app.feed.MediaAuth
import dev.wildware.agents.app.feed.ModelFile
import dev.wildware.agents.app.feed.ModelViewer
import dev.wildware.agents.app.feed.SafeArea
import dev.wildware.agents.app.feed.ScreenPreview
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalTestApi::class)
class ModelViewsTest {
    private val files = mapOf(
        "/media/robot" to TestModels.skinnedCubeGlb(),
        "/media/broken" to ByteArray(300) { it.toByte() },
        "/media/split" to TestModels.cubeGltf(external = true),
    )

    /** Each request as (path, whether it carried the device key). */
    private val asked = Collections.synchronizedList(mutableListOf<Pair<String, Boolean>>())
    private val engine = {
        MockEngine { request ->
            asked += request.url.encodedPath to (request.headers[HttpHeaders.Authorization] != null)
            val body = files[request.url.encodedPath]
            if (body == null) respond("", HttpStatusCode.NotFound)
            else respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentLength, body.size.toString()))
        }
    }
    private val auth = MediaAuth("https://dash.test", "Bearer k")
    private val ui = FeedUi(ScreenPreview(), mutableStateOf(FakeFeed.state)) {}

    private fun file(path: String, name: String) = FileAttachment(path, "https://dash.test$path", name, "1 KB", "application/octet-stream")

    @Test
    fun aPreviewIsDrawnOnceAndKept() = runBlocking {
        val robot = file("/media/robot", "robot.glb")
        val first = ModelCache.preview(robot, ModelFormat.Glb, 160, 100, 0xFF202020.toInt(), auth, engine)
        assertEquals(160, first.width)
        assertEquals(100, first.height)
        val again = ModelCache.preview(robot, ModelFormat.Glb, 160, 100, 0xFF202020.toInt(), auth, engine)
        assertEquals(first, again)
        assertEquals(listOf("/media/robot" to true), asked.filter { it.first == "/media/robot" })
    }

    @Test
    fun aTileShowsItsBadgeAndOpensTheViewer() = runComposeUiTest {
        val robot = file("/media/robot", "robot.glb")
        setContent {
            CompositionLocalProvider(LocalFeedUi provides ui, LocalHttpEngine provides engine, LocalMediaAuth provides auth) {
                AgentTheme(dark = false) { ModelFile(robot, ModelFormat.Glb) }
            }
        }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("3D")).fetchSemanticsNodes().isNotEmpty() }
        onAllNodes(hasContentDescription("Open 3D model robot.glb")).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(robot, ui.model)
    }

    @Test
    fun brokenAndSplitFilesSayWhyAndKeepTheirChip() = runComposeUiTest {
        setContent {
            CompositionLocalProvider(LocalFeedUi provides ui, LocalHttpEngine provides engine, LocalMediaAuth provides auth) {
                AgentTheme(dark = false) {
                    androidx.compose.foundation.layout.Column {
                        ModelFile(file("/media/broken", "broken.glb"), ModelFormat.Glb)
                        ModelFile(file("/media/split", "split.gltf"), ModelFormat.Gltf)
                    }
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Can't preview this file")).fetchSemanticsNodes().isNotEmpty() }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Send it as .glb to preview")).fetchSemanticsNodes().isNotEmpty() }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("broken.glb", substring = true)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun theViewerPlaysTheAnimationAndCloses() = runComposeUiTest {
        val robot = file("/media/robot", "robot.glb")
        ui.model = robot
        setContent {
            CompositionLocalProvider(LocalFeedUi provides ui, LocalHttpEngine provides engine, LocalMediaAuth provides auth) {
                AgentTheme(dark = false) { ModelViewer(ui, robot, SafeArea()) }
            }
        }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Lift")).fetchSemanticsNodes().isNotEmpty() }
        onAllNodes(hasContentDescription("Pause animation")).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasContentDescription("Play animation")).fetchSemanticsNodes().isNotEmpty() }
        onAllNodes(hasContentDescription("Close 3D model")).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        assertNull(ui.model)
    }
}
