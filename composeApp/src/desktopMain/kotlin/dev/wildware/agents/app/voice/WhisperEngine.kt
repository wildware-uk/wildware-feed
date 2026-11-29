package dev.wildware.agents.app.voice

import io.github.givimad.whisperjni.WhisperFullParams
import io.github.givimad.whisperjni.WhisperJNI
import io.github.givimad.whisperjni.WhisperSamplingStrategy
import java.io.File
import java.io.IOException

/** Turns 16 kHz samples into words with a model file. Blocking: call it off the main thread. */
fun interface SpeechEngine {
    fun transcribe(model: File, samples: FloatArray): String
}

/**
 * whisper.cpp, through whisper-jni, which carries its native libraries for macOS (Apple silicon and
 * Intel), Windows x64 and Linux x64. The model is loaded for each note and freed after, so the app
 * holds no extra memory between notes. One note at a time.
 */
object WhisperEngine : SpeechEngine {
    private var whisper: WhisperJNI? = null

    /** Whether whisper-jni has native libraries for this computer. */
    fun supported(os: String = System.getProperty("os.name").orEmpty(), arch: String = System.getProperty("os.arch").orEmpty()): Boolean {
        val o = os.lowercase()
        val a = arch.lowercase()
        val x64 = a == "amd64" || a == "x86_64"
        val arm64 = a == "aarch64" || a == "arm64"
        return when {
            "mac" in o -> x64 || arm64
            "win" in o -> x64
            "linux" in o -> x64 || arm64
            else -> false
        }
    }

    private fun loaded(): WhisperJNI = whisper ?: run {
        try {
            WhisperJNI.loadLibrary()
        } catch (e: Throwable) {
            throw IOException("the speech engine didn't load on this computer (${e.message ?: e::class.simpleName})", e)
        }
        WhisperJNI().also { whisper = it }
    }

    @Synchronized
    override fun transcribe(model: File, samples: FloatArray): String {
        val jni = loaded()
        val context = jni.init(model.toPath()) ?: throw IOException("the speech model didn't open")
        context.use {
            val params = WhisperFullParams(WhisperSamplingStrategy.GREEDY).apply {
                // The language is worked out from the note itself.
                language = "auto"
                translate = false
                nThreads = Runtime.getRuntime().availableProcessors().coerceIn(1, 8)
                printProgress = false
                printRealtime = false
                printTimestamps = false
                suppressNonSpeechTokens = true
            }
            val result = jni.full(context, params, samples, samples.size)
            if (result != 0) throw IOException("the speech engine stopped ($result)")
            return (0 until jni.fullNSegments(context)).joinToString("") { jni.fullGetSegmentText(context, it) }
        }
    }
}
