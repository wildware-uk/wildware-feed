package dev.wildware.agents.app.sound

import dev.wildware.agents.app.resources.Res
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.ExperimentalResourceApi
import platform.AVFAudio.AVAudioPlayer
import platform.Foundation.NSData
import platform.Foundation.create

/**
 * AVAudioPlayer, two preloaded per sound so a sound can overlap itself. The app's audio is
 * "ambient" ([IosAudio]): it mixes with the owner's music rather than stopping it, and the silent
 * switch silences it. That is checked before every sound, as a video or voice note may have changed
 * it. A critical sound plays through the silent switch, still mixed with what else plays.
 * Everything runs on the main thread, where AVFoundation wants it, and none of it waits there.
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalResourceApi::class)
class IosSoundPlayer : SoundPlayer {
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val players = HashMap<Sound, List<AVAudioPlayer>>()

    init {
        main.launch {
            IosAudio.settle()
            for (sound in Sound.entries) {
                val bytes = runCatching { Res.readBytes(sound.resource) }.getOrNull() ?: continue
                val data = bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }
                players[sound] = List(2) { AVAudioPlayer(data = data, error = null) }.filterNotNull().onEach { it.prepareToPlay() }
            }
        }
    }

    override fun play(sound: Sound) {
        main.launch {
            val choices = players[sound] ?: return@launch
            val player = choices.firstOrNull { !it.playing } ?: choices.first()
            if (!IosAudio.settle()) return@launch
            // While a video or voice note plays through the silent switch, an ordinary sound would too.
            if (!sound.critical && !IosAudio.claims.ordinarySoundsPlay) return@launch
            val loud = if (sound.critical) IosAudio.claims.claim(AudioMode.LoudMixed) else null
            try {
                player.stop()
                player.currentTime = 0.0
                player.play()
                if (loud != null) delay((player.duration * 1000).toLong() + 300)
            } finally {
                loud?.release()
            }
        }
    }
}
