package dev.wildware.agents.app.sound

import kotlinx.cinterop.ExperimentalForeignApi
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryAmbient
import platform.AVFAudio.AVAudioSessionCategoryOptionMixWithOthers
import platform.AVFAudio.AVAudioSessionCategoryPlayAndRecord
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.AVAudioSessionCategoryRecord
import platform.AVFAudio.setActive

/**
 * The phone's one audio session, shared by the app's sounds, its videos and its voice notes. It is
 * "ambient" (follows the silent switch, mixes with music) unless something holds it loud ([claims]):
 * a video or voice note while it plays, a critical sound while it sounds. A voice note being
 * recorded is never disturbed ([shouldSetAudio]). Main thread only.
 */
@OptIn(ExperimentalForeignApi::class)
object IosAudio {
    val claims = LoudClaims { mode -> if (shouldSetAudio(mode, current(), changed = true)) set(mode) }

    private fun current(): AudioCategory = when (AVAudioSession.sharedInstance().category) {
        AVAudioSessionCategoryAmbient -> AudioCategory.Ambient
        AVAudioSessionCategoryPlayback -> AudioCategory.Playback
        AVAudioSessionCategoryRecord, AVAudioSessionCategoryPlayAndRecord -> AudioCategory.Recording
        else -> AudioCategory.Other
    }

    private fun set(mode: AudioMode) {
        val session = AVAudioSession.sharedInstance()
        when (mode) {
            AudioMode.Quiet -> session.setCategory(AVAudioSessionCategoryAmbient, error = null)
            AudioMode.LoudMixed -> {
                session.setCategory(AVAudioSessionCategoryPlayback, withOptions = AVAudioSessionCategoryOptionMixWithOthers, error = null)
                session.setActive(true, error = null)
            }
            AudioMode.Loud -> session.setCategory(AVAudioSessionCategoryPlayback, error = null)
        }
    }

    /**
     * Puts the session back to what [claims] wants, in case something else changed it (a voice note
     * that finished recording calls this too). False while a voice note is being recorded: the
     * microphone has it then, and the app plays nothing.
     */
    fun settle(): Boolean {
        val current = current()
        if (current == AudioCategory.Recording) return false
        val mode = claims.mode
        if (shouldSetAudio(mode, current, changed = false)) set(mode)
        return true
    }
}
