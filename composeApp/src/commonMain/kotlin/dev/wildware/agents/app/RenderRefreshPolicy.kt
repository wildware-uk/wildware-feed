package dev.wildware.agents.app

/**
 * Decides when the iPhone app should throw its screen away and build a new one as it comes back to
 * the front.
 *
 * Why: Compose for iOS has a known, unfixed bug (JetBrains CMP-5978). Every letter can draw blank,
 * while layout and icons still show, until the app is killed. The best explanation so far: Compose
 * draws while the app is in the background, iOS does not let that work reach the graphics chip, and
 * Skia (Compose's drawing engine) still believes the letter shapes it sent arrived. A new screen gets
 * a new graphics context with nothing cached, so its letters draw again.
 *
 * The real fix is not drawing in the background at all (`BackgroundDrawPause.kt`). This is the safety
 * net behind it. The screen is rebuilt on its way back to the front when:
 * - it was built while the app was in the background and stayed there [backgroundBuildMs] or more
 *   (iOS can start the app in the background for a push, a fetch or a prewarm). The wait is there
 *   because a normal launch may count as "background" for a moment before its window comes up;
 * - it drew anything while the app was in the background;
 * - the app was away [awayThresholdMs] or more. The oldest rule, kept as a backstop for whatever
 *   the first two miss.
 *
 * The cost is what only the screen holds: the open channel, thread and scroll position. Words typed
 * but not sent, the sign-in and the outbox all survive.
 *
 * Plain logic so it can be tested off the phone; `IosRenderRefresh.kt` feeds it the clock and the
 * app's state, and `AgentsApp.swift` does the rebuild.
 */
class RenderRefreshPolicy(
    private val awayThresholdMs: Long = DefaultAwayThresholdMs,
    private val backgroundBuildMs: Long = DefaultBackgroundBuildMs,
) {
    private var leftAtMs: Long? = null
    private var builtInBackgroundAtMs: Long? = null
    private var drewInBackground = false

    /** A new screen was built at [nowMs]. It replaces the old one, so what the old one did is forgotten. */
    fun screenBuilt(nowMs: Long, inBackground: Boolean) {
        builtInBackgroundAtMs = if (inBackground) nowMs else null
        drewInBackground = false
    }

    /** The screen drew a frame. Drawing while [inBackground] may have left its letters blank. */
    fun drew(inBackground: Boolean) {
        if (inBackground) drewInBackground = true
    }

    /** The app went to the background at [nowMs]. */
    fun left(nowMs: Long) {
        leftAtMs = nowMs
    }

    /**
     * The app is back on screen at [nowMs]. True means rebuild the screen. Answers once: everything
     * it knew is used up, even if the shell decides not to rebuild this time.
     */
    fun returned(nowMs: Long): Boolean {
        val longAway = leftAtMs?.let { nowMs - it >= awayThresholdMs } ?: false
        val builtInBackground = builtInBackgroundAtMs?.let { nowMs - it >= backgroundBuildMs } ?: false
        val rebuild = longAway || builtInBackground || drewInBackground
        leftAtMs = null
        builtInBackgroundAtMs = null
        drewInBackground = false
        return rebuild
    }

    companion object {
        /** Ten minutes: long enough that a quick check of another app keeps the screen as it was. */
        const val DefaultAwayThresholdMs: Long = 10 * 60 * 1000L

        /** Five seconds: far longer than a normal launch takes to come to the front. */
        const val DefaultBackgroundBuildMs: Long = 5 * 1000L
    }
}
