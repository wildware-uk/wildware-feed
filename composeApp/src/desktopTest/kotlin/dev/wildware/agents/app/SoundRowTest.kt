package dev.wildware.agents.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.use
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.wildware.agents.ClipVolumeSetting
import dev.wildware.agents.MemoryTextStore
import dev.wildware.agents.app.design.AgentTheme
import dev.wildware.agents.app.design.gesture.GestureAction
import dev.wildware.agents.app.design.gesture.SwipeActions
import dev.wildware.agents.app.design.gesture.SwipeActionsState
import dev.wildware.agents.app.design.Icons
import dev.wildware.agents.app.feed.LocalClipVolume
import dev.wildware.agents.app.feed.Sound
import dev.wildware.agents.app.feed.SoundPlayer
import dev.wildware.agents.app.feed.SoundRow
import dev.wildware.agents.app.feed.SoundState
import kotlinx.coroutines.flow.MutableStateFlow
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A sound played in the app: play and pause, where it has got to, a tap on the bars to jump, and its volume. */
@OptIn(ExperimentalTestApi::class)
class SoundRowTest {
    private class FakePlayer(override val canSetVolume: Boolean = true) : SoundPlayer {
        override val state = MutableStateFlow(SoundState(durationMs = 9_000))
        val calls = mutableListOf<String>()
        var level = -1f
        override fun play() { calls += "play"; state.value = state.value.copy(playing = true) }
        override fun pause() { calls += "pause"; state.value = state.value.copy(playing = false) }
        override fun seek(ms: Long) { calls += "seek $ms"; state.value = state.value.copy(positionMs = ms) }
        override fun setVolume(volume: Float) { level = volume }
        override fun release() { calls += "release" }
    }

    private val sound = Sound("snd", "https://dash.test/media/snd/original", 9_000, "audio/mpeg")
    private val slider = "Volume of all sounds"

    @Composable
    private fun Rows(setting: ClipVolumeSetting, vararg players: SoundPlayer?, width: Int = 360, dark: Boolean = false) {
        AgentTheme(dark) {
            CompositionLocalProvider(LocalClipVolume provides setting) {
                Column(Modifier.width(width.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    players.forEachIndexed { i, p -> SoundRow(sound, i, players.size, p) }
                }
            }
        }
    }

    private fun SemanticsNodeInteractionsProvider.level() =
        onNodeWithContentDescription(slider).fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].current

    @Test
    fun playPausesAndSaysWhereItIs() = runComposeUiTest {
        val player = FakePlayer()
        setContent { AgentTheme(false) { SoundRow(sound, index = 0, total = 1, player = player) } }
        onNodeWithContentDescription("Play sound 1 of 1, 0:09").performClick()
        assertEquals(listOf("play"), player.calls)
        onNodeWithContentDescription("Pause sound 1 of 1, 0:09").performClick()
        assertEquals(listOf("play", "pause"), player.calls)
        player.state.value = player.state.value.copy(positionMs = 3_000)
        onNodeWithText("0:03 / 0:09").assertExists()
    }

    @Test
    fun aTapAndADragSetTheVolumeAndItIsRemembered() = runComposeUiTest {
        val store = MemoryTextStore()
        val player = FakePlayer()
        val setting = ClipVolumeSetting(store)
        setContent { Rows(setting, player) }
        assertEquals(1f, player.level)

        onNodeWithContentDescription(slider).performTouchInput { click(center) }
        waitForIdle()
        assertEquals(0.5f, level(), 0.02f)
        assertEquals(level(), player.level)
        assertEquals(level(), ClipVolumeSetting(store).volume.value)

        onNodeWithContentDescription(slider).performTouchInput {
            down(center)
            moveTo(Offset(width * 0.75f, centerY))
        }
        waitForIdle()
        // Heard while still dragging, written down only once the finger lifts.
        assertEquals(level(), player.level)
        assertTrue(player.level > 0.7f, "at ${player.level}")
        assertEquals(0.5f, ClipVolumeSetting(store).volume.value, 0.02f)
        onNodeWithContentDescription(slider).performTouchInput { moveTo(Offset(0f, centerY)); up() }
        waitForIdle()
        assertEquals(0f, player.level)
        assertEquals(0f, ClipVolumeSetting(store).volume.value)
    }

    @Test
    fun aRowThatGoesAwayMidDragStillRemembersTheLevel() = runComposeUiTest {
        val store = MemoryTextStore()
        val setting = ClipVolumeSetting(store)
        val shown = MutableStateFlow(true)
        setContent { if (shown.collectAsState().value) Rows(setting, FakePlayer()) }
        onNodeWithContentDescription(slider).performTouchInput {
            down(center)
            moveTo(Offset(width * 0.25f, centerY))
        }
        waitForIdle()
        assertEquals(null, store.read())
        shown.value = false
        waitForIdle()
        assertTrue(setting.volume.value < 0.3f, "at ${setting.volume.value}")
        assertEquals(setting.volume.value, ClipVolumeSetting(store).volume.value)
    }

    @Test
    fun muteAndUnmuteGoBackToTheLevel() = runComposeUiTest {
        val player = FakePlayer()
        setContent { Rows(ClipVolumeSetting(MemoryTextStore("0.6 0.6")), player) }
        assertEquals(0.6f, player.level)
        onNodeWithContentDescription("Mute sounds").performClick()
        waitForIdle()
        assertEquals(0f, player.level)
        onNodeWithContentDescription("Unmute sounds").performClick()
        waitForIdle()
        assertEquals(0.6f, player.level)
    }

