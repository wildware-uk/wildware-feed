package dev.wildware.agents.app

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.uikit.OnFocusBehavior
import androidx.compose.ui.window.ComposeUIViewController
import dev.wildware.agents.app.feed.AppNavigator
import dev.wildware.agents.app.feed.rememberSystemSafeArea
import dev.wildware.agents.app.session.SessionStore
import dev.wildware.agents.app.feed.FilePicker
import dev.wildware.agents.app.feed.VoiceInput
import dev.wildware.agents.app.session.iosPlatform
import platform.UIKit.UIViewController

/**
 * What the SwiftUI app embeds to show the Compose app. Swift passes a [SessionStore] backed by
 * the Keychain, so the device key never sits in a plain file, and [dataDir], a folder in the app
 * group for read marks. Swift keeps [navigator] to open cards from notifications,
 * widgets, search and Siri. [outboxDir] is the outbox the extensions share. [photoPicker] attaches
 * photos and videos (none means no paperclip), [documentPicker] any file from Files, [cameraPicker]
 * takes a photo (none where there is no camera); [voiceInput]
 * records the mic's voice notes. [sample]
 * shows made-up data for screenshots, and never signs in.
 */
@OptIn(ExperimentalComposeUiApi::class)
fun MainViewController(
    sessions: SessionStore,
    dataDir: String,
    navigator: AppNavigator,
    sample: Boolean,
    outboxDir: String,
    photoPicker: FilePicker? = null,
    documentPicker: FilePicker? = null,
    cameraPicker: FilePicker? = null,
    voiceInput: VoiceInput? = null,
): UIViewController {
    renderRefreshNewScreen(navigator)
    renderRefreshScreenBuilt()
    // The screen can be rebuilt while the app runs: unsent words are kept past it.
    navigator.keepsDrafts = true
    val platform = iosPlatform(sessions, dataDir, outboxDir, photoPicker, documentPicker, cameraPicker, voiceInput)
    val controller = ComposeUIViewController(
        configure = {
            // The screens move their own text boxes above the keyboard, through the safe area below.
            onFocusBehavior = OnFocusBehavior.DoNothing
            // Off: all drawing stays on the main thread. Encoding frames on a thread of its own is
            // experimental, and a suspect in the blank-letters bug (JetBrains CMP-5978, see
            // RenderRefreshPolicy.kt). With it off, that bug has one cause fewer to look at.
            // renderRefreshDrew (IosRenderRefresh.kt) counts only frames drawn on the main thread, so
            // turning this back on stops it counting.
            parallelRendering = false
        },
    ) {
        // One safe area for the app's life. The keyboard moves its bottom every frame while it
        // slides; only the padding that reads it moves, nothing redraws.
        val safeArea = rememberSystemSafeArea()
        // Tells RenderRefreshPolicy whenever the screen draws, so a frame drawn long into a trip in the
        // background gets the screen rebuilt on the way back. Reading the redraw count makes each
        // return from the background draw the whole screen afresh.
        val root = Modifier.fillMaxSize().drawWithContent {
            BackgroundDrawPause.redraws.intValue
            renderRefreshDrew()
            drawContent()
        }
        Box(root, propagateMinConstraints = true) {
            if (sample) AgentsPreview(safeArea = safeArea) else AgentsApp(platform, safeArea = safeArea, navigator = navigator, onClose = ::renderRefreshScreenOpened)
        }
    }
    // Hidden while the app is in the background, so Compose can't draw there.
    BackgroundDrawPause.attach(controller.view)
    return controller
}
