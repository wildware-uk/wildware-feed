package dev.wildware.agents.app

import dev.wildware.agents.app.feed.AppNavigator
import org.jetbrains.skia.Graphics
import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970

/*
 * The Swift shell's side of [RenderRefreshPolicy]. `AgentsApp.swift` calls these when the app goes
 * to the background and becomes active again, and rebuilds the screen when [renderRefreshOnReturn]
 * says so, calling [renderRefreshRebuilding] just before it does.
 */

private val renderRefresh = RenderRefreshPolicy()

private fun nowMs(): Long = (NSDate().timeIntervalSince1970 * 1000).toLong()

/** Set by [renderRefreshRebuilding], used up by [renderRefreshNewScreen]. */
private var replayOnNewScreen = false

/** The app went to the background. */
fun renderRefreshLeft(navigator: AppNavigator) {
    renderRefresh.left(nowMs())
    navigator.newTrip()
}

/** The app is active again. True means the shell should rebuild the screen now. */
fun renderRefreshOnReturn(): Boolean = renderRefresh.returned(nowMs())

/** The shell is about to rebuild the screen: empty Skia's shared cache of drawn letters too. */
fun renderRefreshRebuilding() {
    Graphics.purgeFontCache()
    replayOnNewScreen = true
}

/**
 * [MainViewController] is making a screen. After a rebuild, a notification tap the old screen already
 * took on the way back is offered again, so it isn't lost with that screen.
 */
internal fun renderRefreshNewScreen(navigator: AppNavigator) {
    if (!replayOnNewScreen) return
    replayOnNewScreen = false
    navigator.replayThisTrip()
}
