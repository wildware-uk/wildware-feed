package dev.wildware.agents.app.feed

import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.flow.StateFlow

/**
 * How the composer's mic works on this device. A phone holds to talk; a computer, with a mouse,
 * clicks to start and clicks again to stop.
 */
class MicStyle(
    /** Click to start and click to stop, rather than hold to talk. */
    val clickToTalk: Boolean,
    /** The longest one recording runs before it stops by itself and is written down; null for no limit. */
    val maxSeconds: Int?,
) {
    companion object {
        /** A phone's: hold to talk, no limit of the app's own. */
        val Hold = MicStyle(clickToTalk = false, maxSeconds = null)
    }
}

val LocalMicStyle = staticCompositionLocalOf { MicStyle.Hold }

/** One speech model the owner can pick: its id, its name, how big it is and what it is good for. */
class SpeechModelChoice(val id: String, val name: String, val bytes: Long, val about: String)

/**
 * Where this device's speech models stand: the one picked, those already downloaded, the one
 * being fetched (with how far along it is, 0 to 1), and what last went wrong.
 */
data class SpeechModelState(
    val chosen: String,
    val onDisk: Set<String>,
    val downloading: String?,
    val progress: Float,
    val problem: String?,
)

/**
 * A computer's own speech-to-text: models that turn a voice note into words on the computer
 * itself, downloaded the first time they are needed. Null on phones, which use the system's own.
 */
interface SpeechModels {
    val choices: List<SpeechModelChoice>
    val state: StateFlow<SpeechModelState>

    /** Picks the model voice notes use from now on. It is downloaded the next time it is needed. */
    fun choose(id: String)

    /** Fetches the picked model now, rather than at the first voice note. */
    fun download()

    /** Removes a downloaded model from this device. */
    fun delete(id: String)
}

val LocalSpeechModels = staticCompositionLocalOf<SpeechModels?> { null }

/** "148 MB": a model's size, as the settings show it. */
fun megabytes(bytes: Long): String = "${(bytes + 500_000) / 1_000_000} MB"
