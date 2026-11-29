package dev.wildware.agents.app.voice

import dev.wildware.agents.TextStore
import dev.wildware.agents.app.feed.SpeechModelChoice
import dev.wildware.agents.app.feed.SpeechModelState
import dev.wildware.agents.app.feed.SpeechModels
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.coroutines.coroutineContext

/**
 * One whisper.cpp model: its file on the official model host, how big it is, and the SHA-256 it
 * must match. The sizes and hashes are pinned here, so a changed or broken download is refused.
 */
class WhisperModel(val id: String, val name: String, val file: String, val bytes: Long, val sha256: String, val about: String) {
    val url: String get() = "$Host/$file"

    companion object {
        /** whisper.cpp's own models, on Hugging Face. */
        const val Host = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main"

        /** Multilingual, about 148 MB: quick, and good for most voice notes. */
        val Base = WhisperModel(
            "base", "Base", "ggml-base.bin", 147_951_465,
            "60ed5bc3dd14eea856493d334349b405782ddcaf0028d4b5df4088345fba2efe",
            "Quick, good for most notes",
        )

        /** Multilingual, about 488 MB: more accurate, slower to write down. */
        val Small = WhisperModel(
            "small", "Small", "ggml-small.bin", 487_601_967,
            "1be3a9b2063867b937e64e2ec7483364a79917e157fa98c5d94b5c1fffea987b",
            "More accurate, slower",
        )

        /** The smallest (about 78 MB). Not offered: for trying the engine out. */
        val Tiny = WhisperModel(
            "tiny", "Tiny", "ggml-tiny.bin", 77_691_713,
            "be07e048e1e599ad46341c8d2a135645097a538221678b7acdd1b1919c6e1b21",
            "Least accurate",
        )

        val Offered = listOf(Base, Small)
    }
}

/** What a model download says when it fails: a sentence for the owner. */
class ModelProblem(message: String) : IOException(message)

/** A download's body. [resumed]: it starts at the byte asked for, so it goes on the end of what is already here. */
class ModelDownload(val body: InputStream, val resumed: Boolean)

/** Opens a model's file at [url], from byte [from] (0 for the whole file). */
fun interface ModelSource {
    fun open(url: String, from: Long): ModelDownload
}

/** Fetches over HTTPS, following the host's redirects, and asks for only the missing end when resuming. */
class HttpModelSource : ModelSource {
    override fun open(url: String, from: Long): ModelDownload {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 20_000
        connection.readTimeout = 30_000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", "wildware-feed")
        if (from > 0) connection.setRequestProperty("Range", "bytes=$from-")
        return when (val code = connection.responseCode) {
            HttpURLConnection.HTTP_PARTIAL -> ModelDownload(connection.inputStream, resumed = true)
            HttpURLConnection.HTTP_OK -> ModelDownload(connection.inputStream, resumed = false)
            else -> {
                connection.disconnect()
                throw IOException("the model host answered $code")
            }
        }
    }
}

/** Where a voice note's words come from: the model file to use, downloaded first if it isn't here. */
interface ModelProvider {
    suspend fun ready(): File

    /** Starts fetching the chosen model in the background, if it isn't here yet. */
    fun prefetch()
}

/**
 * The speech models on this computer, in [dir]: which one is picked (kept in [chosenStore]), which
 * are downloaded, and fetching one. A download goes to `<file>.part` first, so one cut off part way
 * carries on from where it stopped next time; only once its SHA-256 matches is it renamed into place.
 */
