package dev.wildware.agents.app

/**
 * Decides when the iPhone app should throw its screen away and build a new one on the way back from
 * the background.
 *
 * Why: Compose for iOS has a known, unfixed bug (JetBrains CMP-5978). After a long time in the
 * background, often with heavy memory or camera use by other apps meanwhile, the GPU's store of
 * letter shapes goes bad. Layout and icons still draw, but every letter is blank until the app is
 * killed. A new screen gets a new GPU context with an empty store. It is a workaround, not a fix.
 *
 * The cost is what only the screen holds: the open channel and thread, and words typed but not sent.
 * The sign-in and whatever waits in the outbox are saved on the phone and survive. So the screen is
 * rebuilt only after [awayThresholdMs] or more away; a quick trip to another app keeps it.
 *
 * Plain logic so it can be tested off the phone; `IosRenderRefresh.kt` feeds it the clock and
 * `AgentsApp.swift` does the rebuild.
 */
class RenderRefreshPolicy(private val awayThresholdMs: Long = DefaultAwayThresholdMs) {
    private var leftAtMs: Long? = null

    /** The app went to the background at [nowMs]. */
    fun left(nowMs: Long) {
        leftAtMs = nowMs
    }

    /** The app is back on screen at [nowMs]. True means rebuild the screen. Answers once per trip. */
    fun returned(nowMs: Long): Boolean {
        val leftAt = leftAtMs ?: return false
        leftAtMs = null
        return nowMs - leftAt >= awayThresholdMs
    }

    companion object {
        /** Ten minutes: long enough that a quick check of another app keeps the screen as it was. */
        const val DefaultAwayThresholdMs: Long = 10 * 60 * 1000L
    }
}
