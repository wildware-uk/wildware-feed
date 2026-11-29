package dev.wildware.agents.app.voice

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest

/** A voice note on a computer: start, stop, written down, with a fake microphone and engine. */
@OptIn(ExperimentalCoroutinesApi::class)
class WhisperVoiceInputTest {
    private class FakeMic(var samples: FloatArray = speech(2.0), var problem: MicProblem? = null) : Microphone {
        var opened = 0
        var stopped = 0
        var cancelled = 0
        var maxSeconds = 0
        override fun start(maxSeconds: Int): MicRecording {
            problem?.let { throw it }
            opened++
            this.maxSeconds = maxSeconds
            return object : MicRecording {
                override fun stop(): FloatArray = samples.also { stopped++ }
                override fun cancel() { cancelled++ }
            }
        }
    }

    private class FakeModels(val problem: ModelProblem? = null) : ModelProvider {
        var prefetched = 0
        override suspend fun ready(): File = problem?.let { throw it } ?: File("ggml-base.bin")
        override fun prefetch() { prefetched++ }
    }

    private class FakeEngine(val words: String = " Ship it on Friday.") : SpeechEngine {
        var heard: FloatArray? = null
        override fun transcribe(model: File, samples: FloatArray): String = words.also { heard = samples }
    }

    private class Outcome {
        var started: Any? = Unset
        var done: Triple<String?, Int, String?>? = null
    }

    private object Unset

    private fun TestScope.input(mic: Microphone, models: ModelProvider = FakeModels(), engine: SpeechEngine = FakeEngine()): WhisperVoiceInput {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return WhisperVoiceInput(mic, models, engine, main = dispatcher, work = dispatcher, maxSeconds = 120, scope = CoroutineScope(SupervisorJob() + dispatcher))
    }

    private fun WhisperVoiceInput.record(outcome: Outcome) = start(onHeard = {}) { outcome.started = it }

    private fun WhisperVoiceInput.stop(outcome: Outcome) = finish { text, words, problem -> outcome.done = Triple(text, words.size, problem) }

    @Test
    fun aNoteIsRecordedThenWrittenDown() = runTest {
        val mic = FakeMic()
        val models = FakeModels()
        val engine = FakeEngine()
        val voice = input(mic, models, engine)
        val outcome = Outcome()
        voice.record(outcome)
        assertEquals(WhisperVoiceInput.Phase.Starting, voice.phase)
        advanceUntilIdle()
        assertNull(outcome.started)
        assertEquals(WhisperVoiceInput.Phase.Recording, voice.phase)
        assertEquals(120, mic.maxSeconds)
        // The model is fetched while the owner talks, the first time.
        assertEquals(1, models.prefetched)
        voice.stop(outcome)
        assertEquals(WhisperVoiceInput.Phase.Writing, voice.phase)
        advanceUntilIdle()
        assertEquals(Triple("Ship it on Friday.", 0, null), outcome.done)
        assertEquals(WhisperVoiceInput.Phase.Idle, voice.phase)
        assertEquals(32_000, engine.heard?.size)
        assertEquals(1, mic.stopped)
    }

    @Test
    fun aMissingMicrophoneSaysSo() = runTest {
        val voice = input(FakeMic(problem = MicProblem("No microphone found. Plug one in, then try again.")))
        val outcome = Outcome()
        voice.record(outcome)
        advanceUntilIdle()
        assertEquals("No microphone found. Plug one in, then try again.", outcome.started)
        assertEquals(WhisperVoiceInput.Phase.Idle, voice.phase)
    }

    @Test
    fun aTooShortNoteIsNotWrittenDown() = runTest {
        val engine = FakeEngine()
        val voice = input(FakeMic(speech(0.3)), engine = engine)
        val outcome = Outcome()
        voice.record(outcome)
        advanceUntilIdle()
        voice.stop(outcome)
        advanceUntilIdle()
        assertEquals(Triple(null, 0, "Too short. Click the mic, talk, then click again."), outcome.done)
        assertNull(engine.heard)
    }

