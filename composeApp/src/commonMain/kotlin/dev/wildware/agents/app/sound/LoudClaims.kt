package dev.wildware.agents.app.sound

/**
 * How the phone's sound is set for the app. [Quiet] follows the silent switch and mixes with the
 * owner's music: every ordinary sound plays this way. [LoudMixed] plays through the switch, still
 * mixed: a critical sound. [Loud] plays through the switch and takes over: a video or voice note.
 */
enum class AudioMode { Quiet, LoudMixed, Loud }

/**
 * Who needs the app's sound loud right now. A video or voice note [claim]s [AudioMode.Loud] only
 * while it plays, a critical sound [AudioMode.LoudMixed] only while it sounds; each gives its claim
 * back when done, and the last one back returns the app to [AudioMode.Quiet]. [apply] sets the
 * phone to each new mode. Used from one thread only (the iPhone's main thread).
 */
class LoudClaims(private val apply: (AudioMode) -> Unit) {
    private val held = mutableListOf<Claim>()

    /** The loudest mode anyone holds now. */
    val mode: AudioMode get() = held.maxOfOrNull { it.mode } ?: AudioMode.Quiet

    /**
     * Whether an ordinary sound may play now. Only in [AudioMode.Quiet]: while something plays
     * loud, an ordinary sound would ring through the silent switch with it.
     */
    val ordinarySoundsPlay: Boolean get() = mode == AudioMode.Quiet

    fun claim(mode: AudioMode): Claim {
        val before = this.mode
        val claim = Claim(mode)
        held += claim
        changed(before)
        return claim
    }

    private fun changed(before: AudioMode) {
        if (mode != before) apply(mode)
    }

    /** One hold on a loud mode. Giving it back twice is fine. */
    inner class Claim internal constructor(val mode: AudioMode) {
        fun release() {
            val before = this@LoudClaims.mode
            if (held.remove(this)) changed(before)
        }
    }
}
