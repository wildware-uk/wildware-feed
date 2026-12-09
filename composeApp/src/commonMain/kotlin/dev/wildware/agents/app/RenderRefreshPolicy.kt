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
 * - it drew while the app was in the background, [backgroundDrawMs] or more after the app left. A
 *   draw soon after leaving is iOS taking the app-switcher picture, which is harmless, and a
 *   rebuild then would lose the open thread on every quick switch between apps;
 * - the app was away [awayThresholdMs] or more. The oldest rule, kept as a backstop for whatever
 *   the first two miss.
 *
 * The first two stay until a new screen is built, so a rebuild skipped once (a picker was open) is
 * asked for again the next time the app comes from the background. They are acted on only then: the
 * app also becomes active again after Control Centre, Face ID or a permission prompt, and a rebuild
 * there would lose the open thread mid-use. A long trip away is used up when the app comes back,
 * rebuilt or not.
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
    private val backgroundDrawMs: Long = DefaultBackgroundDrawMs,
) {
    /** Why the screen should be rebuilt. */
    enum class Reason { DrewInBackground, BuiltInBackground, LongAway }

    private var leftAtMs: Long? = null
    private var builtInBackgroundAtMs: Long? = null
    private var drewInBackground = false
    private var fromBackground = false

    /** A new screen was built at [nowMs]. It replaces the old one, so what the old one did is forgotten. */
    fun screenBuilt(nowMs: Long, inBackground: Boolean) {
        builtInBackgroundAtMs = if (inBackground) nowMs else null
        drewInBackground = false
        // Built in the background: its first time active is a coming forward, as after willEnterForeground.
        if (inBackground) fromBackground = true
    }

    /** The app is leaving the background (willEnterForeground). */
    fun comingForward() {
        fromBackground = true
    }

    /**
     * The screen drew a frame at [nowMs]. Counts only while [inBackground], after the app really left
     * ([left]), and [backgroundDrawMs] or more after that. True the first time a draw counts.
     */
    fun drew(nowMs: Long, inBackground: Boolean): Boolean {
        if (!inBackground || drewInBackground) return false
        val left = leftAtMs ?: return false
        if (nowMs - left < backgroundDrawMs) return false
        drewInBackground = true
        return true
    }

    /** The app went to the background at [nowMs]. */
    fun left(nowMs: Long) {
        leftAtMs = nowMs
    }

    /** The app is back on screen at [nowMs]. A reason means rebuild the screen; null means keep it. */
    fun returned(nowMs: Long): Reason? {
        val away = leftAtMs?.let { nowMs - it }
        leftAtMs = null
        val fromBackground = this.fromBackground
        this.fromBackground = false
        // Came to the front in time: a normal launch, and the screen is fine.
        builtInBackgroundAtMs?.let { if (fromBackground && nowMs - it < backgroundBuildMs) builtInBackgroundAtMs = null }
        return when {
            fromBackground && drewInBackground -> Reason.DrewInBackground
            fromBackground && builtInBackgroundAtMs != null -> Reason.BuiltInBackground
            away != null && away >= awayThresholdMs -> Reason.LongAway
            else -> null
        }
    }

    companion object {
        /** Ten minutes: long enough that a quick check of another app keeps the screen as it was. */
        const val DefaultAwayThresholdMs: Long = 10 * 60 * 1000L

        /** Five seconds: far longer than a normal launch takes to come to the front. */
        const val DefaultBackgroundBuildMs: Long = 5 * 1000L

        /** A minute: well past the app-switcher picture iOS takes as the app leaves. */
        const val DefaultBackgroundDrawMs: Long = 60 * 1000L
    }
}
