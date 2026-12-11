package dev.wildware.agents.app.model3d

import androidx.compose.ui.graphics.ImageBitmap
import dev.wildware.agents.app.feed.FileAttachment
import dev.wildware.agents.app.feed.MediaAuth
import dev.wildware.agents.app.feed.headersFor
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.URLBuilder
import io.ktor.http.contentLength
import io.ktor.http.takeFrom
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.decodeToImageBitmap

/** Reads a model file's bytes. Anything wrong with them comes out as a [ModelException], never anything else. */
internal fun parseModel(bytes: ByteArray, format: ModelFormat, decodeImage: (ByteArray) -> Texture? = ::decodeTexture): Model {
    try {
        if (bytes.size > ModelLimits.MaxBytes) tooBig("${bytes.size} bytes")
        return when (format) {
            ModelFormat.Obj -> ObjReader.read(bytes)
            ModelFormat.Glb, ModelFormat.Gltf -> GltfReader(decodeImage).read(bytes)
        }
    } catch (e: ModelException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        // A file this broken shouldn't get past the checks, but a preview must never take the app down.
        throw ModelException(ModelProblem.Unsupported, e.message ?: e::class.simpleName ?: "error")
    }
}

/** The problem a failure stands for: one of ours, or "can't preview" for anything else. */
internal fun problemOf(e: Throwable): ModelProblem = (e as? ModelException)?.problem ?: ModelProblem.Unsupported

/** A PNG or JPEG decoded to ARGB pixels; null when it can't be read or is too big to decode. */
@OptIn(ExperimentalResourceApi::class)
internal fun decodeTexture(bytes: ByteArray): Texture? {
    val (w, h) = imageSize(bytes) ?: return null
    // Decoding needs four bytes a pixel before it can be shrunk: refuse anything past 4096 x 4096 worth.
    if (w <= 0 || h <= 0 || w.toLong() * h > MaxDecodePixels) return null
    val image = runCatching { bytes.decodeToImageBitmap() }.getOrNull() ?: return null
    val px = IntArray(image.width * image.height)
    image.readPixels(px)
    return GltfReader.shrink(Texture(image.width, image.height, px))
}

private const val MaxDecodePixels = 4096L * 4096

/** The size a PNG or JPEG says it is, read from its header without decoding it. */
internal fun imageSize(b: ByteArray): Pair<Int, Int>? {
    fun u8(i: Int) = b[i].toInt() and 0xFF
    fun be16(i: Int) = (u8(i) shl 8) or u8(i + 1)
    fun be32(i: Int) = (u8(i) shl 24) or (u8(i + 1) shl 16) or (u8(i + 2) shl 8) or u8(i + 3)
    if (b.size >= 24 && u8(0) == 0x89 && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte()) {
        return be32(16) to be32(20)
    }
    if (b.size >= 4 && u8(0) == 0xFF && u8(1) == 0xD8) {
        var i = 2
        while (i + 9 < b.size) {
            if (u8(i) != 0xFF) return null
            val marker = u8(i + 1)
            if (marker == 0xFF) { i++; continue }
            val len = be16(i + 2)
            // Start-of-frame markers carry the size; C4, C8 and CC are other things.
            if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) return be16(i + 7) to be16(i + 5)
            if (len < 2) return null
            i += 2 + len
        }
    }
    return null
}

/**
 * Fetches a model file: the device key goes only to the dashboard's own address, redirects are
 * followed by hand for that reason, and the download stops as soon as it passes the size limit.
 */
internal suspend fun fetchModelBytes(url: String, auth: MediaAuth?, engine: () -> HttpClientEngine): ByteArray =
    HttpClient(engine()) { followRedirects = false; expectSuccess = false }.use { http ->
        var at = url
        var hops = 0
        var bytes: ByteArray? = null
        while (bytes == null) {
            bytes = http.prepareGet(at) {
                auth.headersFor(at).forEach { (name, value) -> header(name, value) }
            }.execute { response ->
                val code = response.status.value
                when {
                    code in RedirectCodes -> {
                        val to = response.headers[HttpHeaders.Location] ?: throw ModelException(ModelProblem.Unsupported, "redirect with no address")
                        if (++hops > 5) throw ModelException(ModelProblem.Unsupported, "too many redirects")
                        at = URLBuilder(at).takeFrom(to).buildString()
                        null
                    }
                    code !in 200..299 -> throw ModelException(ModelProblem.Unsupported, "HTTP $code")
                    else -> {
                        val length = response.contentLength()
                        if (length != null && length > ModelLimits.MaxBytes) tooBig("$length bytes")
                        val channel = response.bodyAsChannel()
                        var out = ByteArray(if (length != null && length > 0) length.toInt() else 256 * 1024)
                        var size = 0
                        while (true) {
                            if (size == out.size) {
                                if (size >= ModelLimits.MaxBytes + 1) tooBig("over ${ModelLimits.MaxBytes} bytes")
                                out = out.copyOf(minOf(out.size.toLong() * 2, ModelLimits.MaxBytes + 1).toInt())
                            }
                            val n = channel.readAvailable(out, size, out.size - size)
                            if (n < 0) break
                            size += n
                        }
                        if (size > ModelLimits.MaxBytes) tooBig("over ${ModelLimits.MaxBytes} bytes")
                        out.copyOf(size)
                    }
                }
            }
        }
        bytes
    }

private val RedirectCodes = setOf(301, 302, 303, 307, 308)

/**
 * Models and their preview pictures, kept in memory: the last few previews so scrolling back is
 * instant, and the last two models so opening the viewer doesn't download again. Read and written
 * on the main thread only; the work itself runs on [Dispatchers.Default], two models at a time.
 */
internal object ModelCache {
    private const val MaxPreviews = 24
    private const val MaxModels = 2

    private val previews = LinkedHashMap<String, ImageBitmap>()
    private val models = LinkedHashMap<String, Model>()
    private val work = Semaphore(2)

    fun preview(key: String): ImageBitmap? = previews.remove(key)?.also { previews[key] = it }

    suspend fun model(file: FileAttachment, format: ModelFormat, auth: MediaAuth?, engine: () -> HttpClientEngine): Model {
        models.remove(file.url)?.let { models[file.url] = it; return it }
        val model = work.withPermit {
            withContext(Dispatchers.Default) {
                val bytes = fetchModelBytes(file.url, auth, engine)
                parseModel(bytes, format)
            }
        }
        models[file.url] = model
        while (models.size > MaxModels) models.remove(models.keys.first())
        return model
    }

    /** The still picture for a card: the model from three-quarters, [width] by [height] pixels. */
    suspend fun preview(file: FileAttachment, format: ModelFormat, width: Int, height: Int, background: Int, auth: MediaAuth?, engine: () -> HttpClientEngine): ImageBitmap {
        val key = "${file.url}#${width}x$height#$background"
        preview(key)?.let { return it }
        val model = model(file, format, auth, engine)
        val image = work.withPermit { withContext(Dispatchers.Default) { renderStill(model, width, height, background) } }
        previews[key] = image
        while (previews.size > MaxPreviews) previews.remove(previews.keys.first())
        return image
    }
}

/** Draws [model] at rest from the three-quarter view, into a new picture. */
internal fun renderStill(model: Model, width: Int, height: Int, background: Int): ImageBitmap {
    val scene = Scene(model)
    val camera = OrbitCamera.framing(scene.bounds())
    val pixels = Renderer().render(scene, camera, width, height, background)
    return PixelImage(width, height).also { it.set(pixels) }.image
}
