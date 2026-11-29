package dev.wildware.agents.app.voice

import java.io.ByteArrayOutputStream
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.Line
import javax.sound.sampled.LineUnavailableException
import javax.sound.sampled.TargetDataLine

/** What went wrong opening the microphone, as a sentence for the owner. */
class MicProblem(message: String) : Exception(message)

/** The computer's microphone. [start] throws [MicProblem] when it can't record. */
fun interface Microphone {
    fun start(maxSeconds: Int): MicRecording
}

/** One recording under way. It stops taking sound by itself once it reaches its limit. */
interface MicRecording {
    /** Stops and hands back what was heard, as whisper's samples ([AudioSamples]). */
    fun stop(): FloatArray

    /** Stops and throws it away. */
    fun cancel()
}

/** Records through Java Sound: 16 kHz mono where the microphone offers it, else a common rate, converted after. */
class JavaSoundMicrophone : Microphone {
    override fun start(maxSeconds: Int): MicRecording {
        val (line, format) = openLine()
        return LineRecording(line, format, maxSeconds)
    }

    private fun openLine(): Pair<TargetDataLine, AudioFormat> {
        if (AudioSystem.getTargetLineInfo(Line.Info(TargetDataLine::class.java)).isEmpty()) {
            throw MicProblem("No microphone found. Plug one in, then try again.")
        }
        for ((rate, channels) in Formats) {
            val format = AudioFormat(rate.toFloat(), 16, channels, true, false)
            val info = DataLine.Info(TargetDataLine::class.java, format)
            if (!AudioSystem.isLineSupported(info)) continue
            val line = try {
                AudioSystem.getLine(info) as TargetDataLine
            } catch (e: IllegalArgumentException) {
                continue
            } catch (e: LineUnavailableException) {
                throw busy()
            } catch (e: SecurityException) {
                throw MicProblem(notAllowed())
            }
            try {
                line.open(format)
                line.start()
            } catch (e: LineUnavailableException) {
                line.close()
                throw busy()
            } catch (e: SecurityException) {
                line.close()
                throw MicProblem(notAllowed())
            }
            return line to format
        }
        throw MicProblem("The microphone can't record in a way this app understands.")
    }

    private fun busy() = MicProblem("The microphone is busy or blocked. Close other apps using it, then try again.")

    private class LineRecording(private val line: TargetDataLine, private val format: AudioFormat, maxSeconds: Int) : MicRecording {
        private val frameBytes = format.channels * 2
        private val limit = maxSeconds.toLong() * format.sampleRate.toLong() * frameBytes
        private val heard = ByteArrayOutputStream()

        @Volatile
        private var running = true

        private val reader = Thread({
            // A tenth of a second at a time, whole frames only.
            val chunk = ByteArray(((format.sampleRate / 10).toInt() * frameBytes).coerceAtLeast(frameBytes))
            while (running) {
                val read = line.read(chunk, 0, chunk.size)
                if (read <= 0) {
                    if (!line.isOpen) break
                    continue
                }
                synchronized(heard) {
                    val room = (limit - heard.size()).toInt()
                    if (room > 0) heard.write(chunk, 0, minOf(read, room))
                }
                // Reached the limit: stop taking sound in, and wait for stop().
                if (heard.size() >= limit) break
            }
        }, "voice-note-mic").apply {
            isDaemon = true
            start()
        }

        private fun close() {
            running = false
            runCatching { line.stop() }
            runCatching { line.flush() }
            runCatching { line.close() }
            reader.join(1_000)
        }

        override fun stop(): FloatArray {
            close()
            val bytes = synchronized(heard) { heard.toByteArray() }
            return AudioSamples.toWhisper(bytes, bytes.size, format.sampleRate.toInt(), format.channels)
        }

        override fun cancel() {
            close()
        }
    }

    companion object {
        /** Tried in turn: whisper's own rate, then what most microphones run at. */
        private val Formats = listOf(16_000 to 1, 48_000 to 1, 44_100 to 1, 48_000 to 2, 44_100 to 2)
    }
}

/** What to say when the system keeps the microphone from the app, by system. */
fun notAllowed(os: String = System.getProperty("os.name").orEmpty()): String {
    val name = dev.wildware.agents.app.ProductName
    val lower = os.lowercase()
    return when {
        "mac" in lower -> "Heard nothing. Let $name use the microphone in System Settings, under Privacy & Security, then Microphone."
        "win" in lower -> "Heard nothing. Let apps use the microphone in Settings, under Privacy & security, then Microphone."
        else -> "Heard nothing. Check the microphone is plugged in and not muted."
    }
}
