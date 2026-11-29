package dev.wildware.agents.app.voice

import dev.wildware.agents.VoiceNote
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min

/** The sound whisper.cpp takes: 16 kHz, one channel, as floats from -1 to 1. */
object AudioSamples {
    const val Rate = 16_000

    /** A recording stops by itself after this long: about two minutes. */
    const val MaxSeconds = 120

    /**
     * Turns [length] bytes of 16-bit signed PCM, [channels] channels at [rate] Hz, into whisper's
     * samples: the channels mixed into one, then resampled to 16 kHz. A trailing half frame is dropped.
     */
    fun toWhisper(bytes: ByteArray, length: Int, rate: Int, channels: Int, bigEndian: Boolean = false): FloatArray {
        require(channels >= 1 && rate > 0)
        val frames = length / (2 * channels)
        val mono = FloatArray(frames)
        for (frame in 0 until frames) {
            var sum = 0f
            for (channel in 0 until channels) {
                val at = (frame * channels + channel) * 2
                val lo = bytes[if (bigEndian) at + 1 else at].toInt() and 0xff
                val hi = bytes[if (bigEndian) at else at + 1].toInt()
                sum += ((hi shl 8) or lo).toShort() / 32768f
            }
            mono[frame] = sum / channels
        }
        return resample(mono, rate)
    }

    /** [samples] at [rate] Hz, at 16 kHz instead: averaged over each output step going down, interpolated going up. */
    fun resample(samples: FloatArray, rate: Int): FloatArray {
        if (rate == Rate || samples.isEmpty()) return samples
        val outLength = (samples.size.toLong() * Rate / rate).toInt()
        val step = rate.toDouble() / Rate
        val out = FloatArray(outLength)
        if (step > 1) {
            // Going down: average what each output sample stands for, so high sounds don't fold back in.
            for (i in 0 until outLength) {
                val from = floor(i * step).toInt()
                val to = min(samples.size, floor((i + 1) * step).toInt().coerceAtLeast(from + 1))
                var sum = 0f
                for (j in from until to) sum += samples[j]
                out[i] = sum / (to - from)
            }
        } else {
            for (i in 0 until outLength) {
                val at = i * step
                val j = floor(at).toInt()
                val next = min(j + 1, samples.size - 1)
                val t = (at - j).toFloat()
                out[i] = samples[j] * (1 - t) + samples[next] * t
            }
        }
        return out
    }

    /** How long [samples] (at 16 kHz) last. */
    fun seconds(samples: FloatArray): Double = samples.size.toDouble() / Rate

    /** Long enough to be something said, rather than a click on the button. */
    fun isLongEnough(samples: FloatArray): Boolean = VoiceNote.isLongEnough(seconds(samples))

    /**
     * Nothing at all came in: every sample is (all but) zero. A real microphone always picks up a
     * little noise, so this is a microphone the system won't let the app hear (macOS and Windows
     * hand over silence then), or one that is switched off.
     */
    fun isSilent(samples: FloatArray): Boolean = samples.all { abs(it) < 1f / 32768 * 2 }

    private val nonSpeech = Regex("\\[[^\\]]*]|\\([^)]*\\)|\\*[^*]*\\*")

    /**
     * whisper.cpp's words, tidied: what it writes for sounds rather than speech (`[BLANK_AUDIO]`,
     * `(music)`) taken out, then one paragraph. Null when no words are left.
     */
    fun transcript(raw: String): String? = VoiceNote.text(listOf(raw.replace(nonSpeech, " ")))
}
