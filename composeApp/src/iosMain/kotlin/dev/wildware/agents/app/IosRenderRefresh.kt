package dev.wildware.agents.app

import dev.wildware.agents.app.feed.AppNavigator
import org.jetbrains.skia.Graphics
import platform.Foundation.NSDate
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.timeIntervalSince1970
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationState
import platform.UIKit.UIApplicationWillEnterForegroundNotification

/*
 * The phone's side of [RenderRefreshPolicy]. [MainViewController] reports each screen it builds and
 * each frame it draws, with whether the app was in the background then. `AgentsApp.swift` calls the
 * rest when the app goes to the background and becomes active again, and rebuilds the screen when
 * [renderRefreshOnReturn] says so, calling [renderRefreshRebuilding] just before it does.
 */

private val renderRefresh = RenderRefreshPolicy()

private fun nowMs(): Long = (NSDate().timeIntervalSince1970 * 1000).toLong()

/** Set by [renderRefreshRebuilding], used up by [renderRefreshNewScreen]. */
private var replayOnNewScreen = false

/**
 * Whether the app is in the background: from didEnterBackground until willEnterForeground, the same
 * span in which Compose stops its own frame loop and [BackgroundDrawPause] hides the screen. Until
 * the first of those, what UIKit says. Main thread only.
 */
private var backgroundNow: Boolean? = null

internal fun appInBackground(): Boolean =
    backgroundNow ?: (UIApplication.sharedApplication.applicationState == UIApplicationState.UIApplicationStateBackground)

private var watching = false

/** Follows the app in and out of the background, for [appInBackground] and [BackgroundDrawPause]. */
private fun watchAppState() {
    if (watching) return
    watching = true
    val center = NSNotificationCenter.defaultCenter
    val main = NSOperationQueue.mainQueue
    center.addObserverForName(UIApplicationDidEnterBackgroundNotification, null, main) { _ ->
        backgroundNow = true
        BackgroundDrawPause.pause()
    }
    // WillEnterForeground is the earliest the app may draw again. DidBecomeActive as well, in case
    // the app comes to the front without it, as a launch may.
    center.addObserverForName(UIApplicationWillEnterForegroundNotification, null, main) { _ ->
        backgroundNow = false
        BackgroundDrawPause.resume()
    }
    center.addObserverForName(UIApplicationDidBecomeActiveNotification, null, main) { _ ->
        backgroundNow = false
        BackgroundDrawPause.resume()
    }
}

/** [MainViewController] is building a screen. */
internal fun renderRefreshScreenBuilt() {
    watchAppState()
    renderRefresh.screenBuilt(nowMs(), appInBackground())
}

/** The screen is drawing a frame (Compose draws on the main thread). */
internal fun renderRefreshDrew() = renderRefresh.drew(appInBackground())

/** The app went to the background. */
fun renderRefreshLeft(navigator: AppNavigator) {
    renderRefresh.left(nowMs())
    navigator.newTrip()
}

/** The app is active again. True means the shell should rebuild the screen now. */
fun renderRefreshOnReturn(): Boolean = renderRefresh.returned(nowMs())

/** Closes the live screen's model; set by each new screen ([renderRefreshScreenOpened]). */
private var closeLiveScreen: (() -> Unit)? = null

/** A screen has its model: [close] is how [renderRefreshRebuilding] ends it. */
internal fun renderRefreshScreenOpened(close: () -> Unit) {
    closeLiveScreen = close
}

/**
 * The shell is about to rebuild the screen. The old screen stops taking notification taps and
 * invites, and its model closes here rather than waiting for the screen to be disposed, which may
 * never happen; the new model opens its team only once the old one has settled. Skia's shared cache
 * of drawn letters is emptied too.
 */
fun renderRefreshRebuilding(navigator: AppNavigator) {
    navigator.nextGeneration()
    closeLiveScreen?.invoke()
    closeLiveScreen = null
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