    @Test
    fun everyClipFollowsTheOneVolume() = runComposeUiTest {
        val first = FakePlayer()
        val second = FakePlayer()
        setContent { Rows(ClipVolumeSetting(MemoryTextStore()), first, second) }
        onAllNodesWithContentDescription(slider)[0].performSemanticsAction(SemanticsActions.SetProgress) { it(0.3f) }
        waitForIdle()
        assertEquals(0.3f, first.level)
        assertEquals(0.3f, second.level)
    }

    @Test
    fun theArrowKeysStepIt() = runComposeUiTest {
        val player = FakePlayer()
        setContent { Rows(ClipVolumeSetting(MemoryTextStore("0.5")), player) }
        onNodeWithContentDescription(slider).requestFocus()
        onNodeWithContentDescription(slider).performKeyInput { pressKey(Key.DirectionLeft) }
        waitForIdle()
        assertEquals(0.4f, player.level, 0.001f)
        onNodeWithContentDescription(slider).performKeyInput { pressKey(Key.DirectionRight) }
        waitForIdle()
        assertEquals(0.5f, player.level, 0.001f)
    }

    @Test
    fun draggingItNeitherScrollsTheFeedNorSwipesTheCard() = runComposeUiTest {
        val player = FakePlayer()
        val list = LazyListState()
        val swipe = SwipeActionsState()
        var swiped = 0
        setContent {
            AgentTheme(false) {
                LazyColumn(Modifier.width(360.dp).height(400.dp), state = list) {
                    item {
                        val action = GestureAction("Done", Icons.Check, Color.Green, Color.White) { swiped++ }
                        SwipeActions(AgentTheme.shapes.medium, startAction = action, endAction = action, state = swipe) {
                            Column(Modifier.padding(horizontal = 24.dp)) { SoundRow(sound, 0, 1, player) }
                        }
                    }
                    items(30) { Column(Modifier.height(50.dp)) {} }
                }
            }
        }
        onNodeWithContentDescription(slider).performTouchInput {
            down(Offset(width * 0.9f, centerY))
            repeat(10) { moveBy(Offset(-width * 0.08f, -3f)) }
        }
        waitForIdle()
        assertEquals(0f, swipe.offsetPx)
        onNodeWithContentDescription(slider).performTouchInput { up() }
        waitForIdle()
        assertEquals(0, swiped)
        assertEquals(0, list.firstVisibleItemIndex)
        assertEquals(0, list.firstVisibleItemScrollOffset)
        assertTrue(player.level < 0.3f, "at ${player.level}")
    }

    @Test
    fun aNarrowRowPutsTheVolumeUnderneathAndAWideOneBesideTheTime() = runComposeUiTest {
        val setting = ClipVolumeSetting(MemoryTextStore())
        val width = MutableStateFlow(260)
        setContent {
            val w = width.collectAsState()
            Rows(setting, FakePlayer(), width = w.value)
        }
        fun bounds(label: String) = onNodeWithContentDescription(label).getBoundsInRoot()
        val bars = "Position in sound 1 of 1, 0:09"
        assertTrue(bounds(slider).top >= bounds(bars).bottom, "under the bars")
        assertTrue(bounds(slider).right - bounds(slider).left >= 100.dp, "wide enough to drag")
        assertTrue(bounds(bars).right - bounds(bars).left >= 90.dp, "bars not squashed: ${bounds(bars)}")
        onNodeWithText("0:00 / 0:09").assertExists()

        width.value = 560
        waitForIdle()
        assertTrue(bounds(slider).left > bounds(bars).right, "beside the time")
        assertTrue(bounds(slider).right <= 560.dp)
    }

    @Test
    fun noVolumeWhereItCannotBeSet() = runComposeUiTest {
        setContent { Rows(ClipVolumeSetting(MemoryTextStore()), FakePlayer(canSetVolume = false), null) }
        onNodeWithContentDescription(slider).assertDoesNotExist()
        onNodeWithContentDescription("Mute sounds").assertDoesNotExist()
    }

    /** Pictures of the row, narrow and wide, light and dark, beside the other screenshots. */
    @Test
    fun pictures() {
        val outDir = File(System.getProperty("screenshots.dir") ?: "build/screenshots").apply { mkdirs() }
        for ((label, width) in listOf("narrow" to 320, "wide" to 600)) {
            for (dark in listOf(false, true)) {
                val playing = FakePlayer().apply { state.value = SoundState(positionMs = 3_000, durationMs = 9_000, playing = true) }
                ImageComposeScene(width * 2, if (width < 440) 480 else 300, Density(2f)) {
                    AgentTheme(dark) {
                        Column(Modifier.fillMaxSize().background(AgentTheme.colors.surface).padding(16.dp)) {
                            Rows(ClipVolumeSetting(MemoryTextStore("0.65")), playing, width = width - 32, dark = dark)
                            Column(Modifier.padding(top = 6.dp)) {
                                Rows(ClipVolumeSetting(MemoryTextStore("0 1")), FakePlayer(), width = width - 32, dark = dark)
                            }
                        }
                    }
                }.use { scene ->
                    var t = 0L
                    repeat(6) {
                        scene.render(t)
                        t += 16_000_000L
                        Thread.sleep(40)
                    }
                    val png = scene.render(t).encodeToData(EncodedImageFormat.PNG) ?: error("could not encode")
                    File(outDir, "sound-volume-$label-${if (dark) "dark" else "light"}.png").writeBytes(png.bytes)
                }
            }
        }
    }
}