    @Test
    fun silenceSaysTheMicrophoneMayNotBeAllowed() = runTest {
        val voice = input(FakeMic(FloatArray(32_000)))
        val outcome = Outcome()
        voice.record(outcome)
        advanceUntilIdle()
        voice.stop(outcome)
        advanceUntilIdle()
        assertEquals(notAllowed(), outcome.done?.third)
        assertTrue(outcome.done?.third.orEmpty().startsWith("Heard nothing."))
    }

    @Test
    fun aFailedModelDownloadSaysWhy() = runTest {
        val voice = input(FakeMic(), FakeModels(ModelProblem("Couldn't download the speech model. Check the connection, then try again.")))
        val outcome = Outcome()
        voice.record(outcome)
        advanceUntilIdle()
        voice.stop(outcome)
        advanceUntilIdle()
        assertEquals(Triple(null, 0, "Couldn't download the speech model. Check the connection, then try again."), outcome.done)
        assertEquals(WhisperVoiceInput.Phase.Idle, voice.phase)
    }

    @Test
    fun noWordsHeardSaysSo() = runTest {
        val voice = input(FakeMic(), engine = FakeEngine(" [BLANK_AUDIO]"))
        val outcome = Outcome()
        voice.record(outcome)
        advanceUntilIdle()
        voice.stop(outcome)
        advanceUntilIdle()
        assertEquals(Triple(null, 0, "Didn't catch any words."), outcome.done)
    }

    @Test
    fun cancelWhileRecordingStopsTheMicrophone() = runTest {
        val mic = FakeMic()
        val voice = input(mic)
        val outcome = Outcome()
        voice.record(outcome)
        advanceUntilIdle()
        voice.cancel()
        assertEquals(1, mic.cancelled)
        assertEquals(WhisperVoiceInput.Phase.Idle, voice.phase)
    }

    @Test
    fun cancelWhileWritingThrowsTheWordsAway() = runTest {
        val mic = FakeMic()
        val voice = input(mic)
        val outcome = Outcome()
        voice.record(outcome)
        advanceUntilIdle()
        voice.stop(outcome)
        voice.cancel()
        advanceUntilIdle()
        assertNull(outcome.done)
        // Still stopped, though: the microphone is never left on.
        assertEquals(1, mic.stopped)
        assertEquals(WhisperVoiceInput.Phase.Idle, voice.phase)
    }

    @Test
    fun cancelWhileStartingClosesTheMicrophoneOnceOpen() = runTest {
        val mic = FakeMic()
        val voice = input(mic)
        val outcome = Outcome()
        voice.record(outcome)
        voice.cancel()
        advanceUntilIdle()
        assertEquals(Unset, outcome.started)
        assertEquals(1, mic.opened)
        assertEquals(1, mic.cancelled)
        assertEquals(WhisperVoiceInput.Phase.Idle, voice.phase)
    }

    @Test
    fun finishWithoutRecordingSaysHowToStart() = runTest {
        val voice = input(FakeMic())
        val outcome = Outcome()
        voice.stop(outcome)
        assertEquals(Triple(null, 0, "Click the mic to talk"), outcome.done)
    }

    @Test
    fun aSecondStartWhileBusyIsTurnedAway() = runTest {
        val mic = FakeMic()
        val voice = input(mic)
        val first = Outcome()
        voice.record(first)
        advanceUntilIdle()
        val second = Outcome()
        voice.record(second)
        assertEquals("Still busy with the last note. Try again in a moment.", second.started)
        assertEquals(WhisperVoiceInput.Phase.Recording, voice.phase)
        assertEquals(1, mic.opened)
    }

    private companion object {
        /** [seconds] of a quiet hum at 16 kHz: not silence. */
        fun speech(seconds: Double) = FloatArray((seconds * 16_000).toInt()) { (kotlin.math.sin(it * 0.05) * 0.1).toFloat() }
    }
}
