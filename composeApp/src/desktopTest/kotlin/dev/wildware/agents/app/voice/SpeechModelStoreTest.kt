package dev.wildware.agents.app.voice

import dev.wildware.agents.MemoryTextStore
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/** The speech model download: checked against its hash, carried on after a cut, and deleted. */
@OptIn(ExperimentalCoroutinesApi::class)
class SpeechModelStoreTest {
    private val dir: File = Files.createTempDirectory("speech-models").toFile()
    private val body = ByteArray(300_000) { (it * 31 % 251).toByte() }
    private val model = WhisperModel("test", "Test", "ggml-test.bin", body.size.toLong(), sha256(body), "For tests")

    /** Serves [body], from where it was asked, or the whole of it when it ignores ranges. */
    private class FakeHost(val body: ByteArray, val honoursRanges: Boolean = true, val cutAt: Int? = null) : ModelSource {
        val asked = mutableListOf<Long>()
        override fun open(url: String, from: Long): ModelDownload {
            asked += from
            val start = if (honoursRanges) from.toInt() else 0
            val end = cutAt ?: body.size
            val stream: InputStream = object : InputStream() {
                var at = start
                override fun read(): Int = if (at >= end) { if (cutAt != null) throw IOException("cut off") else -1 } else body[at++].toInt() and 0xff
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (at >= end) return if (cutAt != null) throw IOException("cut off") else -1
                    val n = minOf(len, end - at)
                    System.arraycopy(body, at, b, off, n)
                    at += n
                    return n
                }
            }
            return ModelDownload(stream, resumed = honoursRanges && from > 0)
        }
    }

    private fun TestScope.store(host: ModelSource, chosen: MemoryTextStore = MemoryTextStore()) =
        SpeechModelStore(dir, chosen, host, listOf(model, WhisperModel.Small), CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)))

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun aMatchingDownloadIsMovedIntoPlace() = runTest {
        val store = store(FakeHost(body))
        val file = store.ready()
        assertEquals(File(dir, "ggml-test.bin"), file)
        assertTrue(body.contentEquals(file.readBytes()))
        assertFalse(File(dir, "ggml-test.bin.part").exists())
        assertEquals(setOf("test"), store.state.value.onDisk)
        assertNull(store.state.value.downloading)
    }

    @Test
    fun aChecksumMismatchIsRefusedAndThrownAway() = runTest {
        val wrong = body.copyOf().also { it[1234] = (it[1234] + 1).toByte() }
        val store = store(FakeHost(wrong))
        val problem = assertFailsWith<ModelProblem> { store.ready() }
        assertEquals("The speech model didn't download correctly. Try again.", problem.message)
        assertFalse(File(dir, "ggml-test.bin").exists())
        assertFalse(File(dir, "ggml-test.bin.part").exists())
        assertEquals(problem.message, store.state.value.problem)
        assertTrue(store.state.value.onDisk.isEmpty())
    }

    @Test
    fun aCutOffDownloadCarriesOnFromWhereItStopped() = runTest {
        assertFailsWith<ModelProblem> { store(FakeHost(body, cutAt = 100_000)).ready() }
        assertEquals(100_000L, File(dir, "ggml-test.bin.part").length())
        val host = FakeHost(body)
        val file = store(host).ready()
        assertEquals(listOf(100_000L), host.asked)
        assertTrue(body.contentEquals(file.readBytes()))
    }

    @Test
    fun aHostThatIgnoresTheRangeStartsAgain() = runTest {
        File(dir, "ggml-test.bin.part").writeBytes(ByteArray(50_000) { 7 })
        val host = FakeHost(body, honoursRanges = false)
        val file = store(host).ready()
        assertEquals(listOf(50_000L), host.asked)
        assertTrue(body.contentEquals(file.readBytes()))
    }

    @Test
    fun aModelAlreadyHereIsNotFetchedAgain() = runTest {
        File(dir, "ggml-test.bin").writeBytes(body)
        val host = FakeHost(body)
        store(host).ready()
        assertTrue(host.asked.isEmpty())
    }

    @Test
    fun deleteRemovesTheModelAndItsPart() = runTest {
        File(dir, "ggml-test.bin").writeBytes(body)
        File(dir, "ggml-small.bin.part").writeBytes(ByteArray(10))
        val store = store(FakeHost(body))
        assertEquals(setOf("test"), store.state.value.onDisk)
        store.delete("test")
        store.delete("small")
        assertFalse(File(dir, "ggml-test.bin").exists())
        assertFalse(File(dir, "ggml-small.bin.part").exists())
        assertTrue(store.state.value.onDisk.isEmpty())
    }

    @Test
    fun theChosenModelIsKeptAndUsed() = runTest {
        val chosen = MemoryTextStore()
        val store = store(FakeHost(body), chosen)
        assertEquals("test", store.state.value.chosen)
        store.choose("small")
        assertEquals("small", chosen.read())
        assertEquals("small", store(FakeHost(body), chosen).state.value.chosen)
        store.choose("nothing like it")
        assertEquals("small", store.state.value.chosen)
    }

    @Test
    fun theOfferedModelsArePinned() {
        assertEquals(listOf("base", "small"), WhisperModel.Offered.map { it.id })
        WhisperModel.Offered.forEach {
            assertEquals(64, it.sha256.length)
            assertTrue(it.url.startsWith("https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-"))
        }
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
