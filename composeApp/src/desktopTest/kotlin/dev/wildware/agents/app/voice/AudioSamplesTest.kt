package dev.wildware.agents.app.voice

import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Turning the microphone's bytes into whisper's 16 kHz mono floats, and tidying its words. */
class AudioSamplesTest {
    private fun le(vararg samples: Int) = ByteArray(samples.size * 2).also { b ->
        samples.forEachIndexed { i, s ->
            b[i * 2] = (s and 0xff).toByte()
            b[i * 2 + 1] = (s shr 8 and 0xff).toByte()
        }
    }

    @Test
    fun littleEndianSamplesBecomeFloats() {
        val out = AudioSamples.toWhisper(le(0, 16384, -32768, 32767), 8, 16_000, 1)
        assertEquals(listOf(0f, 0.5f, -1f, 32767 / 32768f), out.toList())
    }

    @Test
    fun bigEndianSamplesAreReadToo() {
        val bytes = byteArrayOf(0x40, 0x00)
        assertEquals(listOf(0.5f), AudioSamples.toWhisper(bytes, 2, 16_000, 1, bigEndian = true).toList())
    }

    @Test
    fun stereoIsMixedIntoOneChannel() {
        val out = AudioSamples.toWhisper(le(16384, 0, -16384, -16384), 8, 16_000, 2)
        assertEquals(listOf(0.25f, -0.5f), out.toList())
    }

    @Test
    fun aTrailingHalfFrameIsDropped() {
        assertEquals(1, AudioSamples.toWhisper(le(1, 2, 3), 5, 16_000, 2).size)
    }

    @Test
    fun fortyEightKilohertzComesDownToSixteen() {
        val second = FloatArray(48_000) { sin(it * 2 * Math.PI * 440 / 48_000).toFloat() }
        val out = AudioSamples.resample(second, 48_000)
        assertEquals(16_000, out.size)
        // Still the same 440 Hz tone: each output is the three inputs around 3i + 1, averaged.
        for (i in 100 until 200) assertTrue(abs(out[i] - sin((3 * i + 1) * 2 * Math.PI * 440 / 48_000).toFloat()) < 0.01f, "at $i")
    }

    @Test
    fun aSteadyLevelStaysSteadyAt44100() {
        val out = AudioSamples.resample(FloatArray(44_100) { 0.3f }, 44_100)
        assertEquals(16_000, out.size)
        assertTrue(out.all { abs(it - 0.3f) < 1e-5f })
    }

    @Test
    fun eightKilohertzGoesUpToSixteen() {
        val out = AudioSamples.resample(floatArrayOf(0f, 1f, 0f, -1f), 8_000)
        assertEquals(listOf(0f, 0.5f, 1f, 0.5f, 0f, -0.5f, -1f, -1f), out.toList())
    }

    @Test
    fun silenceIsSpottedButQuietNoiseIsNot() {
        assertTrue(AudioSamples.isSilent(FloatArray(16_000)))
        assertFalse(AudioSamples.isSilent(FloatArray(16_000) { if (it % 7 == 0) 0.002f else 0f }))
    }

    @Test
    fun tooShortIsUnderSixTenthsOfASecond() {
        assertFalse(AudioSamples.isLongEnough(FloatArray(9_000)))
        assertTrue(AudioSamples.isLongEnough(FloatArray(10_000)))
    }

    @Test
    fun soundMarksAreTakenOutOfTheWords() {
        assertEquals("Ship it on Friday.", AudioSamples.transcript(" [BLANK_AUDIO] Ship it  (music) on Friday. *cough*"))
        assertNull(AudioSamples.transcript(" [BLANK_AUDIO]"))
        assertNull(AudioSamples.transcript("   "))
    }
}