class SpeechModelStore(
    private val dir: File,
    private val chosenStore: TextStore,
    private val source: ModelSource = HttpModelSource(),
    private val models: List<WhisperModel> = WhisperModel.Offered,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : SpeechModels, ModelProvider {
    override val choices: List<SpeechModelChoice> = models.map { SpeechModelChoice(it.id, it.name, it.bytes, it.about) }

    private val mutable = MutableStateFlow(
        SpeechModelState(chosen = readChosen().id, onDisk = onDisk(), downloading = null, progress = 0f, problem = null),
    )
    override val state: StateFlow<SpeechModelState> = mutable.asStateFlow()

    private val fetching = mutableMapOf<String, Deferred<File>>()

    fun fileOf(model: WhisperModel): File = File(dir, model.file)

    private fun partOf(model: WhisperModel): File = File(dir, model.file + ".part")

    private fun readChosen(): WhisperModel {
        val id = runCatching { chosenStore.read() }.getOrNull()?.trim()
        return models.firstOrNull { it.id == id } ?: models.first()
    }

    /** A model counts as here once it was renamed into place, which happens only after its hash matched. */
    private fun onDisk(): Set<String> = models.filter { fileOf(it).length() == it.bytes }.map { it.id }.toSet()

    private fun refresh(problem: String? = mutable.value.problem) {
        mutable.update { it.copy(chosen = readChosen().id, onDisk = onDisk(), problem = problem) }
    }

    override fun choose(id: String) {
        val model = models.firstOrNull { it.id == id } ?: return
        runCatching { chosenStore.write(model.id) }
        refresh(problem = null)
    }

    override fun download() {
        val model = readChosen()
        if (model.id in onDisk()) return
        start(model)
    }

    override fun prefetch() = download()

    override fun delete(id: String) {
        val model = models.firstOrNull { it.id == id } ?: return
        synchronized(fetching) { fetching.remove(id) }?.cancel()
        fileOf(model).delete()
        partOf(model).delete()
        mutable.update { if (it.downloading == id) it.copy(downloading = null, progress = 0f) else it }
        refresh(problem = null)
    }

    override suspend fun ready(): File {
        val model = readChosen()
        val file = fileOf(model)
        if (file.length() == model.bytes) return file
        return start(model).await()
    }

    /** The one download of [model], started now or already going. */
    private fun start(model: WhisperModel): Deferred<File> = synchronized(fetching) {
        fetching[model.id]?.takeIf { it.isActive }?.let { return it }
        val job = scope.async {
            try {
                fetch(model).also { refresh(problem = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ModelProblem) {
                refresh(problem = e.message)
                throw e
            } catch (e: Exception) {
                val problem = ModelProblem("Couldn't download the speech model. Check the connection, then try again.")
                refresh(problem = problem.message)
                throw problem
            } finally {
                synchronized(fetching) { if (fetching[model.id] === coroutineContext[kotlinx.coroutines.Job]) fetching.remove(model.id) }
                mutable.update { if (it.downloading == model.id) it.copy(downloading = null, progress = 0f) else it }
            }
        }
        fetching[model.id] = job
        job
    }

    /** Downloads [model] into place, carrying on from a part already here, and checks its hash. */
    internal suspend fun fetch(model: WhisperModel): File {
        dir.mkdirs()
        val part = partOf(model)
        var have = if (part.exists()) part.length() else 0L
        if (have > model.bytes) {
            part.delete()
            have = 0
        }
        mutable.update { it.copy(downloading = model.id, progress = have.toFloat() / model.bytes, problem = null) }
        if (have < model.bytes) {
            val download = source.open(model.url, have)
            // The host sent the whole file rather than the end: start the part again.
            if (!download.resumed) have = 0
            download.body.use { body ->
                FileOutputStream(part, have > 0).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var lastShown = -1
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = body.read(buffer)
                        if (read < 0) break
                        if (have + read > model.bytes) {
                            out.close()
                            part.delete()
                            throw ModelProblem("The speech model didn't download correctly. Try again.")
                        }
                        out.write(buffer, 0, read)
                        have += read
                        val percent = (have * 100 / model.bytes).toInt()
                        if (percent != lastShown) {
                            lastShown = percent
                            mutable.update { it.copy(progress = have.toFloat() / model.bytes) }
                        }
                    }
                }
            }
        }
        // Cut off early: keep the part, so the next try carries on from here.
        if (part.length() != model.bytes) throw ModelProblem("The download stopped part way. Try again to carry on.")
        if (sha256(part) != model.sha256) {
            part.delete()
            throw ModelProblem("The speech model didn't download correctly. Try again.")
        }
        val file = fileOf(model)
        Files.move(part.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return file
    }

    internal companion object {
        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(1 shl 20)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
