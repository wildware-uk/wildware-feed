package dev.wildware.agents.app.voice

import dev.wildware.agents.MemoryTextStore
import java.io.File
import java.io.IOException
import java.io.InputStream
import javax.sound.sampled.AudioSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * The real thing, by hand only: downloads the tiny model from the model host (cut off part way
 * first, to check it carries on), then writes down a WAV with whisper.cpp. Set WHISPER_CHECK_DIR
 * to an empty folder and WHISPER_CHECK_WAV to a short recording of speech; otherwise it does nothing.
 */
class WhisperRealRunTest {
    @Test
    fun aRealModelWritesDownARealRecording() {
        val dir = System.getenv("WHISPER_CHECK_DIR")?.let(::File) ?: return
        val wav = System.getenv("WHISPER_CHECK_WAV")?.let(::File) ?: return
        val http = HttpModelSource()
        // Stops after 5 MB, as a dropped connection would.
        val cut = ModelSource { url, from ->
            val real = http.open(url, from)
            ModelDownload(object : InputStream() {
                var left = 5_000_000
                override fun read(): Int = if (left-- <= 0) throw IOException("cut off") else real.body.read()
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (left <= 0) throw IOException("cut off")
                    val n = real.body.read(b, off, minOf(len, left))
                    if (n > 0) left -= n
                    return n
                }
                override fun close() = real.body.close()
            }, real.resumed)
        }
        val chosen = MemoryTextStore("tiny")
        runBlocking {
            assertFailsWith<ModelProblem> { SpeechModelStore(dir, chosen, cut, listOf(WhisperModel.Tiny)).ready() }
            val part = File(dir, "ggml-tiny.bin.part").length()
            println("cut off at $part bytes")
            assertTrue(part in 1..5_000_000)
            val started = System.currentTimeMillis()
            val model = SpeechModelStore(dir, chosen, http, listOf(WhisperModel.Tiny)).ready()
            println("resumed and checked in ${System.currentTimeMillis() - started} ms: ${model.length()} bytes")
            assertEquals(WhisperModel.Tiny.bytes, model.length())

            val stream = AudioSystem.getAudioInputStream(wav)
            val format = stream.format
            val bytes = stream.readAllBytes()
            val samples = AudioSamples.toWhisper(bytes, bytes.size, format.sampleRate.toInt(), format.channels, format.isBigEndian)
            val writing = System.currentTimeMillis()
            val words = AudioSamples.transcript(WhisperEngine.transcribe(model, samples))
            println("${AudioSamples.seconds(samples)} s of sound written down in ${System.currentTimeMillis() - writing} ms: $words")
            assertTrue(!words.isNullOrBlank())
        }
    }
}
