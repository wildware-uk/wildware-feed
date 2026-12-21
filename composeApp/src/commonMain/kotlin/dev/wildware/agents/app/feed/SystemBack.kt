package dev.wildware.agents.app.feed

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import dev.wildware.agents.app.design.AgentTheme
import kotlinx.coroutines.launch

/** One moment of the system's back swipe: how far the platform says it has gone (0 to 1), and where the finger is. */
class BackSwipe(val progress: Float, val touchX: Float)

/**
 * The platform's own back gesture. Android has predictive back. On the iPhone it is UIKit's
 * screen-edge pan, which Compose installs while a handler is enabled. Desktop has none.
 */
interface SystemBack {
    /**
     * The platform's gesture owns the left edge of the screen, so every left-edge swipe goes to it,
     * the feed's "open the drawer" included, and the app's own edge drag stands aside. True on the
     * iPhone. iOS holds back a touch that starts at the very edge of the screen, so a drag measured
     * by the app began too far in to count as an edge swipe, and nothing happened.
     */
    val ownsLeftEdge: Boolean

    /** While [enabled]: [onProgress] follows the swipe, then [onBack] (let go) or [onCancel] (slid back). */
    @Composable
    fun Handler(enabled: Boolean, onProgress: (BackSwipe) -> Unit, onCancel: () -> Unit, onBack: () -> Unit)
}

/** This platform's back gesture. */
internal expect val PlatformSystemBack: SystemBack

/** The back gesture the feed listens to. Tests provide a stand-in. */
val LocalSystemBack = staticCompositionLocalOf<SystemBack> { PlatformSystemBack }

/** How much of the screen's width the phone's projects drawer covers. */
internal const val DrawerWidthFraction = 0.84f

/** How far across a swipe has to be to go through when let go, as the app's own edge swipe has it. */
private const val CommitFraction = 1f / 3f

/** What a back swipe is doing, fixed when it starts so it can't change meaning halfway through. */
private enum class BackMode { Overlay, Composer, CloseDrawer, OpenDrawer, Thread, Skills, History, AllChannels }

/**
 * What system back does on the feed, topmost thing first. It closes the picture viewer, search or
 * a menu. It slides the projects drawer shut, or the phone thread away, under the finger, the same
 * motion as the app's own swipes. Where the platform owns the left edge (the iPhone), a swipe at
 * the feed itself opens the drawer under the finger. Otherwise it goes back to the channel or
 * thread the owner was on before (the feed's history, as Back does on a desktop). On a phone with
 * nowhere to go back to, a channel goes up to All channels, the app's top. From there, back is left
 * to the system (Android leaves the app).
 */
@Composable
internal fun FollowSystemBack(ui: FeedUi, widthPx: Float) {
    val system = LocalSystemBack.current
    val motion = AgentTheme.motion
    val scope = rememberCoroutineScope()
    val gesture = remember { arrayOfNulls<BackMode>(1) }
    // Past the commit point, for the tick as the finger crosses it either way.
    val past = remember { booleanArrayOf(false) }
    val haptics = LocalHapticFeedback.current
    // Android's own back gesture has its own feel; where the app owns the swipe (iPhone) it gives the feel.
    val feels = system.ownsLeftEdge

    fun modeNow(): BackMode? = when {
        ui.overlayOpen -> BackMode.Overlay
        // On the Skills page back steps out of it; on an iPhone's list the left edge still opens the drawer.
        ui.skillsOpen && ui.drawer.value == 0f && ui.phoneThread == null && (ui.skillDraft != null || ui.state.skills.open != null || !system.ownsLeftEdge) -> BackMode.Skills
        // The open message box closes before the screen under it moves; what was written stays.
        ui.composerOpen -> BackMode.Composer
        ui.drawer.value > 0f -> BackMode.CloseDrawer
        ui.phoneThread != null -> BackMode.Thread
        system.ownsLeftEdge && ui.isPhone -> BackMode.OpenDrawer
        // Somewhere to go back to (another channel, a thread): there, before back leaves the app.
        ui.canGoBack -> BackMode.History
        // A channel the app opened on: back goes up to every channel's feed before it leaves the app.
        ui.isPhone && ui.place.project != null -> BackMode.AllChannels
        else -> null
    }

    // The finger's place where the platform reports it (UIKit); otherwise the platform's own progress.
    fun BackSwipe.across(width: Float): Float =
        (if (system.ownsLeftEdge) touchX / width.coerceAtLeast(1f) else progress).coerceIn(0f, 1f)

    fun finish(mode: BackMode?, back: Boolean) {
        gesture[0] = null
        past[0] = false
        if (back && feels && mode != null && mode != BackMode.Overlay && mode != BackMode.Composer && mode != BackMode.Skills && mode != BackMode.History && mode != BackMode.AllChannels) haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
        when (mode) {
            BackMode.Overlay -> if (back) ui.closeTopOverlay()
            BackMode.Skills -> if (back) ui.skillsBack()
            BackMode.Composer -> if (back) ui.closeComposer()
            BackMode.CloseDrawer -> scope.launch { ui.drawer.settle(!back, motion.settle()) }
            BackMode.OpenDrawer -> scope.launch { ui.drawer.settle(back, motion.settle()) }
            BackMode.Thread -> scope.launch {
                ui.threadBack.settle(back, motion.settle())
                if (back) {
                    ui.phoneThreadOpen = false
                    ui.threadBack.snap(false)
                }
            }
            BackMode.History -> if (back) ui.goBack()
            BackMode.AllChannels -> if (back) {
                ui.showAll()
                // Up, not a step: All channels becomes the start, so back from it leaves the app
                // rather than going round to the channel again.
                ui.history.replace(ui.place)
                ui.browser?.replace(ui.place)
                ui.noteHistory()
            }
            null -> Unit
        }
    }

    system.Handler(
        enabled = gesture[0] != null || modeNow() != null,
        onProgress = { swipe ->
            val mode = gesture[0] ?: modeNow().also { gesture[0] = it }
            val across = when (mode) {
                BackMode.CloseDrawer -> swipe.progress.also { ui.drawer.value = 1f - it }
                BackMode.OpenDrawer -> swipe.across(widthPx * DrawerWidthFraction).also { ui.drawer.value = it }
                BackMode.Thread -> swipe.across(widthPx).also { ui.threadBack.value = it }
                BackMode.Overlay, BackMode.Composer, BackMode.Skills, BackMode.History, BackMode.AllChannels, null -> null
            }
            if (feels && across != null && (across >= CommitFraction) != past[0]) {
                past[0] = !past[0]
                haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
            }
        },
        onCancel = { finish(gesture[0], back = false) },
        onBack = { finish(gesture[0] ?: modeNow(), back = true) },
    )
}
