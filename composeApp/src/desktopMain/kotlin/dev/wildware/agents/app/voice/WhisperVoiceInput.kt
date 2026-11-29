package dev.wildware.agents.app.voice

import dev.wildware.agents.VoiceWord
import dev.wildware.agents.app.feed.VoiceInput
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Voice notes on a computer: records from the [mic], then writes the note down on this computer
 * with whisper.cpp ([engine]) and the model [models] picks, downloading it the first time. The
 * recording never leaves the computer. Callbacks come back on [main]; the recording and the
 * writing down run on [work].
 */
class WhisperVoiceInput(
    private val mic: Microphone,
    private val models: ModelProvider,
    private val engine: SpeechEngine,
    private val main: CoroutineContext,
    private val work: CoroutineContext = Dispatchers.IO,
    private val maxSeconds: Int = AudioSamples.MaxSeconds,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob()),
) : VoiceInput {
    enum class Phase { Idle, Starting, Recording, Writing }

    /** Where it is: read and changed on [main] only. */
    var phase: Phase = Phase.Idle
        private set

    private var recording: MicRecording? = null
    private var job: Job? = null

    /** Moves on with each cancel, so work started before it is thrown away when it finishes. */
    private var turn = 0

    override fun start(onHeard: (words: String) -> Unit, onStarted: (problem: String?) -> Unit) {
        if (phase != Phase.Idle) return onStarted("Still busy with the last note. Try again in a moment.")
        phase = Phase.Starting
        val mine = ++turn
        // Never cancelled: a microphone it opens after a cancel is closed again below.
        scope.launch(work) {
            val opened = runCatching { mic.start(maxSeconds) }
            withContext(main) {
                if (mine != turn) {
                    opened.getOrNull()?.cancel()
                    return@withContext
                }
                opened.fold(
                    onSuccess = {
                        recording = it
                        phase = Phase.Recording
                        // The first note: fetch the model while the owner talks.
                        models.prefetch()
                        onStarted(null)
                    },
                    onFailure = {
                        phase = Phase.Idle
                        onStarted(it.message?.takeIf { _ -> it is MicProblem } ?: "Couldn't use the microphone: ${it.message ?: it::class.simpleName}")
                    },
                )
            }
        }
    }

    override fun finish(onDone: (text: String?, words: List<VoiceWord>, problem: String?) -> Unit) {
        val taken = recording
        if (phase != Phase.Recording || taken == null) return onDone(null, emptyList(), "Click the mic to talk")
        recording = null
        phase = Phase.Writing
        val mine = turn
        // Atomic: even cancelled at once, it still stops the microphone before anything else.
        job = scope.launch(work, CoroutineStart.ATOMIC) {
            val (text, problem) = try {
                writeDown(taken.stop())
            } catch (e: CancellationException) {
                throw e
            } catch (e: ModelProblem) {
                null to e.message
            } catch (e: Exception) {
                null to "Couldn't write that down: ${e.message ?: e::class.simpleName}"
            }
            withContext(main) {
                if (mine != turn) return@withContext
                phase = Phase.Idle
                onDone(text, emptyList(), problem)
            }
        }
    }

    /** The words in [samples], or null and why not. */
    private suspend fun writeDown(samples: FloatArray): Pair<String?, String?> {
        if (!AudioSamples.isLongEnough(samples)) return null to "Too short. Click the mic, talk, then click again."
        if (AudioSamples.isSilent(samples)) return null to notAllowed()
        val model = models.ready()
        val text = AudioSamples.transcript(engine.transcribe(model, samples))
        return if (text == null) null to "Didn't catch any words." else text to null
    }

    override fun cancel() {
        turn++
        recording?.cancel()
        recording = null
        // A note being written down carries on in the engine, but its words are thrown away.
        job?.cancel()
        job = null
        phase = Phase.Idle
    }
}
